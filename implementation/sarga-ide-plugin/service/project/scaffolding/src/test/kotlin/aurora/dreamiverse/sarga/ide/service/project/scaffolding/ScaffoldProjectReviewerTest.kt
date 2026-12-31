package aurora.dreamiverse.sarga.ide.service.project.scaffolding

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldProjectSelection
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

internal class ScaffoldProjectReviewerTest {
    @TempDir
    lateinit var root: Path

    private val catalogue = ScaffoldCatalogue.bundled()
    private val reviewer = ScaffoldProjectReviewer(catalogue)

    @Test
    fun previewsGameOwnershipWithUserNamedFoldersWithoutWriting() {
        val input = game()
        val first = reviewer.review(input)
        val level = first.modules.single { it.id == ":levels:course" }
        assertEquals(root.toRealPath().resolve("Beacon Course").toUri(), first.destination)
        assertEquals(":levels:course:main", level.targetId)
        assertEquals(listOf(":components:prop"), level.dependencies)
        assertTrue("levels/course/unreal" in first.directories)
        assertTrue("gradle/wrapper/gradle-wrapper.jar" in first.files)
        assertTrue("delivery/package/build.gradle.kts" in first.files)
        assertFalse(Files.exists(Path.of(first.destination)))

        val second = reviewer.review(input.copy(folderNames = input.folderNames + ("assemblies" to "worlds")))
        assertNotEquals(first.revision, second.revision)
        assertTrue(second.modules.any { it.id == ":worlds:course" })
        assertEquals(first.revision, reviewer.review(input).revision)
    }

    @Test
    fun showsJavaSchemaOnlyForJavaAndKeepsFilmPlanningUnregistered() {
        val product = selection("animation", "product-animation", "java", "Lotus Product")
        val film = selection("animation", "film-production", "kotlin", "Court Story")
        val java = reviewer.review(product)
        assertTrue("schema-support/src/main/sarga" in java.directories)
        assertTrue(java.modules.any { it.id == ":schema-support" })
        val kotlin = reviewer.review(selection("animation", "product-animation", "kotlin", "Lotus Product"))
        assertTrue(kotlin.modules.none { it.id == ":schema-support" })

        val plans = reviewer.review(film)
        assertTrue("story/src/main/storyboards/library.yaml" in plans.files)
        assertTrue(plans.modules.none { it.id == ":story" || it.id.startsWith(":film:sequences:") })
    }

    @Test
    fun preservesTheExistingDestinationAndRejectsChangedOrAmbiguousInputs() {
        val original = game()
        Files.createDirectory(root.resolve(original.projectName))
        assertThrows(IllegalArgumentException::class.java) { reviewer.review(original) }
        val selection = original.copy(projectName = "Beacon Preview")
        assertThrows(
            IllegalArgumentException::class.java,
        ) { reviewer.review(selection.copy(catalogueRevision = "old")) }
        assertThrows(IllegalArgumentException::class.java) { reviewer.review(selection.copy(profileId = "unknown")) }
        assertThrows(
            IllegalArgumentException::class.java,
        ) { reviewer.review(selection.copy(projectName = "../outside")) }
        assertThrows(IllegalArgumentException::class.java) {
            reviewer.review(selection.copy(folderNames = selection.folderNames + ("assemblies" to "../outside")))
        }
        assertEquals(
            listOf(original.projectName),
            Files.list(root).use {
                it
                    .map { file ->
                        file.fileName.toString()
                    }.toList()
            },
        )
    }

    private fun game() =
        selection("game", "game", "kotlin", "Beacon Course").let {
            it.copy(folderNames = it.folderNames + ("assemblies" to "levels"))
        }

    private fun selection(
        type: String,
        layout: String,
        dialect: String,
        name: String,
    ): ScaffoldProjectSelection {
        val chosen = catalogue.resolve(type, layout)
        val fields = chosen.folderFields.filter { it.dialects.isEmpty() || dialect in it.dialects }
        return ScaffoldProjectSelection(
            catalogue.projectTypes().revision,
            type,
            layout,
            name,
            root.toUri(),
            dialect,
            fields.associate { it.id to it.suggestedName },
            chosen.profiles.firstOrNull()?.id,
        )
    }
}
