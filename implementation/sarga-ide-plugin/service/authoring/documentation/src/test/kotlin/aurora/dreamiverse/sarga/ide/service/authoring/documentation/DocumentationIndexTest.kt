package aurora.dreamiverse.sarga.ide.service.authoring.documentation

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DocQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DocumentationEntry
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Page
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

class DocumentationIndexTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun `caches exact target dialect query and cursor and replaces older documentation revisions`() {
        val index = DocumentationIndex()
        val ref = target()
        val search = DocQuery(ref, null, "pipeline", null)
        val laterPage = search.copy(cursor = "steps")
        val first = Page(listOf(entry("pipeline", "Pipeline declaration")), "steps", "documentation-1")
        val steps = Page(listOf(entry("step", "Declare a pipeline step")), null, "documentation-1")

        index.put(search, first)
        index.put(laterPage, steps)
        assertEquals(first, index.read(search))
        assertEquals(steps, index.read(laterPage))
        assertNull(index.read(search.copy(search = "step")))
        assertNull(index.read(search.copy(target = ref.copy(dialect = SourceDialect.JAVA))))
        assertNull(index.read(search.copy(target = ref.copy(graphFingerprint = "different"))))

        val changed = first.copy(revision = "documentation-2", next = null)
        index.put(search, changed)
        assertEquals(changed, index.read(search))
        assertNull(index.read(laterPage))
        val java = search.copy(target = ref.copy(dialect = SourceDialect.JAVA))
        index.put(java, first)
        index.invalidate(ref)
        assertNull(index.read(search))
        assertEquals(first, index.read(java))
    }

    private fun entry(id: String, title: String): DocumentationEntry =
        DocumentationEntry(id, title, null, "Pipeline authoring reference", null, emptyList())

    private fun target(): TargetRef =
        TargetRef(WorkspaceRef("workflow", root.toUri(), 1), ":art", "main", "sarga", "graph", SourceDialect.KOTLIN)
}
