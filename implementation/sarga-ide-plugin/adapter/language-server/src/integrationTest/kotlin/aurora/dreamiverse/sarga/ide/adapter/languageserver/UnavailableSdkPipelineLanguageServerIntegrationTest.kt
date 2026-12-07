package aurora.dreamiverse.sarga.ide.adapter.languageserver

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineConversionSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineSourceFormat
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineSourceSelection
import org.eclipse.lsp4j.InitializedParams
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/**
 * Run this profile with an isolated JVM home and a PATH without an SDK launcher.
 * The installed SDK tests use the same LSP entry points with a real launcher.
 */
@EnabledIfEnvironmentVariable(named = "SARGA_LSP_NO_INSTALLED_SDK", matches = "true")
class UnavailableSdkPipelineLanguageServerIntegrationTest {
    @TempDir
    lateinit var sandbox: Path

    @Test
    fun keepsSavedPipelineInspectionAvailableWhenTheSdkIsUnavailable() {
        val root = sandbox.toRealPath()
        val source = copyPreview(root)
        session { server, _ ->
            await(server.initialize(initialize(root)))
            server.initialized(InitializedParams())
            val menu = menu(server, source)
            assertNull(menu.scope.workspace)
            val inspect =
                menu.actions
                    .single { it.id == "pipeline.open-definition" }
                    .candidates
                    .single()
            assertNull(inspect.diagnostic)
            val workspace = checkNotNull(inspect.workflow?.pipelineWorkspace)
            val query = PipelineSourceQuery(workspace, source)
            val result = checkNotNull(await(server.inspectPipelineSource(query)).value)
            assertEquals(source, result.source)
            assertEquals(Files.readString(Path.of(source.uri)), result.text)

            val refusal = await(server.validatePipelineSource(query))
            assertNull(refusal.value)
            assertEquals("sdk.connection", refusal.diagnostics.single().code)
            val validate = menu.actions.single { it.id == "pipeline.validate" }
            val convert = menu.actions.single { it.id == "pipeline.convert" }
            assertEquals(refusal.diagnostics.single(), validate.diagnostic)
            assertEquals(refusal.diagnostics.single(), convert.diagnostic)
            assertEquals(PipelineSourceFormat.entries, convert.candidates.map { it.workflow?.pipelineFormat })
            assertFalse(Files.exists(root.resolve("build")))
        }
    }

    @Test
    fun refusesConversionInAnIdentifiedWorkspaceWithoutItsSdk() {
        val root = sandbox.toRealPath()
        val identity =
            Path
                .of(
                    checkNotNull(System.getenv("SARGA_PACKAGE_ARTEFACT_PROJECT")),
                ).resolve("sarga.build.json")
        val copied = Files.copy(identity, root.resolve("sarga.build.json"))
        Files.writeString(root.resolve("gradle.properties"), "sarga.dialect=kotlin\n")
        val source = copyPreview(root)
        session { server, _ ->
            await(server.initialize(initialize(root)))
            server.initialized(InitializedParams())
            val context = menu(server, source)
            val workspace = checkNotNull(context.scope.workspace)
            val output = root.resolve("ActingPreview.sarga").toUri()
            val selection = PipelineConversionSelection(workspace, source, PipelineSourceFormat.SARGA, output)
            val unavailable = await(server.previewPipelineConversion(selection))
            assertNull(unavailable.value)
            assertEquals("sdk.connection", unavailable.diagnostics.single().code)
            val observed = context.actions.single { it.id == "pipeline.convert" }
            assertEquals(unavailable.diagnostics.single(), observed.diagnostic)

            val review = PipelineConversionReview(selection, "sarga", selection.approvalFingerprint)
            val grant =
                ActionGrant(
                    workspace,
                    PipelineConversionSelection.ACTION,
                    true,
                    selection.approvalFingerprint,
                    "Review conversion",
                )
            val refused = await(server.convertPipelineSource(Confirmed(review, grant)))
            assertNull(refused.value)
            assertEquals(unavailable.diagnostics, refused.diagnostics)
            assertFalse(Files.exists(Path.of(output)))
            assertEquals(Files.readString(identity), Files.readString(copied))
        }
    }

    private fun copyPreview(root: Path): PipelineSourceSelection {
        val reference = Path.of(checkNotNull(System.getenv("SARGA_REFERENCE_CHECKOUT")))
        val definition = reference.resolve("examples/blender/acting/pipelines/preview.yaml")
        val local = Files.copy(definition, root.resolve("preview.yaml"))
        val digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(local)))
        return PipelineSourceSelection(local.toUri(), digest)
    }

    private fun menu(
        server: TestServer,
        source: PipelineSourceSelection,
    ): ActionContextResult {
        val subject = ActionContextSubject(workflow = ActionWorkflowSelection(pipelineSource = source))
        val reply = await(server.actionContext(ActionContextSelection(subject)))
        return checkNotNull(reply.value) { reply.diagnostics.joinToString { it.message } }
    }

    private fun <T> await(reply: CompletableFuture<T>): T = reply.get(60, TimeUnit.SECONDS)
}
