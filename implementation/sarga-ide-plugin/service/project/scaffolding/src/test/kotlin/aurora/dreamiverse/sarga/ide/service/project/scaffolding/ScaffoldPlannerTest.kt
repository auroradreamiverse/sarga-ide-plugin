package aurora.dreamiverse.sarga.ide.service.project.scaffolding

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Bytes
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StarterFile
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

class ScaffoldPlannerTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun setsTheDialectEvenWhenTheGradleStarterHasNoPropertiesFile() {
        val workspace = root.toRealPath()
        val destination = workspace.resolve("lighting")
        val layout = ScaffoldLayout(workspace, destination, "", null, sample = false)

        val plan = ScaffoldPlanner().prepare(request(workspace), layout, starter)
        val properties = plan.changes.single { Path.of(it.path).fileName.toString() == "gradle.properties" }
        assertEquals(
            "sarga.dialect=kotlin",
            properties.after
                .toByteArray()
                .decodeToString()
                .trim(),
        )
        assertFalse(Files.exists(destination))
    }

    @Test
    fun refusesToPreviewStarterFilesThatWouldOverwriteTheDirectoryOrEscapeIt() {
        val workspace = root.toRealPath()
        val destination = workspace.resolve("lighting")
        val notes = Files.writeString(workspace.resolve("artist-notes.txt"), "reviewed lights")
        val layout = ScaffoldLayout(workspace, destination, "", null, sample = false)
        val planner = ScaffoldPlanner()

        for (path in listOf(".", "../artist-notes.txt")) {
            val failure =
                assertThrows(IllegalArgumentException::class.java) {
                    planner.prepare(request(workspace), layout, starter + file(path, "lighting changes"))
                }
            assertTrue(failure.message.orEmpty().contains("invalid relative path"))
            assertFalse(Files.exists(destination))
            assertEquals("reviewed lights", Files.readString(notes))
        }
    }

    @Test
    fun refusesToRegisterASampleWhenItsBuildHasNoSargaPluginBlock() {
        val workspace = root.toRealPath()
        val settings = Files.writeString(workspace.resolve("settings.gradle.kts"), "rootProject.name = \"gallery\"\n")
        val gradle = Files.createDirectory(workspace.resolve("gradle"))
        Files.writeString(gradle.resolve("libs.versions.toml"), CATALOGUE)
        val destination = workspace.resolve("lighting")
        val layout = ScaffoldLayout(workspace, destination, ":lighting", settings, sample = true)
        val request = request(workspace).copy(kind = "module", starter = "default")
        val incompatible = listOf(file("build.gradle.kts", "description = \"Lighting assets\"\n"))

        val failure =
            assertThrows(IllegalArgumentException::class.java) {
                ScaffoldPlanner().prepare(request, layout, incompatible)
            }
        assertTrue(failure.message.orEmpty().contains("has no supported Sarga Gradle plugin block"))
        assertEquals("rootProject.name = \"gallery\"\n", Files.readString(settings))
        assertFalse(Files.exists(destination))
    }

    private fun request(workspace: Path): ScaffoldRequest =
        ScaffoldRequest(
            WorkspaceRef("gallery", workspace.toUri(), 1),
            workspace.toUri(),
            "lighting",
            "project",
            "sarga",
            SourceDialect.KOTLIN,
            "empty",
            emptyList(),
            emptySet(),
            emptyList(),
            wrapper = false,
        )

    private fun file(
        path: String,
        contents: String,
    ): StarterFile = StarterFile(path, Bytes(contents.encodeToByteArray()), false)

    private val starter =
        listOf(
            file("build.gradle.kts", "plugins {\n    alias(libs.plugins.sarga)\n}\n"),
            file("settings.gradle.kts", "rootProject.name = \"sarga-starter\"\n"),
            file("gradle/libs.versions.toml", CATALOGUE),
        )

    private companion object {
        const val CATALOGUE = "[plugins]\nsarga = { id = \"aurora.dreamiverse.sarga\", version = \"0.1.0-SNAPSHOT\" }\n"
    }
}
