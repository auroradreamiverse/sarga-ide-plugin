package aurora.dreamiverse.sarga.ide.integration.gradle

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.GradleTaskRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

class GradleDependentTaskIntegrationTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun reportsDependencyProgressAndPublishesOnlyOutputsOfTheSelectedTarget() {
        writeProject()
        val workspace = WorkspaceRef("gallery", root.toRealPath().toUri(), 1L)
        val approveImport = ActionGrant(workspace, "gradle.import", true, "", "reviewed import")
        val task = ":sargaPackage__main"
        GradleAdapter().use { adapter ->
            val model = value(adapter.readModel(workspace, approveImport).events().use { it.toList().last().terminal })
            val target =
                model.project.targets
                    .single { it.ref.module == ":" && it.ref.target == "main" }
                    .ref
            val approveTask = ActionGrant(workspace, task, true, target.graphFingerprint, "reviewed package")
            val request = GradleTaskRequest(target, task, emptyList(), approveTask)
            val events = adapter.invoke(request).events().use { it.toList() }
            val output = value(events.last().terminal)

            val produced = output.produced.map { Path.of(it.uri) }
            val targetDirectory = root.toRealPath().resolve("build/sarga/targets/main")
            assertEquals(
                listOf(targetDirectory.resolve("resources"), targetDirectory.resolve("compiled/code.jar")),
                produced,
            )
            assertEquals(output.produced.first(), output.primary)
            assertEquals("gallery preview", Files.readString(produced.first().resolve("preview.txt")))
            assertTrue(Files.isRegularFile(produced.last()))

            val otherTasks = listOf(":sargaCompile__review", ":materials:sargaCompile__main")
            val excluded = events.filter { it.stage in otherTasks && it.phase == OperationPhase.COMPLETED }
            assertEquals(otherTasks.toSet(), excluded.map { it.stage }.toSet())
            assertTrue(excluded.all { it.outputs.isEmpty() })
        }
    }

    private fun writeProject() {
        Files.writeString(root.resolve("settings.gradle"), "rootProject.name = 'gallery'\ninclude ':materials'\n")
        writeModule(root, listOf("main", "review"), rootTasks)
        writeModule(Files.createDirectory(root.resolve("materials")), listOf("main"))
        val resources = Files.createDirectories(root.resolve("preview"))
        Files.writeString(resources.resolve("preview.txt"), "gallery preview")
    }

    private fun writeModule(
        directory: Path,
        targets: List<String>,
        extraTasks: String = "",
    ) {
        for (target in targets) {
            val sources = Files.createDirectories(directory.resolve("src/$target/sarga"))
            Files.writeString(sources.resolve("Gallery.sarga"), "val gallery = true\n")
        }
        val declarations = targets.joinToString(", ") { "'$it'" }
        Files.writeString(
            directory.resolve("build.gradle"),
            "def targets = [$declarations]\n$compileTasks\n$extraTasks",
        )
    }

    private fun <T> value(terminal: Result<T>?): T =
        when (terminal) {
            is Result.Success -> terminal.value
            is Result.Failure -> error(terminal.diagnostics.joinToString { it.message })
            null -> error("Gradle operation ended without a result.")
        }

    private companion object {
        val compileTasks =
            """
            targets.each { target ->
                tasks.register('sargaCompile__' + target, Jar) {
                    from('src/' + target + '/sarga')
                    destinationDirectory.set(layout.buildDirectory.dir('sarga/targets/' + target + '/compiled'))
                    archiveFileName.set('code.jar')
                }
            }
            """.trimIndent()

        val rootTasks =
            """
            tasks.register('sargaPackage__main', Sync) {
                dependsOn('sargaCompile__main', 'sargaCompile__review', ':materials:sargaCompile__main')
                from('preview')
                into(layout.buildDirectory.dir('sarga/targets/main/resources'))
            }
            """.trimIndent()
    }
}
