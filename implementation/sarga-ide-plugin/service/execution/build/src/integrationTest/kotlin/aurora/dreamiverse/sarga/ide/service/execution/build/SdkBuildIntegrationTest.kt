package aurora.dreamiverse.sarga.ide.service.execution.build

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import aurora.dreamiverse.sarga.ide.integration.gradle.GradleAdapter
import aurora.dreamiverse.sarga.ide.integration.sarga.sdk.SargaSdkAdapter
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipFile

@EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
class SdkBuildIntegrationTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun `compiles the SDK starter model through the selected build port and verifies the archive`() {
        val sdk = System.getenv("SARGA_SDK_EXECUTABLE")
        val workspace = WorkspaceRef("review", root.toUri(), 1)
        val target = TargetRef(workspace, ":", "main", sdk, "sdk-graph", SourceDialect.KOTLIN)
        val grant = ActionGrant(workspace, "compile", true, target.graphFingerprint, "approved")
        val build = BuildRequest(target, "main", "model", "jvm", "any", null, "compile", grant)
        GradleAdapter().use { gradle ->
            SargaSdkAdapter().use { adapter ->
                val starter = success(adapter.prepareScaffold(ScaffoldRequest(
                    workspace, root.toUri(), "gallery", "project", sdk, SourceDialect.KOTLIN,
                    "default", emptyList(), emptySet(), emptyList(), true,
                )))
                val model = starter.single { it.relativePath == "src/main/sarga/example/Main.sarga" }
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
                val service = BuildService(gradle, adapter)
                assertTrue(success(service.validate(build)).isEmpty())
                assertInstanceOf(Result.Failure::class.java, service.validate(build.copy(platform = "Android")))
                val operation = service.build(build)
                val result = success(operation.events().use { checkNotNull(it.toList().last().terminal) })
                assertEquals(build, result.request)
                val archive = checkNotNull(result.primary)
                assertEquals(operation.id, archive.producer)
                ZipFile(Path.of(archive.uri).toFile()).use { file ->
                    assertTrue(file.entries().asSequence().any { it.name.endsWith("example/MainModel.class") })
                }
            }
        }
    }

    private fun <T> success(result: Result<T>): T = when (result) {
        is Result.Success -> result.value
        is Result.Failure -> error(result.diagnostics.joinToString { it.message })
    }
}
