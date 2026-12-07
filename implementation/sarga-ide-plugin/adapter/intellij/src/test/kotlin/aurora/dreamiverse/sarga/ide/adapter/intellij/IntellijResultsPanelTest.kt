package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.treeStructure.Tree
import com.intellij.util.ui.UIUtil
import java.awt.event.MouseEvent
import java.net.URI
import javax.swing.JButton
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.TreePath

internal class IntellijResultsPanelTest : BasePlatformTestCase() {
    private val root = URI("file:///course/")
    private val target =
        TargetRef(WorkspaceRef("course", root, 6), ":art", "main", "sarga-main", "art-r6", SourceDialect.KOTLIN)

    fun testScopedEvidenceGroupsByExactStageAndKeepsDistinctReceiptsForTheSameFile() {
        val older = view("frames.json", "render-r1", "historical")
        val current = view("frames.json", "render-r2", "current")
        val model = view("Beacon.blend", "mesh-r3", "current", stage = "model")
        val rendered = render(listOf(older, model, current, older))

        assertEquals(listOf(":art · main · :beacon · model", ":art · main · :beacon · render"), children(rendered.root))
        val renderGroup = rendered.root.lastChild as DefaultMutableTreeNode
        assertEquals(listOf("historical", "current"), children(renderGroup))
        assertEquals(
            listOf(older.ref, current.ref),
            renderGroup.depthFirstEnumeration().toList().mapNotNull { node ->
                ((node as DefaultMutableTreeNode).userObject as? IntellijResultRow)?.artefact?.ref
            },
        )
    }

    fun testOnlyLeafSelectionEnablesActionsAndAllActionsKeepTheExactReceipt() {
        val original = view("frames.json", "render-r1", "historical")
        val current = view("frames.json", "render-r2", "current")
        val rendered = render(listOf(original, current))
        val group = rendered.root.firstChild as DefaultMutableTreeNode
        rendered.tree.selectionPath = TreePath(group.path)
        assertTrue(rendered.details.text.contains("Select a saved result."))
        assertTrue(rendered.buttons.none { it.isEnabled })
        assertTrue(rendered.actions.isEmpty())

        val exact = group.lastLeaf
        rendered.tree.selectionPath = TreePath(exact.path)
        assertTrue(rendered.details.text.contains("render-r2"))
        assertFalse(rendered.details.text.contains("render-r1"))
        assertFalse(rendered.details.isEditable)
        for (command in IntellijResultCommand.entries) rendered.button(command.label).doClick(0)
        assertEquals(IntellijResultCommand.entries.map { it to current.ref }, rendered.actions)
    }

    fun testDoubleClickOpensOnlyTheSelectedLeaf() {
        val original = view("frames.json", "render-r1", "historical")
        val current = view("frames.json", "render-r2", "current")
        val rendered = render(listOf(original, current))
        val group = rendered.root.firstChild as DefaultMutableTreeNode
        val later = TreePath(group.lastLeaf.path)
        rendered.tree.scrollPathToVisible(later)
        rendered.tree.setSize(900, 420)
        rendered.tree.selectionPath = later
        click(rendered, TreePath(group.firstLeaf.path), 2)
        click(rendered, later, 1)
        assertTrue(rendered.actions.isEmpty())
        click(rendered, later, 2)
        assertEquals(listOf(IntellijResultCommand.OPEN to current.ref), rendered.actions)
    }

    fun testLogsRemainAvailableForAnEmptyRunEvenWithoutAnyReceiptSelection() {
        var logOpens = 0
        val empty =
            render(
                emptyList(),
                listOf("Run · course-9 · editor", "Sarga reported no retained receipts."),
            ) { logOpens++ }

        assertEquals(0, empty.root.childCount)
        assertTrue(empty.details.text.contains("Sarga reported no retained receipts."))
        assertFalse(empty.details.text.contains("Select a saved result."))
        assertFalse(empty.details.isEditable)
        val logs = empty.button("View Run Logs")
        assertTrue(logs.isEnabled)
        assertTrue(empty.buttons.filter { it !== logs }.none { it.isEnabled })
        logs.doClick(0)
        assertEquals(1, logOpens)
        assertTrue(empty.actions.isEmpty())
    }

    fun testAnUnreportedProducerAndUnretainedIdentityStayVisibleWithoutInventedMetadata() {
        val input = view("unused.blend", "draft", "current")
        val raw =
            input.copy(
                ref =
                    input.ref.copy(
                        uri = URI("urn:sarga:staged:draft"),
                        target = null,
                        producer = null,
                        receiptId = null,
                    ),
                metadata = emptyMap(),
            )
        val rendered = render(listOf(raw))
        assertEquals(listOf("Producer unreported"), children(rendered.root))
        val producer = rendered.root.firstChild as DefaultMutableTreeNode
        assertEquals(listOf("Availability unreported"), children(producer))
        assertEquals("sarga.artifact.uri · digest-draft", producer.firstLeaf.toString())
        rendered.button("Open Result").doClick(0)
        assertEquals(listOf(IntellijResultCommand.OPEN to raw.ref), rendered.actions)
    }

    private fun click(
        view: Results,
        path: TreePath,
        count: Int,
    ) {
        val bounds = checkNotNull(view.tree.getPathBounds(path))
        val event =
            MouseEvent(
                view.tree,
                MouseEvent.MOUSE_CLICKED,
                1L,
                0,
                bounds.x + 1,
                bounds.y + 1,
                count,
                false,
                MouseEvent.BUTTON1,
            )
        // Keep the existing selection, as when a double click arrives after a selection update.
        view.tree.mouseListeners.forEach { it.mouseClicked(event) }
    }

    private fun render(
        receipts: List<ArtefactView>,
        notes: List<String> = emptyList(),
        openLogs: (() -> Unit)? = null,
    ): Results {
        val actions = mutableListOf<Pair<IntellijResultCommand, ArtefactRef>>()
        val panel = IntellijResultsPanel(receipts, notes, openLogs) { command, row -> actions.add(command to row.ref) }
        val tree = checkNotNull(UIUtil.findComponentOfType(panel, Tree::class.java))
        val details = checkNotNull(UIUtil.findComponentOfType(panel, JBTextArea::class.java))
        return Results(tree, details, UIUtil.findComponentsOfType(panel, JButton::class.java).toList(), actions)
    }

    private fun children(root: DefaultMutableTreeNode): List<String> = root.children().toList().map(Any::toString)

    private fun view(
        name: String,
        receipt: String,
        availability: String,
        stage: String = "render",
    ): ArtefactView =
        ArtefactView(
            ArtefactRef(
                root.resolve("build/$name"),
                "sarga.artifact.uri",
                "digest-$receipt",
                target,
                "Beacon",
                null,
                receiptId = receipt,
            ),
            mapOf("pipelineRef" to ":beacon", "stageId" to stage, "availability" to availability),
            emptyList(),
            emptyList(),
            null,
            false,
            emptyList(),
        )

    private data class Results(
        val tree: Tree,
        val details: JBTextArea,
        val buttons: List<JButton>,
        val actions: List<Pair<IntellijResultCommand, ArtefactRef>>,
    ) {
        val root get() = tree.model.root as DefaultMutableTreeNode

        fun button(label: String) = buttons.single { it.text == label }
    }
}
