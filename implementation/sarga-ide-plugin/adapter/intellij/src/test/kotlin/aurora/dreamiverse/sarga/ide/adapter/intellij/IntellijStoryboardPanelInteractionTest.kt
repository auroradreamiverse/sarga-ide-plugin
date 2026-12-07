package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.treeStructure.Tree
import com.intellij.util.ui.UIUtil
import kotlinx.coroutines.runBlocking
import java.awt.event.MouseEvent
import java.awt.image.BufferedImage
import java.net.URI
import javax.swing.ImageIcon
import javax.swing.JButton
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.TreePath

internal class IntellijStoryboardPanelInteractionTest : BasePlatformTestCase() {
    fun testSelectedRowDoubleClickDispatchesTheFirstExactAction() {
        val actions = mutableListOf<String>()
        val first = shot("entrance", actions)
        val second = shot("courtyard", actions)
        val opening = shot("opening", actions)
        val panel = panel(opening, listOf(first, second))
        val tree = tree(panel)
        val root = tree.model.root as DefaultMutableTreeNode
        val entrance = TreePath((root.getChildAt(0) as DefaultMutableTreeNode).path)
        val courtyard = TreePath((root.getChildAt(1) as DefaultMutableTreeNode).path)
        tree.setSize(700, 500)
        tree.expandPath(TreePath(root.path))
        tree.selectionPath = courtyard
        click(tree, entrance, 2)
        click(tree, courtyard, 1)
        click(tree, courtyard, 3)
        assertEmpty(actions)
        click(tree, courtyard, 2)
        assertEquals(listOf("open-courtyard"), actions)
        tree.selectionPath = entrance
        click(tree, entrance, 2)
        assertEquals(listOf("open-courtyard", "open-entrance"), actions)
        val results = UIUtil.findComponentsOfType(panel, JButton::class.java).single { it.text == "View Results" }
        results.doClick(0)
        assertEquals(listOf("open-courtyard", "open-entrance", "results-entrance"), actions)
    }

    fun testOverviewAndUnselectedRowsCannotDispatchAFormerShotAction() {
        val actions = mutableListOf<String>()
        val entry = shot("entrance", actions)
        val quiet = IntellijStoryboardItem("quiet", "No approved links for quiet")
        val pane = panel(quiet, listOf(entry, quiet))
        val tree = tree(pane)
        val root = tree.model.root as DefaultMutableTreeNode
        val row = TreePath((root.lastChild as DefaultMutableTreeNode).path)
        tree.setSize(700, 500)
        tree.expandPath(TreePath(root.path))
        tree.selectionPath = row
        click(tree, row, 2)
        assertEmpty(actions)
        assertEquals(quiet.details, detail(pane))
        tree.clearSelection()
        click(tree, row, 2)
        assertEmpty(actions)
        assertEquals("", detail(pane))
        assertTrue(UIUtil.findComponentsOfType(pane, JButton::class.java).none { it.text == "View Results" })
    }

    fun testLateThumbnailCannotApplyToTheNextSelectedShot() {
        val requests = linkedMapOf<ArtefactRef, (ImageIcon?) -> Unit>()
        val refs =
            listOf("entry", "exit").map { id ->
                ArtefactRef(URI("file:///course/$id.png"), "png", "digest-$id", null, null, null, id)
            }
        val entrance = IntellijStoryboardItem("Entrance", "Entry evidence", refs.first())
        val exit = IntellijStoryboardItem("Exit", "Exit evidence", refs.last())
        val outline = IntellijStoryboardItem("Arrival", "Review", children = listOf(entrance, exit))
        val panel = IntellijStoryboardPanel(outline, entrance, {}) { ref, accept -> requests[ref] = accept }
        val tree = tree(panel)
        val root = tree.model.root as DefaultMutableTreeNode
        tree.selectionPath = TreePath((root.lastChild as DefaultMutableTreeNode).path)
        val label = checkNotNull(UIUtil.findComponentOfType(panel, JBLabel::class.java))
        val image = ImageIcon(BufferedImage(3, 5, BufferedImage.TYPE_INT_ARGB), "verified-thumbnail")
        requests.getValue(refs.first())(image)
        assertNull(label.icon)
        requests.getValue(refs.last())(null)
        assertEquals("Thumbnail unavailable for this revision.", label.text)
        requests.getValue(refs.last())(image)
        assertSame(image, label.icon)
        assertEquals("", label.text)
        assertEquals("Exit evidence", detail(panel))
    }

    fun testNavigationWalksVisibleRowsAndStopsAtBothEndsWithoutInvokingActions() {
        val actions = mutableListOf<String>()
        val first = shot("entrance", actions)
        val second = shot("courtyard", actions)
        val pane = panel(first, listOf(first, second))
        val next = UIUtil.findComponentsOfType(pane, JButton::class.java).single { it.text == "Next" }
        val previous = UIUtil.findComponentsOfType(pane, JButton::class.java).single { it.text == "Previous" }
        assertEquals(first.details, detail(pane))
        next.doClick(0)
        assertEquals(second.details, detail(pane))
        next.doClick(0)
        assertEquals(second.details, detail(pane))
        previous.doClick(0)
        assertEquals(first.details, detail(pane))
        previous.doClick(0)
        assertEquals("Published board", detail(pane))
        previous.doClick(0)
        assertEquals("Published board", detail(pane))
        assertEmpty(actions)
    }

    fun testNavigationDoesNotSelectAHiddenShotWhenItsGroupIsCollapsed() {
        val actions = mutableListOf<String>()
        val first = shot("entrance", actions)
        val second = shot("courtyard", actions)
        val act = IntellijStoryboardItem("Act one", "Group evidence", children = listOf(first))
        val pane = panel(act, listOf(act, second))
        val tree = tree(pane)
        val group = checkNotNull(tree.selectionPath)
        tree.collapsePath(group)
        val next = UIUtil.findComponentsOfType(pane, JButton::class.java).single { it.text == "Next" }
        next.doClick(0)
        assertEquals(second.details, detail(pane))
        assertFalse(tree.isExpanded(group))
        assertEmpty(actions)
    }

    private fun shot(
        id: String,
        actions: MutableList<String>,
    ): IntellijStoryboardItem =
        IntellijStoryboardItem(
            id,
            "Evidence for $id",
            actions =
                linkedMapOf(
                    "Open Shot" to {
                        actions.add("open-$id")
                        Unit
                    },
                    "View Results" to {
                        actions.add("results-$id")
                        Unit
                    },
                ),
        )

    private fun panel(
        initial: IntellijStoryboardItem,
        children: List<IntellijStoryboardItem>,
    ): IntellijStoryboardPanel =
        IntellijStoryboardPanel(
            IntellijStoryboardItem("Arrival", "Published board", children = children),
            initial,
            { perform -> runBlocking { perform() } },
        ) { _, accept -> accept(null) }

    private fun tree(panel: IntellijStoryboardPanel): Tree =
        checkNotNull(UIUtil.findComponentOfType(panel, Tree::class.java))

    private fun detail(panel: IntellijStoryboardPanel): String =
        checkNotNull(UIUtil.findComponentOfType(panel, JBTextArea::class.java)).text

    private fun click(
        tree: Tree,
        row: TreePath,
        count: Int,
    ) {
        val bounds = checkNotNull(tree.getPathBounds(row))
        val event =
            MouseEvent(
                tree,
                MouseEvent.MOUSE_CLICKED,
                1L,
                0,
                bounds.x + 1,
                bounds.y + 1,
                count,
                false,
                MouseEvent.BUTTON1,
            )
        tree.mouseListeners.forEach { it.mouseClicked(event) }
    }
}
