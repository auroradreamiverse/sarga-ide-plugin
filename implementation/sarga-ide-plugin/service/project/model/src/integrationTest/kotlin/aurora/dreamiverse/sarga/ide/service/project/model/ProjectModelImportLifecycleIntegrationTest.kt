package aurora.dreamiverse.sarga.ide.service.project.model

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.integration.gradle.GradleAdapter
import aurora.dreamiverse.sarga.ide.integration.sarga.sdk.SargaSdkAdapter
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

class ProjectModelImportLifecycleIntegrationTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun refusesASecondRefreshWhileGradleIsLoadingTheSameProject() {
        writeProject()
        GradleAdapter().use { gradle ->
            SargaSdkAdapter().use { sdk ->
                val project = ProjectModelService(gradle, sdk, sdk)
                val opened = (project.open(root.toUri()) as Result.Success).value
                val grant = ActionGrant(opened.workspace, "gradle.import", true, "", "approved")
                val first = project.refresh(opened.workspace, grant)
                try {
                    awaitGradleConfiguration()
                    val second = project.refresh(opened.workspace, grant).events().use { it.toList().single() }
                    assertEquals(OperationPhase.FAILED, second.phase)
                    val failure = second.terminal as Result.Failure
                    assertEquals("project.import-active", failure.diagnostics.single().code)
                } finally {
                    Files.writeString(root.resolve("import.release"), "ready")
                }
                val finished = first.events().use { it.toList().last() }
                assertEquals(OperationPhase.COMPLETED, finished.phase)
                val imported = (finished.terminal as Result.Success).value
                assertEquals(opened.workspace.revision + 1, imported.workspace.revision)
                assertEquals(
                    "main",
                    imported.targets
                        .single()
                        .ref.target,
                )
            }
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
    fun cancelsTheOldGradleImportWhenNewPublishedEvidenceChangesTheWorkspaceRevision() {
        writeProject()
        val declaration = root.resolve("sarga.project.json")
        val published =
            """
            {
              "schemaVersion":1,
              "projects":[{"projectPath":":","directory":""}],
              "targets":[{"id":":main","kind":"MODEL","providerClass":"gallery.MainModel"}]
            }
            """.trimIndent()
        Files.writeString(declaration, published)
        GradleAdapter().use { gradle ->
            SargaSdkAdapter().use { sdk ->
                val project = ProjectModelService(gradle, sdk, sdk)
                val opened = (project.open(root.toUri()) as Result.Success).value
                val declared = opened.targets.single()
                assertEquals("main", declared.ref.target)
                val grant = ActionGrant(opened.workspace, "gradle.import", true, "", "approved")
                val import = project.refresh(opened.workspace, grant)
                val refreshed =
                    try {
                        awaitGradleConfiguration()
                        Files.writeString(declaration, "$published\n")
                        (project.open(root.toUri()) as Result.Success).value
                    } finally {
                        Files.writeString(root.resolve("import.release"), "ready")
                    }

                val outcome = import.events().use { it.toList().last() }
                assertEquals(OperationPhase.CANCELLED, outcome.phase)
                assertEquals(opened.workspace.revision + 1, refreshed.workspace.revision)
                assertEquals(refreshed, (project.current(refreshed.workspace) as Result.Success).value)
                assertTrue(project.current(opened.workspace) is Result.Failure)
            }
        }
    }

    private fun writeProject() {
        val wrapper = Files.createDirectories(root.resolve("gradle/wrapper"))
        Files.copy(
            Path.of("../../../../gradle/wrapper/gradle-wrapper.properties"),
            wrapper.resolve("gradle-wrapper.properties"),
        )
        Files.writeString(
            root.resolve("settings.gradle.kts"),
            """
            rootProject.name = "concurrent-import-gallery"
            val marker = rootDir.resolve("import.started")
            val release = rootDir.resolve("import.release")
            val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.MINUTES.toNanos(1)
            marker.writeText("started")
            while (!release.exists() && System.nanoTime() < deadline) Thread.sleep(25)
            check(release.exists()) { "The import test did not release Gradle." }
            """.trimIndent(),
        )
        Files.writeString(root.resolve("build.gradle.kts"), "tasks.register(\"sargaCompile__main\")\n")
    }

    private fun awaitGradleConfiguration() {
        val marker = root.resolve("import.started")
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(CONFIGURATION_TIMEOUT_SECONDS)
        while (Files.notExists(marker) && System.nanoTime() < deadline) {
            TimeUnit.MILLISECONDS.sleep(MARKER_POLL_MILLIS)
        }
        assertTrue(Files.exists(marker), "Gradle did not reach the settings script.")
    }

    private companion object {
        const val CONFIGURATION_TIMEOUT_SECONDS = 40L
        const val MARKER_POLL_MILLIS = 25L
    }
}
