package aurora.dreamiverse.sarga.ide.contract.shared.contracts

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

class SharedContractsIntegrationTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun `a source edit retains the exact document revision and UTF-16 offsets`() {
        val file = directory.resolve("Review.sarga")
        Files.writeString(file, "val title = \"🎬 Review\"\nval enabled = true\n")
        val workspace = WorkspaceRef("review", directory.toUri(), 1L)
        val target = TargetRef(workspace, ":review", "preview", "sarga", "graph-1", SourceDialect.KOTLIN)
        val source = SourceSnapshot(target, file.toUri(), 3L, Files.readString(file))

        val start = source.text.indexOf("true")
        val edit = SourceEdit(SourceSpan(source.uri, source.version, Range(start, start + "true".length)), "false")
        val plan = EditPlan(target, listOf(edit), emptyList())
        val replacement = plan.changes.single()

        assertEquals(source.version, replacement.span.revision)
        assertEquals(source.uri, replacement.span.uri)
        assertEquals("true", source.text.substring(replacement.span.range.start, replacement.span.range.end))
        assertEquals("false", replacement.replacement)
        assertEquals(1, source.text.codePointCount(0, start).let { start - it })
    }
}
