package aurora.dreamiverse.sarga.ide.service.project.scaffolding

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

internal class ScaffoldCatalogueTest {
    @Test
    fun loadsEditorChoicesAndTheirReviewedLayoutFromTheBundle() {
        val catalogue = ScaffoldCatalogue.bundled()
        val display = catalogue.projectTypes()
        assertEquals(listOf("Animation", "Game"), display.projectTypes.map { it.label })
        val film =
            display.projectTypes
                .first()
                .layouts
                .first()
        assertEquals("Film production", film.label)
        assertEquals(listOf("kotlin", "java"), film.dialects)
        val definition = catalogue.resolve("animation", "film-production")
        assertEquals(film.revision, definition.revision)
        assertEquals("src/main/sarga", definition.moduleLayouts.first().sourceRoot)
        assertTrue(definition.moduleLayouts.first().registerGradleModule)
        assertTrue(!definition.moduleLayouts.last().registerGradleModule)
        assertEquals("empty-module", catalogue.sharedLayout("empty-module").id)
        assertEquals(display.revision, ScaffoldCatalogue.bundled().projectTypes().revision)
    }

    @Test
    fun addsAProjectTypeOnlyThroughYamlAndPinsTheResolvedTemplateBytes() {
        val extra =
            """
            - id: visualisation
              label: Product visualisation
              layouts:
                - id: product-animation
                  label: Product studio
                  definition: layouts/product-animation.yaml
            """.trimIndent().prependIndent("  ")
        val index = text("catalogue.yaml").replace("\nsharedModuleLayouts:", "\n$extra\nsharedModuleLayouts:")
        val catalogue =
            ScaffoldCatalogue.read { name ->
                if (name == "catalogue.yaml") index.encodeToByteArray() else resource(name)
            }
        val display = catalogue.projectTypes()
        assertEquals("Product visualisation", display.projectTypes.last().label)
        assertEquals(
            "Product studio",
            display.projectTypes
                .last()
                .layouts
                .single()
                .label,
        )
        assertEquals(
            "src/main/sarga",
            catalogue
                .resolve("visualisation", "product-animation")
                .moduleLayouts
                .single()
                .sourceRoot,
        )

        val changed =
            ScaffoldCatalogue.read { name ->
                when (name) {
                    "catalogue.yaml" -> index.encodeToByteArray()
                    "templates/settings.gradle.kts.template" -> (text(name) + "\n").encodeToByteArray()
                    else -> resource(name)
                }
            }
        assertNotEquals(display.revision, changed.projectTypes().revision)
    }

    @Test
    fun rejectsAmbiguousLayoutsAndReferencesOutsideThePackagedResources() {
        val path = "layouts/film-production.yaml"
        val cases =
            listOf(
                "revision: 1" to "revision: 1\nrevision: 2",
                "id: film-production" to "id: product-animation",
                "templates/settings.gradle.kts.template" to "templates/../../settings.gradle.kts",
                "templates/settings.gradle.kts.template" to "templates/missing.template",
                "{production}/src/main/storyboards" to "{unknown}/src/main/storyboards",
                "dialects: [kotlin, java]" to "dialects: [kotlin, kotlin]",
            )
        for ((original, replacement) in cases) {
            assertThrows(RuntimeException::class.java) {
                ScaffoldCatalogue.read { name ->
                    if (name == path) text(name).replace(original, replacement).encodeToByteArray() else resource(name)
                }
            }
        }
    }

    private fun text(name: String): String = checkNotNull(resource(name)).decodeToString()

    private fun resource(name: String): ByteArray? =
        ScaffoldCatalogueTest::class.java.getResourceAsStream("/scaffolding/$name")?.use { it.readBytes() }
}
