package aurora.dreamiverse.sarga.ide.service.creative.artefacts

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactProjectionQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationReceiptRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardReceiptOutput
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardReceiptOwner
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardReceiptQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import aurora.dreamiverse.sarga.ide.integration.sarga.sdk.SargaSdkAdapter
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
class ArtefactServiceIntegrationTest {
    @TempDir
    lateinit var root: Path

    @Test
    @EnabledIfEnvironmentVariable(named = "SARGA_LOTUSRING_PROJECT", matches = ".+")
    fun browsesAndOpensTheExactLotusRingJarProducedByTheInstalledSdk() {
        val target = lotusBand()
        SargaSdkAdapter().use { sdk ->
            val providers = success(sdk.bind(target))
            val artefacts = ArtefactService(providers.artefacts)
            val query = ArtefactQuery(target, "jar", null, null)
            assertTrue(success(artefacts.browse(query)).items.isEmpty())

            val grant = ActionGrant(target.workspace, "compile", true, target.graphFingerprint, "approved")
            val request = BuildRequest(target, target.target, "model", "jvm", "any", null, "compile", grant)
            val operation = providers.build.build(request)
            val archive =
                operation.events().use { events ->
                    checkNotNull(success(checkNotNull(events.toList().last().terminal)).primary)
                }
            val listed = success(artefacts.browse(query.copy(producer = operation.id)))
            assertEquals(archive, listed.items.single().ref)
            assertNull(listed.items.single().representation)
            assertNull(listed.next)
            assertTrue(success(artefacts.browse(query.copy(format = "plan"))).items.isEmpty())
            assertTrue(
                success(artefacts.browse(query.copy(target = target.copy(graphFingerprint = "new")))).items.isEmpty(),
            )

            val preview = success(artefacts.open(archive))
            assertEquals(archive, preview.ref)
            assertFalse(preview.reconstructed)
            assertTrue(checkNotNull(preview.representation).lineSequence().any { it.endsWith("/LotusBandModel.class") })

            Files.writeString(Path.of(archive.uri), "new revision")
            assertEquals("artefact.modified", (artefacts.open(archive) as Result.Failure).diagnostics.single().code)
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "SARGA_UNREAL_ARTEFACT_PROJECT", matches = ".+")
    fun preservesReceiptPagesAndOpensTheRetainedUnrealMap() {
        val project = Path.of(checkNotNull(System.getenv("SARGA_UNREAL_ARTEFACT_PROJECT"))).toRealPath()
        val sdk = checkNotNull(System.getenv("SARGA_SDK_EXECUTABLE"))
        val workspace = WorkspaceRef("course-artefacts", project.toUri(), 1)
        val target =
            TargetRef(
                workspace,
                ":",
                "course",
                sdk,
                digest(project.resolve("sarga.project.json")),
                SourceDialect.KOTLIN,
            )
        SargaSdkAdapter().use { adapter ->
            val service = ArtefactService(success(adapter.bind(target)).artefacts, sdkReceipts = adapter)
            val query = ArtefactQuery(target, "sarga.artifact.uri", null, null, limit = 1)
            val first = success(service.browse(query))
            val next = checkNotNull(first.next)
            val second = success(service.browse(query.copy(cursor = next)))
            assertEquals(first.revision, second.revision)
            assertTrue(first.items.none { it.ref == second.items.single().ref })

            val map = success(service.browse(query.copy(stageId = "map"))).items.single()
            val operation = checkNotNull(map.metadata["operationId"])
            val provider = checkNotNull(map.metadata["producerId"])
            val scope = query.copy(operationId = operation, producerId = provider, stageId = "map")
            val scoped = success(service.browse(scope)).items.single()
            assertEquals(map.ref, scoped.ref)
            assertEquals("map", scoped.metadata["stageId"])
            assertNull(scoped.representation)
            val preview = success(service.open(scoped.ref))
            assertEquals(scoped.ref, preview.ref)
            assertEquals("Unreal map", preview.metadata["nativeKind"])
            assertEquals(preview.ref.identity, digest(Path.of(preview.ref.uri)))
            val link = PresentationReceiptRef(
                StoryboardReceiptOwner.SDK, workspace.root, checkNotNull(scoped.ref.receiptId), scoped.ref.identity,
            )
            val linked = success(service.openStoryboardReceipt(StoryboardReceiptQuery(workspace, link, target)))
            val retained = (linked as StoryboardReceiptOutput.Sdk).artefact
            assertEquals(link, retained.storyboardReceipt)
            assertEquals(scoped.ref.uri, retained.uri)
            assertEquals(scoped.ref.identity, retained.identity)

            val request = ArtefactProjectionQuery(scoped.ref, "nativeInventory", limit = 1)
            val projected = success(service.project(request))
            assertEquals(scoped.ref, projected.ref)
            val item = checkNotNull(projected.projection).items.single()
            assertEquals(scoped.ref.identity, item.digest)
            assertEquals(Path.of(scoped.ref.uri).fileName.toString(), item.relativeLocator)
            val foreign = scoped.ref.copy(target = target.copy(workspace = workspace.copy(revision = 2)))
            val rejected = service.project(request.copy(ref = foreign)) as Result.Failure
            assertEquals("artefact.workspace", rejected.diagnostics.single().code)
            assertTrue(success(service.browse(scope.copy(stageId = "missing-stage"))).items.isEmpty())
        }
    }

    @Test
    fun `returns verified metadata for a saved project descriptor and rejects a different workspace`() {
        val target = target()
        SargaSdkAdapter().use { sdk ->
            val artefacts = ArtefactService(success(sdk.bind(target)).artefacts)
            writeModel(sdk, target)
            val file = root.resolve("sarga.project.json")
            val contents = Files.readAllBytes(file)
            val identity = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(contents))
            val ref = ArtefactRef(file.toUri(), "json", identity, target, null, null)
            val preview = success(artefacts.open(ref))
            assertEquals(ref, preview.ref)
            assertEquals(contents.size.toString(), preview.metadata["bytes"])
            assertNull(preview.representation)
            assertEquals("artefact.metadata-only", preview.diagnostics.single().code)
            val other = ref.copy(target = target.copy(workspace = target.workspace.copy(revision = 2)))
            assertEquals("artefact.workspace", (artefacts.open(other) as Result.Failure).diagnostics.single().code)
            val stale = ArtefactQuery(checkNotNull(other.target), null, null, null)
            assertEquals("artefact.workspace", (artefacts.browse(stale) as Result.Failure).diagnostics.single().code)
        }
    }

