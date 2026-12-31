package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CapabilitySet
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.LaunchPlan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.LaunchRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Page
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationWorkspaceSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectSetting
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectSettings
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectSettingsPage
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectSettingsRecord
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunDestination
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunSession
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetModel
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceInventoryChange
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceInventorySection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import com.intellij.execution.filters.TextConsoleBuilderFactory
import com.intellij.ide.DataManager
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.UiDataProvider
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.testFramework.replaceService
import com.intellij.ui.components.JBLabel
import com.intellij.ui.treeStructure.Tree
import com.intellij.util.ui.UIUtil
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.awt.KeyboardFocusManager
import java.awt.event.KeyEvent
import java.awt.event.MouseEvent
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import javax.swing.JButton
import javax.swing.JToggleButton
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.TreePath

internal class IntellijInventoryLifecycleReplyTest : IntellijNativeReplyTestCase() {
    private val controls get() = project.service<IntellijAdapter>()

    fun testSettingsGearFollowsTheSelectedProjectAndKeepsOneEditor() =
        withInventory { fixture ->
            fixture.awaitProject()
            val workspace = fixture.target.workspace
            val root = workspace.root.resolve("beacon/")
            val beacon =
                fixture.snapshot.copy(
                    workspace = workspace.copy(id = "beacon", root = root),
                    dialect = SourceDialect.JAVA,
                    targets = emptyList(),
                    active = null,
                )
            controls.projectChanged(ProjectChange(root, beacon, false))
            val view = fixture.contents.component
            val picker = checkNotNull(UIUtil.findComponentOfType(view, ComboBox::class.java))
            await { picker.itemCount == 2 }
            val gear =
                UIUtil
                    .findComponentsOfType(view, JButton::class.java)
                    .single { it.toolTipText == "Settings" }
            settingsInventory(workspace, "Kotlin")
            gear.doClick()
            val editors = FileEditorManager.getInstance(project)
            val file = editors.selectedFiles.single { it.name == "Sarga Settings" }
            val content = (file as SargaEditorFile).view

            fun labels() = UIUtil.findComponentsOfType(content, JBLabel::class.java).map(JBLabel::getText)

            await { "Kotlin" in labels() && "Targets" in settingsButtons(content) }
            settingsInventory(beacon.workspace, "Java")
            picker.selectedIndex = (0 until picker.itemCount).single { picker.getItemAt(it).toString() == "beacon" }
            await { "Java" in labels() && "Targets" in settingsButtons(content) }
            val targets = UIUtil.findComponentsOfType(content, JButton::class.java).single { it.text == "Targets" }
            targets.doClick()
            assertContainsElements(labels(), "macOS", "Sarga game target")
            val global =
                UIUtil
                    .findComponentsOfType(content, JToggleButton::class.java)
                    .single { it.text == "Global Defaults" }
            global.doClick()
            gear.doClick()
            assertContainsElements(labels(), "Global Defaults")
            val tabs = editors.openFiles.filter { it.name == "Sarga Settings" }
            assertEquals(listOf(file), tabs)
            editors.closeFile(file)
        }

    private fun settingsInventory(
        workspace: WorkspaceRef,
        syntax: String,
    ) {
        val dialect = ProjectSetting("Source syntax", listOf(syntax), "Project declaration")
        val platform = ProjectSetting("Platform", listOf("macOS"), "Sarga game target")
        val overview =
            ProjectSettingsPage("Project", listOf(ProjectSettingsRecord("project", "Project", listOf(dialect))))
        val targets =
            ProjectSettingsPage("Targets", listOf(ProjectSettingsRecord("editor", "Editor", listOf(platform))))
        nativeRead("projectSettings", ProjectSettings(workspace, listOf(overview, targets))) {
            assertEquals(workspace, decode<WorkspaceRef>(it))
        }
    }

    private fun settingsButtons(content: javax.swing.JComponent): List<String> =
        UIUtil.findComponentsOfType(content, JButton::class.java).map(JButton::getText)

