package aurora.dreamiverse.sarga.ide.service.project.scaffolding

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Bytes
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.FileChange
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldModuleParent
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldModulePlan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldModuleReview
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldModuleSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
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

        assertEquals(destination.toUri(), ScaffoldWriter().apply(root, plan) {})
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

        assertThrows(IllegalArgumentException::class.java) { ScaffoldWriter().apply(root, plan) {} }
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

        ScaffoldWriter().restore(destination, staged, listOf(written))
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

        val writer = ScaffoldWriter()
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
        assertFalse(Files.exists(staged))
    }

    @Test
    fun rollsBackSettingsAndUnchangedModuleWhenTheDeclarationConflictsDuringCommit() {
        val destination = Files.createDirectory(directory.resolve("lighting"))
        Files.createDirectory(destination.resolve("resources"))
        val build = Files.writeString(destination.resolve("build.gradle.kts"), "plugins { base }\n")
        val settings = Files.writeString(directory.resolve("settings.gradle.kts"), "rootProject.name = \"studio\"\n")
        val original = Files.readString(settings)
        val declaration = directory.resolve("sarga.project.json")
        val registration = change(settings, original + "include(\":lighting\")\n", exists = true)
        val projectDeclaration = change(declaration, """{"projects":["lighting"]}""", exists = false)
        val moved = directory.resolve("staged")

        ScaffoldRegistration.stage(registration).use { gradle ->
            ScaffoldRegistration.stage(projectDeclaration).use { graph ->
                Files.writeString(declaration, """{"projects":["authored"]}""")
                assertThrows(IllegalStateException::class.java) {
                    ScaffoldWriter().commit(
                        destination,
                        moved,
                        listOf(change(build, Files.readString(build), exists = false)),
                        listOf("resources"),
                        listOf(gradle, graph),
                    )
                }
            }
        }

        assertEquals(original, Files.readString(settings))
        assertEquals("""{"projects":["authored"]}""", Files.readString(declaration))
        assertFalse(Files.exists(destination))
        assertTrue(Files.isDirectory(moved.resolve("resources")))
    }

    @Test
    fun restoresOriginalRegistrationBytesAndKeepsLaterAuthorEditsToNewRegistration() {
        val path = Files.writeString(directory.resolve("settings.gradle.kts"), "original")
        ScaffoldRegistration.stage(change(path, "updated", exists = true)).use { registration ->
            registration.apply()
            assertEquals("updated", Files.readString(path))
            registration.restore()
            assertEquals("original", Files.readString(path))
        }
        val added = directory.resolve("sarga.project.json")
        ScaffoldRegistration.stage(change(added, "generated", exists = false)).use { registration ->
            registration.apply()
            Files.writeString(added, "author edits")
            assertThrows(IllegalStateException::class.java) { registration.restore() }
            assertEquals("author edits", Files.readString(added))
        }
    }

    @Test
    fun preventsOverlappingModuleWritesToTheSameProjectAndAllowsRetry() {
        val project = directory.toRealPath()
        val guard = ScaffoldModuleLock(project)
        guard.use {
            assertThrows(IllegalStateException::class.java) { ScaffoldModuleLock(project).use {} }
        }
        assertEquals("available", guard.use { "available" })
    }

    private fun change(
        path: Path,
        text: String,
        exists: Boolean,
    ): FileChange =
        FileChange(path.toUri(), if (exists) ScaffoldValidator.hash(path) else null, Bytes(text.encodeToByteArray()))

    private fun plan(
        root: Path,
        destination: Path,
        files: List<FileChange>,
    ): LocalModulePlan {
        val workspace = WorkspaceRef("review", root.toUri(), 1)
        val parent = ScaffoldModuleParent(":", root.toUri())
        val layout = ScaffoldModuleSelection(workspace, "catalogue", "declaration", parent, "empty-module", "art")
        val module = ScaffoldModuleReview(":art", "art", null, null, emptyList())
        val preview = ScaffoldModulePlan(layout, module, destination.toUri(), listOf("art"), emptyList(), "review")
        return LocalModulePlan(preview, files)
    }
}
