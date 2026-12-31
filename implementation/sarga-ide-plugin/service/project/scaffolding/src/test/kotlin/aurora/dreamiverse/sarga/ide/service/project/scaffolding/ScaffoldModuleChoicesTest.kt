package aurora.dreamiverse.sarga.ide.service.project.scaffolding

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

internal class ScaffoldModuleChoicesTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun exposesTheGameLayoutsAndTargetlessPublishedOwnerInJava() {
        val project = root.toRealPath()
        val level = Files.createDirectories(project.resolve("worlds/course"))
        Files.writeString(
            project.resolve("sarga.project.json"),
            """
            {
              "schemaVersion": 1,
              "projects": [{"projectPath": ":", "directory": ""}, {"projectPath": ":worlds:course", "directory": "worlds/course"}],
              "targets": []
            }
            """.trimIndent(),
        )
        Files.writeString(
            project.resolve("sarga.ide.yaml"),
            "schemaVersion: 1\nprojectType: game\nlayout: game\nlayoutRevision: 1\nprofile: unreal-desktop\n",
        )
        val options = ScaffoldModuleChoices(ScaffoldCatalogue.bundled()).context(snapshot(project))
        assertEquals(SourceDialect.JAVA, options.dialect)
        assertEquals(listOf(":", ":worlds:course"), options.parents.map { it.id })
        assertEquals(level.toUri(), options.parents.last().directory)
        assertTrue(options.layouts.any { it.id == "content-assembly" })
        assertTrue(options.layouts.any { it.id == "empty-module" })
        assertTrue(Files.notExists(project.resolve("gradlew")))
    }

    @Test
    fun usesSharedLayoutsForAnExistingProjectAndRejectsEscapingDeclarations() {
        val project = root.toRealPath()
        val existing = Files.createDirectories(project.resolve("art/props"))
        val snapshot = snapshot(project).copy(declaredModules = mapOf(":art:props" to existing.toUri()))
        val choices = ScaffoldModuleChoices(ScaffoldCatalogue.bundled())
        assertEquals(listOf("Empty module"), choices.context(snapshot).layouts.map { it.label })
        assertEquals(listOf(":", ":art:props"), choices.context(snapshot).parents.map { it.id })
        Files.writeString(
            project.resolve("sarga.project.json"),
            """
            {
              "schemaVersion": 1,
              "projects": [{"projectPath": ":", "directory": ""}, {"projectPath": ":outside", "directory": "../outside"}]
            }
            """.trimIndent(),
        )
        assertThrows(IllegalArgumentException::class.java) { choices.context(snapshot) }
    }

    private fun snapshot(project: Path) =
        ProjectSnapshot(
            WorkspaceRef("course", project.toUri(), 1),
            SourceDialect.JAVA,
            emptyList(),
            null,
            emptyList(),
        )
}