    fun testSelectedProjectHasOneStoryboardSectionAcrossAStandaloneTransition() =
        withInventory { fixture ->
            val empty =
                fixture
                    .awaitProject()
                    .children()
                    .toList()
                    .filterIsInstance<DefaultMutableTreeNode>()
                    .single { it.toString() == "Storyboards" }
            fixture.tree.expandPath(TreePath(empty.path))
            await { empty.firstChild.toString() == "No storyboards in this project." }
            val workspace = fixture.target.workspace
            val presentation = PresentationWorkspaceSnapshot(workspace, null, null, null, emptyList())
            val hybrid = fixture.snapshot.copy(presentation = presentation)
            controls.projectChanged(ProjectChange(workspace.root, hybrid, false, presentation))
            await { fixture.branch()?.selection()?.project == hybrid }
            val branch = fixture.awaitProject()
            assertEquals(listOf("Pipelines", "Storyboards", "Modules"), branch.children().toList().map(Any::toString))
            assertNull(ActionManager.getInstance().getAction("Sarga.ProjectActions"))
            assertNull(ActionManager.getInstance().getAction("Sarga.Workflows"))

            controls.projectChanged(ProjectChange(workspace.root, null, false, presentation))
            await {
                fixture.tree.model.root
                    .toString()
                    .endsWith(" · Presentation")
            }
            val standalone = fixture.tree.model.root as DefaultMutableTreeNode
            assertEquals(listOf("Storyboards"), standalone.children().toList().map(Any::toString))
            assertNull(branch.parent)
            controls.projectChanged(ProjectChange(workspace.root, null, false))
            await { fixture.tree.model.root !== standalone }
        }

    fun testFirstDiscoveredProjectIsVisibleInTheInitiallyEmptyProjectsTree() =
        withInventory { fixture ->
            val owner = fixture.awaitProject()
            val module = fixture.modules(owner)
            assertTrue(fixture.tree.getRowForPath(TreePath(module.path)) >= 0)
            assertFalse(fixture.tree.isRootVisible)
        }

    fun testToolWindowRegistersASingleNewProjectTreeWithItsNormalDisposalAndNativeContext() =
        withEvidenceWindow { window ->
            val previous = window.contentManager.contents.toList()
            SargaToolWindow().createToolWindowContent(project, window)
            val added = window.contentManager.contents.single { it !in previous }
            try {
                assertEquals("Projects", added.displayName)
                assertFalse(added.isCloseable)
                val tree =
                    com.intellij.util.ui.UIUtil
                        .findComponentOfType(added.component, Tree::class.java)
                assertNotNull(tree)
                assertEquals("Sarga projects", tree?.accessibleContext?.accessibleName)
                assertNull(tree?.let(::selection))
                assertSame(window, ToolWindowManager.getInstance(project).getToolWindow("Sarga"))
            } finally {
                window.contentManager.removeContent(added, true)
            }
        }

    fun testEmptyDeclaredModuleRemainsVisibleWithoutAnInventedTargetOrWorkflow() =
        withInventory { fixture ->
            val root = fixture.target.workspace.root
            val snapshot =
                fixture.snapshot.copy(
                    targets = emptyList(),
                    active = null,
                    declaredModules = mapOf(":art" to root.resolve("art/"), ":sequences" to root.resolve("sequences/")),
                )
            controls.projectChanged(ProjectChange(root, snapshot, false))
            await { fixture.branch()?.selection()?.project == snapshot }
            val branch = checkNotNull(fixture.branch())
            val group = fixture.modules(branch)
            fixture.tree.expandPath(TreePath(group.path))
            val children =
                group
                    .children()
                    .toList()
                    .filterIsInstance<DefaultMutableTreeNode>()
                    .filter { it.userObject is IntellijInventoryNode }
            assertEquals(listOf(":art", ":sequences"), children.map { it.selection().module })
            for (child in children) {
                fixture.tree.selectionPath = TreePath(child.path)
                assertEquals(child.selection(), selection(fixture.tree))
                assertNull(child.selection().target)
                assertEquals(0, child.childCount)
            }
        }

