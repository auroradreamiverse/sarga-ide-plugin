package aurora.dreamiverse.sarga.ide.service.project.scaffolding

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldProjectSelection
import aurora.dreamiverse.sarga.ide.integration.gradle.GradleAdapter
import com.fasterxml.jackson.databind.ObjectMapper
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

internal class LocalScaffoldPlanTest {
    @TempDir
    lateinit var root: Path

    private val reader = ScaffoldCatalogue.bundled()

    @Test
    fun appliesTheExactJavaProductPlanWithSourcesAndExecutableWrapper() {
        val plan = ScaffoldProjectReviewer(reader).prepare(select("animation", "product-animation", "java"))
        GradleAdapter().use { gradle -> ScaffoldWriter(ScaffoldValidator(gradle)).apply(plan) }

        for (change in plan.changes) {
            assertArrayEquals(
                change.after.toByteArray(),
                Files.readAllBytes(Path.of(change.path)),
            )
        }
        val destination = Path.of(plan.review.destination)
        assertTrue(plan.review.directories.all { Files.isDirectory(destination.resolve(it)) })
        if ("posix" in destination.fileSystem.supportedFileAttributeViews()) {
            assertTrue(Files.isExecutable(destination.resolve("gradlew")))
        }
        assertFalse(Files.exists(destination.resolve(".gradle")))

        val graph = ObjectMapper().readTree(destination.resolve("sarga.project.json").toFile())
        val component = graph.path("targets").single { it.path("id").asText() == ":product:components:model:main" }
        assertEquals(
            "java",
            component
                .path("sourceRoots")
                .first()
                .path("dialect")
                .asText(),
        )
        val source =
            destination.resolve(
                "product/components/model/src/main/sarga/sargaproject/m_component/StarterModel.sarga",
            )
        assertTrue(Files.readString(source).contains("implements CreativeModelProvider"))
        val storyboard = destination.resolve("product/assemblies/complete-product/storyboards/library.yaml")
        assertTrue(Files.readString(storyboard).contains("title: \"complete-product\""))
        assertTrue(
            Files.readString(destination.resolve("settings.gradle.kts")).contains("include(\":schema-support\")"),
        )
    }

    @Test
    fun preservesACompetingDestinationAndCleansUpStaging() {
        val plan = ScaffoldProjectReviewer(reader).prepare(select("game", "game", "kotlin"))
        val destination = Files.createDirectory(Path.of(plan.review.destination))
        val work = Files.writeString(destination.resolve("concept.txt"), "Unreal scene notes")
        GradleAdapter().use { gradle ->
            assertThrows(IllegalArgumentException::class.java) { ScaffoldWriter(ScaffoldValidator(gradle)).apply(plan) }
        }
        assertEquals("Unreal scene notes", Files.readString(work))
        assertEquals(listOf(destination), Files.list(root.toRealPath()).use { it.toList() })
    }

    @Test
    fun detectsAChangedTemplateAndRejectsADamagedBundledWrapper() {
        val original = select("animation", "film-production", "kotlin")
        val edited = catalogueOverride("templates/StarterModel-kotlin.sarga.template") { it + "\n".encodeToByteArray() }
        val selection = original.copy(catalogueRevision = edited.projectTypes().revision)
        val newPlan = ScaffoldProjectReviewer(edited).prepare(selection)
        val oldPlan = ScaffoldProjectReviewer(reader).prepare(original)
        assertEquals(oldPlan.review.files, newPlan.review.files)
        assertNotEquals(oldPlan.review.revision, newPlan.review.revision)
        val damaged = catalogueOverride("wrapper/gradle/wrapper/gradle-wrapper.jar") { it.copyOf().apply { set(0, 0) } }
        assertThrows(IllegalArgumentException::class.java) {
            ScaffoldProjectReviewer(damaged).prepare(original.copy(catalogueRevision = damaged.projectTypes().revision))
        }
        assertFalse(Files.exists(Path.of(oldPlan.review.destination)))
    }

    private fun select(
        type: String,
        layout: String,
        dialect: String,
    ): ScaffoldProjectSelection {
        val definition = reader.resolve(type, layout)
        val fields = definition.folderFields.filter { it.dialects.isEmpty() || dialect in it.dialects }
        return ScaffoldProjectSelection(
            reader.projectTypes().revision,
            type,
            layout,
            "Creative Workspace",
            root.toUri(),
            dialect,
            fields.associate { it.id to it.suggestedName },
            definition.profiles.firstOrNull()?.id,
        )
    }

    private fun catalogueOverride(
        path: String,
        change: (ByteArray) -> ByteArray,
    ): ScaffoldCatalogue =
        ScaffoldCatalogue.read { name ->
            LocalScaffoldPlanTest::class.java.getResourceAsStream("/scaffolding/$name")?.use {
                val bytes = it.readAllBytes()
                if (name == path) change(bytes) else bytes
            }
        }
}
