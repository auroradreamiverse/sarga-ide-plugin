package aurora.dreamiverse.sarga.ide.client.creative

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineConversionSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineSourceClientApi
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineSourceFormat
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineSourceSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import aurora.dreamiverse.sarga.ide.integration.sarga.sdk.SargaSdkAdapter
import aurora.dreamiverse.sarga.ide.service.creative.artefacts.ArtefactService
import aurora.dreamiverse.sarga.ide.service.creative.assets.AssetService
import aurora.dreamiverse.sarga.ide.service.creative.media.MediaService
import aurora.dreamiverse.sarga.ide.service.creative.pipelines.PipelineService
import aurora.dreamiverse.sarga.ide.service.creative.storyboards.StoryboardService
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat

@EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
@EnabledIfEnvironmentVariable(named = "SARGA_REFERENCE_CHECKOUT", matches = ".+")
class PipelineSourceClientIntegrationTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun forwardsStandaloneValidationAndReviewedConversionWithoutATarget() {
        val project = root.toRealPath()
        val sdk = checkNotNull(System.getenv("SARGA_SDK_EXECUTABLE"))
        val workspace = WorkspaceRef("acting-preview", project.toUri(), 1)
        val input = copyPreview(project)
        val output = project.resolve("ActingPreview.sarga")

        SargaSdkAdapter().use { adapter ->
            writeIdentity(adapter, workspace, sdk)
            val service = PipelineService(success(adapter.pipelineSources(workspace, sdk)))
            val client: PipelineSourceClientApi = PipelineSourceClient(service)
            assertTrue(success(client.validatePipelineSource(input)).none { it.severity == "error" })
            val invalid = Files.writeString(project.resolve("invalid.yaml"), "pipeline: [broken")
            val diagnosis =
                client.validatePipelineSource(
                    PipelineSourceSelection(invalid.toUri(), digest(invalid)),
                ) as Result.Failure
            assertEquals("sdk.command", diagnosis.diagnostics.single().code)
            assertTrue(
                diagnosis.diagnostics
                    .single()
                    .message
                    .contains("invalid.yaml", ignoreCase = true),
            )

            val selection = PipelineConversionSelection(workspace, input, PipelineSourceFormat.SARGA, output.toUri())
            val approval =
                ActionGrant(
                    workspace,
                    PipelineConversionSelection.ACTION,
                    true,
                    selection.approvalFingerprint,
                    "Convert the saved Acting Preview",
                )
            val mismatched = selection.copy(format = PipelineSourceFormat.YAML)
            val rejected = client.convertPipelineSource(mismatched, approval) as Result.Failure
            assertEquals("pipeline.unapproved", rejected.diagnostics.single().code)
            assertFalse(Files.exists(output))

            val converted = success(client.convertPipelineSource(selection, approval))
            assertEquals(output.toUri(), converted.uri)
            assertEquals(digest(output), converted.identity)
            assertEquals("sarga", converted.format)
            assertNull(converted.target)
            assertNull(converted.receiptId)
            assertTrue(Files.readString(output).contains("example.acting.preview"))
            assertEquals(input.contentDigest, digest(Path.of(input.uri)))
            assertFalse(Files.exists(project.resolve("build/sarga/ide")))
        }
    }

    @Test
    fun listsAnExactTargetPipelineBeforeReviewAndKeepsExecutionApprovalSeparate() {
        val project = root.toRealPath()
        val sdk = checkNotNull(System.getenv("SARGA_SDK_EXECUTABLE"))
        val workspace = WorkspaceRef("acting-preview", project.toUri(), 1)
        val target = TargetRef(workspace, ":", "main", sdk, "preview-graph", SourceDialect.KOTLIN)
        val input = copyPreview(project)
        Files.writeString(
            project.resolve("sarga.project.json"),
            """
            {
              "schemaVersion": 1,
              "projects": [{"projectPath":":","directory":""}],
              "targets": [{"id":":main","kind":"MODEL","providerClass":"example.ArtistInteractions"}]
            }
            """.trimIndent(),
        )
        Files.writeString(
            project.resolve("sarga.run.json"),
            """{"pipelines":[{"id":":acting-preview","source":"preview.yaml"}]}""",
        )

        SargaSdkAdapter().use { adapter ->
            writeIdentity(adapter, workspace, sdk)
            val providers = success(adapter.bind(target))
            val boards = StoryboardService(providers.storyboards)
            val media = MediaService(providers.media)
            val client =
                CreativeClient(
                    ArtefactService(providers.artefacts),
                    PipelineService(providers.pipelines),
                    AssetService(providers.assets),
                    boards,
                    media,
                    ShotPreviewFlow(boards, media),
                )
            val registration = success(client.listPipelines(target, null)).items.single()
            assertEquals(":acting-preview", registration.id)
            assertEquals(input.contentDigest, registration.ref?.identity)
            assertEquals(target, registration.ref?.target)
            val discovery =
                ActionGrant(workspace, "pipeline.discover", true, target.graphFingerprint, "Review pipelines")
            assertEquals(
                registration,
                success(client.discoverPipelines(PipelineQuery(target, "acting", null, discovery))).items.single(),
            )

            val review = discovery.copy(action = "pipeline.inspect")
            val reference = checkNotNull(registration.ref)
            val request = PipelineRequest(target, reference, null, emptyList(), null, review)
            assertEquals(reference, success(client.pipeline(request)).pipeline)
            val denied = client.runPipeline(request).events().use { it.toList().single().terminal } as Result.Failure
            assertEquals("pipeline.unapproved", denied.diagnostics.single().code)
            assertFalse(Files.exists(project.resolve("build/sarga/ide")))
        }
    }

    private fun copyPreview(project: Path): PipelineSourceSelection {
        val reference = Path.of(checkNotNull(System.getenv("SARGA_REFERENCE_CHECKOUT")))
        val authoring = reference.resolve("examples/blender/acting/pipelines/preview.yaml")
        val source = Files.copy(authoring, project.resolve("preview.yaml"))
        return PipelineSourceSelection(source.toUri(), digest(source))
    }

    private fun writeIdentity(
        adapter: SargaSdkAdapter,
        workspace: WorkspaceRef,
        sdk: String,
    ) {
        val request =
            ScaffoldRequest(
                parent = workspace.root,
                workspace = workspace,
                name = "preview-studio",
                kind = "project",
                sdk = sdk,
                dialect = SourceDialect.KOTLIN,
                starter = "default",
                modules = emptyList(),
                capabilities = emptySet(),
                targets = emptyList(),
                wrapper = true,
            )
        val identity = success(adapter.prepareScaffold(request)).single { it.relativePath == "sarga.build.json" }
        Files.write(Path.of(workspace.root).resolve(identity.relativePath), identity.content.toByteArray())
    }

    private fun digest(file: Path): String =
        HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file)))

    private fun <T> success(result: Result<T>): T =
        when (result) {
            is Result.Success -> result.value
            is Result.Failure -> error(result.diagnostics.joinToString { it.message })
        }
}
