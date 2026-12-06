package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import com.intellij.ui.JBSplitter
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.treeStructure.Tree
import java.awt.BorderLayout
import java.awt.FlowLayout
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.ImageIcon
import javax.swing.JButton
import javax.swing.JPanel
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.TreePath
import javax.swing.tree.TreeSelectionModel

/** Keeps the native selection attached to the exact board, group, shot or linked media. */
internal class IntellijStoryboardPanel(
    outline: IntellijStoryboardItem,
    initial: IntellijStoryboardItem?,
    private val open: (suspend () -> Unit) -> Unit,
    private val thumbnail: (ArtefactRef, (ImageIcon?) -> Unit) -> Unit,
) : JPanel(BorderLayout()) {
    private val root = treeNode(outline)
    private val tree =
        Tree(root).apply {
            selectionModel.selectionMode = TreeSelectionModel.SINGLE_TREE_SELECTION
            accessibleContext.accessibleName = "Storyboard outline"
        }
    private val image = JBLabel().apply { accessibleContext.accessibleName = "Storyboard thumbnail" }
    private val details =
        JBTextArea().apply {
            isEditable = false
            lineWrap = true
            wrapStyleWord = true
            accessibleContext.accessibleName = "Storyboard details"
        }
    private val controls = JPanel(FlowLayout(FlowLayout.LEADING))

    init {
        val detail =
            JPanel(BorderLayout()).apply {
                add(image, BorderLayout.NORTH)
                add(JBScrollPane(details), BorderLayout.CENTER)
                add(controls, BorderLayout.SOUTH)
            }
        val outlinePanel =
            JPanel(BorderLayout()).apply {
                add(JBScrollPane(tree), BorderLayout.CENTER)
                if (root.childCount > 0) {
                    val navigation = JPanel(FlowLayout(FlowLayout.LEADING))
                    navigation.add(JButton("Previous").apply { addActionListener { navigate(-1) } })
                    navigation.add(JButton("Next").apply { addActionListener { navigate(1) } })
                    add(navigation, BorderLayout.SOUTH)
                }
            }
        val split =
            JBSplitter(false, 0.35f).apply {
                firstComponent = outlinePanel
                secondComponent = detail
            }
        add(split, BorderLayout.CENTER)
        tree.addTreeSelectionListener { updateSelection() }
        tree.addMouseListener(
            object : MouseAdapter() {
                override fun mouseClicked(event: MouseEvent) {
                    if (event.clickCount == 2 && tree.getPathForLocation(event.x, event.y) == tree.selectionPath) {
                        selected()
                            ?.actions
                            ?.values
                            ?.firstOrNull()
                            ?.let(open)
                    }
                }
            },
        )
        val selected =
            root
                .depthFirstEnumeration()
                .asSequence()
                .filterIsInstance<DefaultMutableTreeNode>()
                .firstOrNull { it.userObject === initial } ?: root
        val path = TreePath(selected.path)
        tree.selectionPath = path
        tree.scrollPathToVisible(path)
    }

    private fun selected(): IntellijStoryboardItem? =
        (tree.lastSelectedPathComponent as? DefaultMutableTreeNode)?.userObject as? IntellijStoryboardItem

    private fun navigate(step: Int) {
        val row = (tree.leadSelectionRow + step).coerceIn(0, tree.rowCount - 1)
        tree.setSelectionRow(row)
        tree.scrollRowToVisible(row)
    }

    private fun updateSelection() {
        val current = selected()
        details.text = current?.details.orEmpty()
        details.caretPosition = 0
        image.icon = null
        image.text = ""
        current?.cover?.let { ref ->
            thumbnail(ref) { icon ->
                if (selected() === current) {
                    image.icon = icon
                    image.text = if (icon == null) "Thumbnail unavailable for this revision." else ""
                }
            }
        }
        controls.removeAll()
        for ((label, perform) in current?.actions.orEmpty()) {
            controls.add(JButton(label).apply { addActionListener { open(perform) } })
        }
        controls.revalidate()
        controls.repaint()
    }

    private fun treeNode(item: IntellijStoryboardItem): DefaultMutableTreeNode =
        DefaultMutableTreeNode(item).apply { item.children.forEach { add(treeNode(it)) } }
}

internal class IntellijStoryboardItem(
    val label: String,
    val details: String,
    val cover: ArtefactRef? = null,
    val children: List<IntellijStoryboardItem> = emptyList(),
    val actions: Map<String, suspend () -> Unit> = emptyMap(),
) {
    override fun toString(): String = label
}