    private fun target(): TargetRef {
        val sdk = System.getenv("SARGA_SDK_EXECUTABLE")
        return TargetRef(WorkspaceRef("artefacts", root.toUri(), 1), ":", "main", sdk, "graph", SourceDialect.KOTLIN)
    }

    private fun lotusBand(): TargetRef {
        val source = Path.of(checkNotNull(System.getenv("SARGA_LOTUSRING_PROJECT"))).resolve("lotus-ring")
        val project = Files.createDirectory(root.resolve("lotus-band")).toRealPath()
        val files =
            listOf("sarga.build.json", "sarga.run.json", "sarga.project.json", "blender-package.local.properties")
        files.forEach { file -> Files.copy(source.resolve(file), project.resolve(file)) }
        Files.walk(source.resolve("src")).use { paths ->
            paths.forEach { path -> Files.copy(path, project.resolve(source.relativize(path))) }
        }
        val workspace = WorkspaceRef("lotus-artefact", project.toUri(), 1)
        val sdk = checkNotNull(System.getenv("SARGA_SDK_EXECUTABLE"))
        return TargetRef(
            workspace,
            ":",
            "band",
            sdk,
            digest(project.resolve("sarga.project.json")),
            SourceDialect.KOTLIN,
        )
    }

    private fun digest(file: Path): String =
        HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file)))

    private fun writeModel(sdk: SargaSdkAdapter, target: TargetRef) {
        val request = ScaffoldRequest(
            target.workspace, root.toUri(), "gallery", "project", target.sdk, target.dialect,
            "default", emptyList(), emptySet(), emptyList(), true,
        )
        val model = success(sdk.prepareScaffold(request)).single { it.relativePath == "src/main/sarga/example/Main.sarga" }
        val authored = root.resolve(model.relativePath)
        Files.createDirectories(authored.parent)
        Files.write(authored, model.content.toByteArray())
        Files.writeString(root.resolve("sarga.project.json"), """
            {
              "schemaVersion": 1,
              "projects": [{"projectPath": ":", "directory": ""}],
              "targets": [{"id": ":main", "kind": "MODEL", "providerClass": "example.MainModel"}]
            }
        """.trimIndent())
    }

    private fun <T> success(result: Result<T>): T = when (result) {
        is Result.Success -> result.value
        is Result.Failure -> error(result.diagnostics.joinToString { it.message })
    }
}
