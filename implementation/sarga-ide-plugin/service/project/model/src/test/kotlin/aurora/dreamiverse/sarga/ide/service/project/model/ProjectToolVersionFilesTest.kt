package aurora.dreamiverse.sarga.ide.service.project.model

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectToolVersion
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectToolVersionDraft
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

class ProjectToolVersionFilesTest {
    @TempDir
    lateinit var root: Path

    private val reader = ProjectToolVersionFiles()
    private val workspace get() = WorkspaceRef("lotus-ring", root.toRealPath().toUri(), 1L)
    private val authored get() = root.resolve("sarga.run.json")
    private val graph get() = root.resolve("build/sarga/run-graph.json")
    private val blender = ProjectToolVersion("blender", "5.2.3", "5.2.3")
    private val blenderJson = """{"toolId":"blender","minVersion":"5.2.3","maxVersion":"5.2.3"}"""

    @Test
    fun readsGradleToolsAndTreatsAnExplicitEmptyListAsAuthoritative() {
        Files.writeString(authored, """{"tools":[$blenderJson]}""")
        Files.writeString(root.resolve("build.gradle.kts"), "plugins {}")
        publish("""{"tools":[]}""")
        val empty = reader.read(workspace)
        assertEquals("gradle", empty.owner)
        assertEquals(root.resolve("build.gradle.kts").toRealPath().toUri(), empty.source)
        assertTrue(empty.tools.isEmpty())
        publish(
            """
            {"tools":[{"toolId":"unreal","minVersion":"5.8.4","maxVersion":"5.8.4","installationPath":"/opt/UnrealEngine"}]}
            """.trimIndent(),
        )
        assertEquals(
            "unreal",
            reader
                .read(workspace)
                .tools
                .single()
                .toolId,
        )
        assertEquals(
            "/opt/UnrealEngine",
            reader
                .read(workspace)
                .tools
                .single()
                .installationPath,
        )
        assertNull(reader.read(workspace).revision)
    }

    @Test
    fun readsAuthoredFallbackAndChangesOnlyTheTopLevelToolArray() {
        val original = """{"pipelines": [{"id":"studio", "metadata":{"tools":[1,2]}}], "tools": [$blenderJson]}"""
        Files.writeString(authored, original)
        publish("{}")
        val loaded = reader.read(workspace)
        assertEquals("authored", loaded.owner)
        assertEquals(blender, loaded.tools.single())
        val ranged = blender.copy(maxVersion = "5.3.0", executablePath = "/opt/blender/bin/blender")
        val edit = reader.preview(ProjectToolVersionDraft(workspace, checkNotNull(loaded.revision), ranged))
        assertEquals(blender, edit.before)
        assertEquals(ranged, edit.after)
        assertEquals(original, Files.readString(authored))
        assertEquals("[$blenderJson]", original.substring(edit.start, edit.end))
        val revised = original.replaceRange(edit.start, edit.end, edit.replacement)
        assertTrue(revised.startsWith(original.take(edit.start)))
        assertTrue(revised.endsWith(original.substring(edit.end)))
        Files.writeString(authored, revised)
        assertEquals(listOf(ranged), reader.read(workspace).tools)
    }

    @Test
    fun insertsTheFirstRequirementWithoutReformattingExistingDeclarations() {
        val initial = "{\n  \"operations\": []\n}\n"
        Files.writeString(authored, initial)
        val revision = checkNotNull(reader.read(workspace).revision)
        val edit = reader.preview(ProjectToolVersionDraft(workspace, revision, blender))
        assertNull(edit.before)
        assertEquals(edit.start, edit.end)
        val revised = initial.replaceRange(edit.start, edit.end, edit.replacement)
        assertTrue(revised.startsWith("{\n  \"operations\": [],\n"))
        Files.writeString(authored, revised)
        assertEquals(listOf(blender), reader.read(workspace).tools)
    }

    @Test
    fun rejectsStaleRevisionsAndAChangedEffectiveOwner() {
        Files.writeString(authored, """{"tools":[$blenderJson]}""")
        val draft = ProjectToolVersionDraft(workspace, checkNotNull(reader.read(workspace).revision), blender)
        Files.writeString(authored, Files.readString(authored) + "\n")
        assertThrows(IllegalStateException::class.java) { reader.preview(draft) }
        val fresh = draft.copy(revision = checkNotNull(reader.read(workspace).revision))
        publish("""{"tools":[]}""")
        assertThrows(IllegalStateException::class.java) { reader.preview(fresh) }
        assertTrue(Files.readString(authored).contains(blenderJson))
    }

    @Test
    fun rejectsReversedOrMalformedVersionsAndConflictingPaths() {
        Files.writeString(authored, """{"tools":[$blenderJson]}""")
        val revision = checkNotNull(reader.read(workspace).revision)
        val invalid =
            listOf(
                blender.copy(minVersion = "5.10.0"),
                blender.copy(maxVersion = "5.2"),
                blender.copy(executablePath = "bin/blender"),
                blender.copy(executablePath = "/opt/blender", installationPath = "/opt"),
                blender.copy(toolId = ".."),
            )
        invalid.forEach { tool ->
            assertThrows(IllegalArgumentException::class.java) {
                reader.preview(ProjectToolVersionDraft(workspace, revision, tool))
            }
        }
        assertEquals(listOf(blender), reader.read(workspace).tools)
    }

    @Test
    fun reportsInvalidPublishedGraphWithoutFallingBackToAuthoredSettings() {
        Files.writeString(authored, """{"tools":[$blenderJson]}""")
        Files.createDirectories(graph.parent)
        Files.writeString(graph, """{"run":{}}""")
        assertEquals("invalid", reader.read(workspace).owner)
        assertTrue(checkNotNull(reader.read(workspace).reason).contains("Unsupported"))
        Files.delete(graph)
        Files.delete(authored)
        assertEquals("missing", reader.read(workspace).owner)
        assertFalse(Files.exists(authored))
    }

    private fun publish(run: String) {
        Files.createDirectories(graph.parent)
        Files.writeString(graph, """{"schemaVersion":1,"build":{},"run":$run}""")
    }
}
