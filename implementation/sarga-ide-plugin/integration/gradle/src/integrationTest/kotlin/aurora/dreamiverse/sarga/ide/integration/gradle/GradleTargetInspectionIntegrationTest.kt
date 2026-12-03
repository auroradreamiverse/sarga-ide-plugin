package aurora.dreamiverse.sarga.ide.integration.gradle

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.APPEND
import java.util.concurrent.TimeUnit

@EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
class GradleTargetInspectionIntegrationTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun `imports custom Sarga roots using the installed SDK starter and target inspection`() {
        val project = directory.resolve("gallery")
        val init = ProcessBuilder(System.getenv("SARGA_SDK_EXECUTABLE"), "init", project.toString())
            .directory(directory.toFile())
            .redirectErrorStream(true)
            .redirectOutput(directory.resolve("sarga-init.log").toFile())
            .start()
        if (!init.waitFor(90, TimeUnit.SECONDS)) {
            init.destroyForcibly()
            error("Sarga starter creation timed out.")
        }
        check(init.exitValue() == 0) { Files.readString(directory.resolve("sarga-init.log")) }
        val sargaSources = Files.createDirectories(project.resolve("gallery/models"))
        val kotlinSources = Files.createDirectories(project.resolve("gallery/interop"))
        Files.writeString(
            project.resolve("build.gradle.kts"),
            "\nsarga.targets.named(\"main\") {\n" +
                "    sourceRoots.pair(\"gallery\", \"gallery/models\", \"gallery/interop\")\n}\n",
            APPEND,
        )
        val workspace = WorkspaceRef("gallery", project.toUri(), 1)
        val grant = ActionGrant(workspace, "gradle.import", true, "", "approved")
        GradleAdapter().use { gradle ->
            val terminal = gradle.readModel(workspace, grant).events().use { it.toList().last().terminal }
            val model = when (terminal) {
                is Result.Success -> terminal.value
                is Result.Failure -> error(terminal.diagnostics.joinToString { it.message })
                null -> error("Gradle import ended without a result.")
            }
            val main = model.project.targets.single { it.ref.target == "main" }
            val expected = listOf(sargaSources, kotlinSources).map { it.toRealPath().toUri() }
            assertTrue(main.sources.containsAll(expected), main.sources.toString())
        }
    }
}
