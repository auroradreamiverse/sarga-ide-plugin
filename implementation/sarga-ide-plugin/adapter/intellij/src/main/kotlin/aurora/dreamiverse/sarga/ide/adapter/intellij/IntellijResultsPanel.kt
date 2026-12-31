package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactView
import com.intellij.ui.JBSplitter
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.treeStructure.Tree
import java.awt.BorderLayout
import java.awt.FlowLayout
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.JButton
import javax.swing.JPanel
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.DefaultTreeModel
import javax.swing.tree.TreePath
import javax.swing.tree.TreeSelectionModel

internal enum class IntellijResultCommand(
    val label: String,
) {
    OPEN("Open Result"),
    ACTIONS("Result Actions…"),
    COMPARE("Compare…"),
}

/** Shows provider-reported groups and preserves the exact receipt on each native tree row. */
internal class IntellijResultsPanel(
    receipts: List<ArtefactView>,
    private val notes: List<String>,
    openLogs: (() -> Unit)? = null,
    private val showMenu: ((Tree, MouseEvent, ArtefactView) -> Unit)? = null,
    private val action: (IntellijResultCommand, ArtefactView) -> Unit,
) : JPanel(BorderLayout()) {
    private val root = DefaultMutableTreeNode("Results")
    private val tree =
        Tree(root).apply {
            isRootVisible = false
            selectionModel.selectionMode = TreeSelectionModel.SINGLE_TREE_SELECTION
            accessibleContext.accessibleName = "Saved Sarga results"
        }
    private val detail =
        JBTextArea().apply {
            isEditable = false
            accessibleContext.accessibleName = "Sarga result evidence"
        }
    private val buttons =
        IntellijResultCommand.entries.associateWith { command ->
            JButton(command.label).apply {
                addActionListener { selected()?.let { action(command, it) } }
            }
        }

    init {
        for ((group, rows) in receipts.distinctBy(ArtefactView::ref).groupBy(::resultGroup).toSortedMap()) {
            val producer = DefaultMutableTreeNode(group)
            for ((status, matches) in rows.groupBy { it.metadata["availability"] ?: "Availability unreported" }) {
                val state = DefaultMutableTreeNode(status)
                for (receipt in matches) state.add(DefaultMutableTreeNode(IntellijResultRow(receipt)))
                producer.add(state)
            }
            root.add(producer)
        }
        (tree.model as DefaultTreeModel).reload()
        tree.addTreeSelectionListener { updateSelection() }
        tree.addMouseListener(
            object : MouseAdapter() {
                override fun mousePressed(event: MouseEvent) = popup(event)

                override fun mouseReleased(event: MouseEvent) = popup(event)

                private fun popup(event: MouseEvent) {
                    if (!event.isPopupTrigger) return
                    val path = tree.getPathForLocation(event.x, event.y) ?: return
                    tree.selectionPath = path
                    selected()?.takeIf(ArtefactView::isAvailable)?.let { showMenu?.invoke(tree, event, it) }
                }

                override fun mouseClicked(event: MouseEvent) {
                    if (event.clickCount == 2 && tree.getPathForLocation(event.x, event.y) == tree.selectionPath) {
                        selected()?.takeIf(ArtefactView::isAvailable)?.let { action(IntellijResultCommand.OPEN, it) }
                    }
                }
            },
        )
        val split =
            JBSplitter(false, 0.44f).apply {
                firstComponent = JBScrollPane(tree)
                secondComponent = JBScrollPane(detail)
            }
        val controls =
            JPanel(FlowLayout(FlowLayout.LEADING)).apply {
                buttons.values.forEach(::add)
                if (openLogs != null) add(JButton("View Run Logs").apply { addActionListener { openLogs() } })
            }
        add(split, BorderLayout.CENTER)
        add(controls, BorderLayout.SOUTH)
        if (root.childCount > 0) {
            val first = (root.firstChild as DefaultMutableTreeNode).firstLeaf
            tree.selectionPath = TreePath(first.path)
            tree.scrollPathToVisible(tree.selectionPath)
        }
        updateSelection()
    }

    private fun selected(): ArtefactView? =
        ((tree.lastSelectedPathComponent as? DefaultMutableTreeNode)?.userObject as? IntellijResultRow)?.artefact

    private fun updateSelection() {
        val current = selected()
        val text = current?.let(IntellijEvidenceViews::describeReceipt)
        detail.text =
            (
                notes +
                    listOfNotNull(
                        text ?: "Select a saved result.".takeIf { root.childCount > 0 },
                    )
            ).joinToString("\n\n")
        detail.caretPosition = 0
        buttons.values.forEach { it.isEnabled = current?.isAvailable() == true }
    }

    private fun resultGroup(view: ArtefactView): String =
        listOfNotNull(
            view.ref.target?.let { "${it.module} · ${it.target}" },
            view.metadata["pipelineRef"] ?: view.metadata["producerId"] ?: view.ref.producer,
            view.metadata["stageId"] ?: view.ref.buildEvidence?.stageId,
        ).distinct().joinToString(" · ").ifBlank { "Producer unreported" }
}

internal data class IntellijResultRow(
    val artefact: ArtefactView,
) {
    override fun toString(): String =
        listOfNotNull(
            artefact.ref.uri.path
                ?.trimEnd('/')
                ?.substringAfterLast('/')
                ?.takeIf(String::isNotBlank) ?: artefact.ref.format,
            artefact.metadata["workflowOutputId"],
            artefact.metadata["producedOrReused"],
            artefact.ref.receiptId ?: artefact.ref.identity,
        ).joinToString(" · ")
}
