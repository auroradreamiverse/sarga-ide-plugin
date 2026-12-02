package aurora.dreamiverse.sarga.ide.service.creative.artefacts

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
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
    fun `browses and opens the exact JAR produced by the installed SDK`() {
        val target = target()
        SargaSdkAdapter().use { sdk ->
            writeModel(sdk, target)
            val providers = success(sdk.bind(target))
            val artefacts = ArtefactService(providers.artefacts)
            val query = ArtefactQuery(target, "jar", null, null)
            assertTrue(success(artefacts.browse(query)).items.isEmpty())

            val grant = ActionGrant(target.workspace, "compile", true, target.graphFingerprint, "approved")
            val request = BuildRequest(target, "main", "model", "jvm", "any", null, "compile", grant)
            val operation = providers.build.build(request)
            val archive = operation.events().use { events ->
                checkNotNull(success(checkNotNull(events.toList().last().terminal)).primary)
            }
            val listed = success(artefacts.browse(query.copy(producer = operation.id)))
            assertEquals(archive, listed.items.single().ref)
            assertNull(listed.items.single().representation)
            assertNull(listed.next)
            assertTrue(success(artefacts.browse(query.copy(format = "plan"))).items.isEmpty())
            assertTrue(success(artefacts.browse(query.copy(target = target.copy(graphFingerprint = "new")))).items.isEmpty())

            val preview = success(artefacts.open(archive))
            assertEquals(archive, preview.ref)
            assertFalse(preview.reconstructed)
            assertTrue(checkNotNull(preview.representation).lineSequence().any { it == "example/MainModel.class" })

            Files.writeString(Path.of(archive.uri), "new revision")
            assertEquals("artefact.modified", (artefacts.open(archive) as Result.Failure).diagnostics.single().code)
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
        }
    }

    private fun target(): TargetRef {
        val sdk = System.getenv("SARGA_SDK_EXECUTABLE")
        return TargetRef(WorkspaceRef("artefacts", root.toUri(), 1), ":", "main", sdk, "graph", SourceDialect.KOTLIN)
    }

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
