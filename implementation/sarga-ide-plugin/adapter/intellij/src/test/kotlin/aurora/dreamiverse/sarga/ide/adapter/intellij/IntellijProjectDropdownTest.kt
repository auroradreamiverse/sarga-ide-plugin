package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildAction
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CapabilitySet
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.GameTarget
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.NativeBuildAction
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PublishedGameTarget
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetModel
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import com.intellij.ide.DataManager
import com.intellij.openapi.actionSystem.UiDataProvider
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.service
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.io.FileUtil
import com.intellij.ui.treeStructure.Tree
import com.intellij.util.ui.UIUtil
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.TreePath

internal class IntellijProjectDropdownTest : IntellijSdkPlatformTestCase() {
    fun testProjectDropdownChangesExactInventoryAndActionOwner() {
        val animation = snapshot("LotusRing", "band")
        val game = snapshot("Beacon Run", "beacon-game")
        val native = game.targets.single().withDesktopLaunch()
        val declared = game.copy(targets = listOf(native))
        val adapter = project.service<IntellijAdapter>()
        val inventory = IntellijInventoryTree(project)
        try {
            val picker = checkNotNull(UIUtil.findComponentOfType(inventory.component, ComboBox::class.java))
            val tree = checkNotNull(UIUtil.findComponentOfType(inventory.component, Tree::class.java))
            adapter.projectChanged(ProjectChange(animation.workspace.root, animation, false))
            adapter.projectChanged(ProjectChange(declared.workspace.root, declared, false))
            await {
                val choices = (0 until picker.itemCount).map { picker.getItemAt(it).toString() }
                choices.containsAll(listOf("LotusRing", "Beacon Run"))
            }
            picker.selectedIndex = (0 until picker.itemCount).single { picker.getItemAt(it).toString() == "LotusRing" }
            assertFalse(tree.isRootVisible)
            assertEquals("LotusRing", picker.selectedItem.toString())
            assertNotNull(find(tree, "Pipelines"))
            assertNotNull(find(tree, "Modules"))
            assertNull(find(tree, "band"))
            assertEquals(animation.workspace, selectTarget(tree, ":production")?.project?.workspace)
            assertNull(find(tree, "Game Targets"))

            picker.selectedIndex = (0 until picker.itemCount).single { picker.getItemAt(it).toString() == "Beacon Run" }
            assertNull(find(tree, "band"))
            assertNotNull(find(tree, "Game Targets"))
            assertNotNull(find(tree, "course-play"))
            assertEquals(native.ref, selectTarget(tree, "beacon-game")?.target)

            adapter.projectChanged(ProjectChange(game.workspace.root, game, false))
            await { find(tree, "Game Targets") == null }
            assertEquals("Beacon Run", picker.selectedItem.toString())
            assertNull(find(tree, "beacon-game"))
            assertEquals(game.workspace, selectTarget(tree, ":production")?.project?.workspace)
        } finally {
            adapter.projectChanged(ProjectChange(animation.workspace.root, null, false))
            adapter.projectChanged(ProjectChange(game.workspace.root, null, false))
            Disposer.dispose(inventory)
        }
    }

    private fun snapshot(
        folder: String,
        name: String,
    ): ProjectSnapshot {
        val parent = FileUtil.createTempDirectory("sarga-project-dropdown", "", false)
        Disposer.register(testRootDisposable) { FileUtil.delete(parent) }
        val uri = parent.resolve(folder).apply { check(mkdir()) }.toURI()
        val workspace = WorkspaceRef(name, uri, 1)
        val dialect = SourceDialect.KOTLIN
        val ref = TargetRef(workspace, ":production", name, "sarga-main", "$name-graph", dialect)
        val capabilities = CapabilitySet(emptySet(), emptyMap(), "installed")
        val target = TargetModel(ref, emptyList(), emptyList(), emptyList(), emptyList(), capabilities)
        return ProjectSnapshot(
            workspace,
            dialect,
            listOf(target),
            null,
            emptyList(),
            declaredModules =
                mapOf(ref.module to uri),
        )
    }

    private fun TargetModel.withDesktopLaunch(): TargetModel {
        val profile = "unreal-editor"
        val revision = "registered-desktop"
        val facts = GameTarget(":beacon-game", "client", "macos", "arm64", profile, revision)
        val launch = NativeBuildAction("unreal", "5.8.4", "client", revision, listOf(":course-play"), emptyList())
        val build =
            BuildAction(
                "beacon-package",
                "development",
                listOf("client"),
                "macos",
                "arm64",
                "desktop",
                profile,
                "beacon-inputs",
                listOf("package"),
                emptyList(),
                "beacon-plan",
                launch,
            )
        return copy(gameTarget = PublishedGameTarget("unreal", "5.8.4", facts), buildActions = listOf(build))
    }

    private fun find(
        tree: Tree,
        label: String,
    ): DefaultMutableTreeNode? =
        (tree.model.root as DefaultMutableTreeNode)
            .depthFirstEnumeration()
            .asSequence()
            .filterIsInstance<DefaultMutableTreeNode>()
            .firstOrNull { it.toString() == label }

    private fun selectTarget(
        tree: Tree,
        label: String,
    ): IntellijInventoryNode? {
        val node = checkNotNull(find(tree, label))
        val path = TreePath(node.path)
        tree.expandPath(path.parentPath)
        tree.selectionPath = path
        val manager = DataManager.getInstance()
        val context = manager.customizeDataContext(manager.getDataContext(tree), tree as UiDataProvider)
        return inventoryNodeKey.getData(context)
    }

    private fun await(condition: () -> Boolean) =
        interact {
            withTimeout(5_000) {
                while (!withContext(Dispatchers.EDT) { condition() }) delay(10)
            }
        }
}
