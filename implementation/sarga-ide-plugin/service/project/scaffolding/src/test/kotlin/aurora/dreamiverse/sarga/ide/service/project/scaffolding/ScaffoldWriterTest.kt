package aurora.dreamiverse.sarga.ide.service.project.scaffolding

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Bytes
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.FileChange
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldPlan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import aurora.dreamiverse.sarga.ide.integration.gradle.GradleAdapter
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

class ScaffoldWriterTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun `preserves the reviewed settings bytes and adds only the new module`() {
        val root = directory.toRealPath()
        val destination = root.resolve("art")
        val settings = Files.writeString(root.resolve("settings.gradle.kts"), "rootProject.name = \"review\"\n")
        val previous = Files.readString(settings)
        val newSettings = previous + "include(\":art\")\n"
        val moduleFile = destination.resolve("build.gradle.kts")
        val plan = plan(root, destination, listOf(
            FileChange(moduleFile.toUri(), null, Bytes("plugins { base }\n".encodeToByteArray())),
            FileChange(settings.toUri(), ScaffoldValidator.hash(settings), Bytes(newSettings.encodeToByteArray())),
        ))

        GradleAdapter().use { gradle ->
            assertEquals(destination.toUri(), ScaffoldWriter(ScaffoldValidator(gradle)).apply(plan))
        }
        assertEquals(newSettings, Files.readString(settings))
        assertEquals("plugins { base }\n", Files.readString(moduleFile))
    }

    @Test
    fun `leaves the selected destination untouched when a reviewed write points outside it`() {
        val root = directory.toRealPath()
        val destination = root.resolve("art")
        Files.writeString(root.resolve("settings.gradle.kts"), "rootProject.name = \"review\"\n")
        val neighbour = Files.writeString(root.resolve("untouched.txt"), "reviewed artist work")
        val plan = plan(root, destination, listOf(
            FileChange(destination.resolve("build.gradle.kts").toUri(), null, Bytes(ByteArray(0))),
            FileChange(neighbour.toUri(), ScaffoldValidator.hash(neighbour), Bytes(ByteArray(0))),
        ))

        GradleAdapter().use { gradle ->
            assertThrows(IllegalArgumentException::class.java) { ScaffoldWriter(ScaffoldValidator(gradle)).apply(plan) }
        }
        assertFalse(Files.exists(destination))
        assertEquals("reviewed artist work", Files.readString(neighbour))
    }

    @Test
    fun rollsBackTheExactGeneratedFilesAfterRegistrationFails() {
        val destination = Files.createDirectory(directory.resolve("lighting"))
        val sources = Files.createDirectories(destination.resolve("src/main/sarga"))
        val model = Files.writeString(sources.resolve("Scene.sarga"), "val name = \"lighting\"\n")
        val written = FileChange(model.toUri(), null, Bytes(Files.readAllBytes(model)))
        val staged = directory.resolve("staged")

        GradleAdapter().use { gradle ->
            ScaffoldWriter(ScaffoldValidator(gradle)).restore(destination, staged, listOf(written))
        }
        assertFalse(Files.exists(destination))
        assertEquals("val name = \"lighting\"\n", Files.readString(staged.resolve("src/main/sarga/Scene.sarga")))
    }

    @Test
    fun preservesEditedOrAddedFilesIfModuleRegistrationCannotBeRolledBack() {
        val destination = Files.createDirectory(directory.resolve("lighting"))
        val build = Files.writeString(destination.resolve("build.gradle.kts"), "plugins { base }\n")
        val written = FileChange(build.toUri(), null, Bytes(Files.readAllBytes(build)))
        val staged = directory.resolve("staged")
        val notes = Files.writeString(destination.resolve("artist-notes.txt"), "lighting changes")

        GradleAdapter().use { gradle ->
            val writer = ScaffoldWriter(ScaffoldValidator(gradle))
            assertThrows(IllegalStateException::class.java) { writer.restore(destination, staged, listOf(written)) }
            assertEquals("lighting changes", Files.readString(notes))
            Files.delete(notes)

            Files.writeString(build, "plugins { java }\n")
            assertThrows(IllegalStateException::class.java) { writer.restore(destination, staged, listOf(written)) }
            assertEquals("plugins { java }\n", Files.readString(build))
            Files.delete(build)

            Files.createDirectory(build)
            assertThrows(IllegalStateException::class.java) { writer.restore(destination, staged, listOf(written)) }
            assertTrue(Files.isDirectory(build))
        }
        assertFalse(Files.exists(staged))
    }

    private fun plan(root: Path, destination: Path, files: List<FileChange>): ScaffoldPlan {
        val draft = ScaffoldPlan(WorkspaceRef("review", root.toUri(), 1), destination.toUri(), "", files, emptyList())
        return draft.copy(fingerprint = ScaffoldValidator.fingerprint(draft))
    }
}
