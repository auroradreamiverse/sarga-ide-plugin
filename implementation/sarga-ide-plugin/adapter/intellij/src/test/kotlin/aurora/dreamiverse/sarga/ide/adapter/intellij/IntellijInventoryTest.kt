package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Page
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardView
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.service
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.ui.treeStructure.Tree
import com.intellij.util.ui.UIUtil
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.TreePath

internal class IntellijInventoryTest : IntellijSdkPlatformTestCase() {
    fun testToolWindowLoadsExactArrivalStoryboardUnderItsDeclaredTarget() {
        val root = environmentPath("SARGA_GROUPED_ARRIVAL_PROJECT")
        val windows = ToolWindowManager.getInstance(project)
        val window = windows.getToolWindow("Sarga") ?: windows.registerToolWindow("Sarga") { canCloseContent = true }
        val content =
            window.contentManager.contents.firstOrNull { it.displayName == "Projects" }
                ?: run {
                    SargaToolWindow().createToolWindowContent(project, window)
                    window.contentManager.contents.single { it.displayName == "Projects" }
                }
        try {
            val tree = checkNotNull(UIUtil.findComponentOfType(content.component, Tree::class.java))
            val snapshot = interact { requests.read { it.openProject(OpenProject(root.toUri())) } }
            val target = snapshot.targets.single { it.ref.target == "boards" }.ref
            val expected =
                interact {
                    requests
                        .query<Page<StoryboardView>>(BoardList(target, null), SargaWorkflowServer::storyboards)
                        .items
                        .single { it.title == "Arrival" }
                        .board
                }
            val section = awaitNode(tree) { it.target == target && it.section == IntellijInventorySection.STORYBOARDS }
            val owningTarget = (section.parent as DefaultMutableTreeNode).userObject as IntellijInventoryNode
            assertEquals(snapshot.workspace, owningTarget.project.workspace)
            assertEquals(snapshot.dialect, owningTarget.project.dialect)
            assertEquals(target.module, owningTarget.module)
            val sections =
                checkNotNull(section.parent as? DefaultMutableTreeNode)
                    .children()
                    .toList()
                    .map { ((it as DefaultMutableTreeNode).userObject as IntellijInventoryNode).section }
            assertEquals(IntellijInventorySection.entries.toList(), sections)
            tree.expandPath(TreePath(section.path))
            val arrived = awaitNode(tree) { it.entry?.selection == IntellijInventorySelection.Storyboard(expected) }
            val evidence = arrived.userObject as IntellijInventoryNode
            assertEquals(target, evidence.target)
            assertEquals("Arrival", evidence.entry?.title)

            project.service<IntellijAdapter>().projectChanged(ProjectChange(snapshot.workspace.root, null, false))
            interact {
                withTimeout(15_000) {
                    while (withContext(
                            Dispatchers.EDT,
                        ) { nodes(tree).any { it.project.workspace == snapshot.workspace } }
                    ) {
                        delay(25)
                    }
                }
            }
        } finally {
            window.contentManager.removeContent(content, true)
        }
    }

    private fun awaitNode(
        tree: Tree,
        match: (IntellijInventoryNode) -> Boolean,
    ): DefaultMutableTreeNode =
        interact {
            withTimeout(15_000) {
                var matching = withContext(Dispatchers.EDT) { find(tree, match) }
                while (matching == null) {
                    delay(25)
                    matching = withContext(Dispatchers.EDT) { find(tree, match) }
                }
                checkNotNull(matching)
            }
        }

    private fun find(
        tree: Tree,
        match: (IntellijInventoryNode) -> Boolean,
    ): DefaultMutableTreeNode? =
        (tree.model.root as DefaultMutableTreeNode)
            .depthFirstEnumeration()
            .toList()
            .filterIsInstance<DefaultMutableTreeNode>()
            .firstOrNull { node -> (node.userObject as? IntellijInventoryNode)?.let(match) == true }

    private fun nodes(tree: Tree): List<IntellijInventoryNode> =
        (tree.model.root as DefaultMutableTreeNode)
            .depthFirstEnumeration()
            .toList()
            .mapNotNull { (it as? DefaultMutableTreeNode)?.userObject as? IntellijInventoryNode }
}