    fun testDuplicateProjectNotificationPreservesTheCurrentModuleSelection() =
        withInventory { fixture ->
            val root = fixture.awaitProject()
            val module =
                root.depthFirstEnumeration().toList().filterIsInstance<DefaultMutableTreeNode>().single {
                    (it.userObject as? IntellijInventoryNode)?.module == fixture.target.module
                }
            val publisher = project.messageBus.syncPublisher(IntellijInventoryListener.TOPIC)
            val path = TreePath(module.path)
            fixture.tree.expandPath(path.parentPath)
            fixture.tree.selectionPath = path
            repeat(2) { publisher.projectChanged(fixture.target.workspace.root) }
            UIUtil.dispatchAllInvocationEvents()
            assertSame(module, fixture.tree.lastSelectedPathComponent)
            assertEquals(fixture.target.module, selection(fixture.tree)?.module)
        }

    fun testInventoryBuildsProjectOrderIndependentlyOfDiscoveryOrder() =
        withInventory { fixture ->
            val workspace = fixture.target.workspace
            val incoming =
                listOf("zulu", "alpha").map { id ->
                    val installed = workspace.copy(id = id, root = workspace.root.resolve("$id/"))
                    fixture.snapshot.copy(workspace = installed, targets = emptyList(), active = null)
                }
            try {
                for (other in incoming) controls.projectChanged(ProjectChange(other.workspace.root, other, false))
                val picker = checkNotNull(UIUtil.findComponentOfType(fixture.contents.component, ComboBox::class.java))
                val labels = listOf("alpha", Path.of(workspace.root).fileName.toString(), "zulu").sorted()
                await { picker.itemCount == labels.size }
                assertEquals(labels, (0 until picker.itemCount).map { picker.getItemAt(it).toString() })
                assertEquals(
                    workspace,
                    fixture
                        .awaitProject()
                        .selection()
                        .project.workspace,
                )
            } finally {
                for (other in incoming) controls.projectChanged(ProjectChange(other.workspace.root, null, false))
            }
        }

    private fun withInventory(check: (InventoryFixture) -> Unit) {
        val root = Files.createTempDirectory("sarga-inventory-").toRealPath()
        val fixture = InventoryFixture(root)
        controls.projectChanged(ProjectChange(fixture.target.workspace.root, fixture.snapshot, false))
        try {
            check(fixture)
        } finally {
            Disposer.dispose(fixture.contents)
            controls.projectChanged(ProjectChange(fixture.target.workspace.root, null, false))
            Files.delete(root)
        }
    }

    private fun await(complete: () -> Boolean) {
        interact(10_000) {
            withTimeout(8_000) {
                while (!withContext(Dispatchers.EDT) { complete() }) delay(20)
            }
        }
    }

    private inner class InventoryFixture(
        root: Path,
    ) {
        val target =
            TargetRef(
                WorkspaceRef("course", root.toUri(), 9),
                ":game",
                "course",
                "sdk",
                "graph-r9",
                SourceDialect.KOTLIN,
            )
        private val model =
            TargetModel(
                target,
                listOf(root.toUri()),
                emptyList(),
                emptyList(),
                emptyList(),
                CapabilitySet(emptySet(), emptyMap(), "registered"),
            )
        val snapshot =
            ProjectSnapshot(
                target.workspace,
                target.dialect,
                listOf(model),
                target,
                emptyList(),
                declaredModules =
                    mapOf(target.module to root.toUri()),
            )
        val contents = IntellijInventoryTree(project)
        val tree =
            checkNotNull(
                com.intellij.util.ui.UIUtil
                    .findComponentOfType(contents.component, Tree::class.java),
            )

        fun branch(): DefaultMutableTreeNode? {
            val root = tree.model.root as DefaultMutableTreeNode
            return root.takeIf {
                (it.userObject as? IntellijInventoryNode)?.project?.workspace?.root ==
                    target.workspace.root
            }
        }

        fun awaitProject(): DefaultMutableTreeNode {
            await { branch() != null }
            return checkNotNull(branch())
        }

        fun modules(root: DefaultMutableTreeNode): DefaultMutableTreeNode =
            root
                .children()
                .toList()
                .filterIsInstance<DefaultMutableTreeNode>()
                .single { it.toString() == "Modules" }
    }

    private fun selection(tree: Tree): IntellijInventoryNode? =
        DataManager.getInstance().let { manager ->
            inventoryNodeKey.getData(manager.customizeDataContext(manager.getDataContext(tree), tree as UiDataProvider))
        }

    private fun DefaultMutableTreeNode.selection() = userObject as IntellijInventoryNode
}
