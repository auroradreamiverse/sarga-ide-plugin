package aurora.dreamiverse.sarga.ide.integration.gradle

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.GradleTaskRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipFile

class GradleAdapterIntegrationTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun `imports and executes one reviewed Gradle task through the wrapper distribution`() {
        writeProject()
        val workspace = WorkspaceRef("review", directory.toUri(), 1L)
        GradleAdapter().use { adapter ->
            val approvedImport = ActionGrant(workspace, "gradle.import", true, "", "approved")
            val model = value(adapter.readModel(workspace, approvedImport))
            val target = model.project.targets.single().ref
            val task = ":sargaCompile__main"
            assertEquals(SourceDialect.KOTLIN, model.project.dialect)
            assertTrue(task in model.taskPaths)

            val approval = ActionGrant(workspace, task, true, target.graphFingerprint, "approved")
            val operation = adapter.invoke(GradleTaskRequest(target, task, emptyList(), approval))
            val events = operation.events().use { it.toList() }
            val result = checkNotNull(events.last().terminal) as Result.Success
            val jar = checkNotNull(result.value.primary)
            assertTrue(events.any { it.stage == task && it.phase == OperationPhase.RUNNING })
            assertEquals(operation.id, jar.producer)
            ZipFile(Path.of(jar.uri).toFile()).use { archive ->
                assertTrue(archive.entries().asSequence().any { it.name == "Review.sarga" })
            }
        }
    }

    @Test
    fun importsAProjectWithoutWrapperMetadataThroughTheToolingApi() {
        writeProject(withWrapper = false)
        val workspace = WorkspaceRef("review", directory.toUri(), 1L)
        val grant = ActionGrant(workspace, "gradle.import", true, "", "approved")
        GradleAdapter(GradleConnections(GradleResultMapper(sdkHome = null))).use { adapter ->
            val model = value(adapter.readModel(workspace, grant))
            assertEquals(SourceDialect.KOTLIN, model.project.dialect)
            assertTrue(":sargaCompile__main" in model.taskPaths)
            val target = model.project.targets.single()
            assertEquals("sarga", target.ref.sdk)
        }
    }

    private fun <T> value(operation: Operation<T>): T {
        val terminal = operation.events().use { it.toList().last() }.terminal
        return when (terminal) {
            is Result.Success -> terminal.value
            is Result.Failure -> error(terminal.diagnostics.joinToString { it.message })
            null -> error("Gradle operation ended without a result.")
        }
    }

    private fun writeProject(withWrapper: Boolean = true) {
        if (withWrapper) {
            val gradle = Files.createDirectories(directory.resolve("gradle/wrapper"))
            val wrapper = Path.of("../../../gradle/wrapper/gradle-wrapper.properties")
            Files.copy(wrapper, gradle.resolve("gradle-wrapper.properties"))
        }
        Files.writeString(directory.resolve("settings.gradle.kts"), "rootProject.name = \"review\"")
        Files.writeString(directory.resolve("gradle.properties"), "sarga.dialect=kotlin\n")
        val sources = Files.createDirectories(directory.resolve("src/main/sarga"))
        Files.writeString(sources.resolve("Review.sarga"), "val review = true\n")
        Files.writeString(
            directory.resolve("build.gradle.kts"),
            """
            plugins { base }
            tasks.register<Jar>("sargaCompile__main") {
                from("src/main/sarga")
                destinationDirectory.set(layout.buildDirectory.dir("sarga/targets/main/compiled"))
                archiveFileName.set("code.jar")
            }
            """.trimIndent(),
        )
    }
}
