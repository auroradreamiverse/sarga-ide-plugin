package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CapabilitySet
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.LaunchPlan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.LaunchRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Page
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationWorkspaceSnapshot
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
import com.intellij.openapi.actionSystem.UiDataProvider
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.testFramework.replaceService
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
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.TreePath

internal class IntellijInventoryLifecycleReplyTest : IntellijNativeReplyTestCase() {
    private val controls get() = project.service<IntellijAdapter>()

    fun testPresentationGalleryReplacesTargetBoardsAndSurvivesAStandaloneTransition() =
        withInventory { fixture ->
            val workspace = fixture.target.workspace
            val presentation = PresentationWorkspaceSnapshot(workspace, null, null, null, emptyList())
            val hybrid = fixture.snapshot.copy(presentation = presentation)
            controls.projectChanged(ProjectChange(workspace.root, hybrid, false, presentation))
            await { fixture.branch()?.selection()?.project == hybrid }
            val branch = fixture.awaitProject()
            assertEquals(1, branch.children().toList().count { it.toString() == "Storyboards" })
            assertFalse(
                fixture.targetNode(branch).children().toList().any {
                    it.toString() ==
                        IntellijInventorySection.STORYBOARDS.title
                },
            )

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

    fun testStandaloneGalleryOpensFromTheSelectedProject() =
        withInventory { fixture ->
            val workspace = fixture.target.workspace
            val standalone = PresentationWorkspaceSnapshot(workspace, null, null, null, emptyList())
            controls.projectChanged(ProjectChange(workspace.root, null, false, standalone))
            await {
                fixture.tree.model.root
                    .toString()
                    .endsWith(" · Presentation")
            }
            val button =
                UIUtil
                    .findComponentsOfType(fixture.contents.component, JButton::class.java)
                    .single { it.text == "View Storyboards" }
            val standaloneRoot = fixture.tree.model.root as DefaultMutableTreeNode
            val boards = standaloneRoot.getChildAt(0) as DefaultMutableTreeNode
            val empty = IntellijProjectViewPage<StoryboardView>(emptyList(), null, "r9", emptyList())
            nativeReply("projectStoryboards", empty) {
                assertEquals(IntellijProjectViewQuery(workspace), decode<IntellijProjectViewQuery>(it))
            }
            fixture.tree.expandPath(TreePath(boards.path))
            fixture.awaitChild(boards) { it == "No items" }
            nativeReply("openPresentationProject", standalone) {
                assertEquals(OpenProject(workspace.root), decode<OpenProject>(it))
            }
            val catalogueRequested = CompletableFuture<Unit>()
            nativeReply("projectStoryboards", empty) {
                assertEquals(IntellijProjectViewQuery(workspace), decode<IntellijProjectViewQuery>(it))
                catalogueRequested.complete(Unit)
            }
            button.doClick()
            val manager = FileEditorManager.getInstance(project)
            await { catalogueRequested.isDone && manager.selectedFiles.any { it.name == "Storyboard Player" } }
        }

    fun testActivatingASdkTargetRowLeavesTheStandaloneGalleryUnopened() =
        withEvidenceWindow { window ->
            interact { project.service<IntellijEvidenceViews>().show("Retained Course Result", "Desktop package") }
            val previous = checkNotNull(window.contentManager.selectedContent)
            withInventory { fixture ->
                val target = fixture.targetNode(fixture.awaitProject())
                val path = TreePath(target.path)
                val tree = fixture.tree
                tree.setSize(500, 300)
                tree.selectionPath = path

                KeyboardFocusManager.getCurrentKeyboardFocusManager().redispatchEvent(
                    tree,
                    KeyEvent(tree, KeyEvent.KEY_PRESSED, 0, 0, KeyEvent.VK_ENTER, '\n'),
                )
                val bounds = checkNotNull(tree.getPathBounds(path))
                tree.dispatchEvent(
                    MouseEvent(
                        tree,
                        MouseEvent.MOUSE_CLICKED,
                        0,
                        0,
                        bounds.x + 3,
                        bounds.y + 3,
                        2,
                        false,
                        MouseEvent.BUTTON1,
                    ),
                )

                assertEquals(target.selection(), selection(tree))
                assertSame(previous, window.contentManager.selectedContent)
            }
        }

    fun testSelectedProjectModuleTargetAndUnloadedSectionProvideTheirActualIntelliJContext() =
        withInventory { fixture ->
            val branch = fixture.awaitProject()
            val target = fixture.targetNode(branch)
            val module = target.parent as DefaultMutableTreeNode
            val section = fixture.section(target, IntellijInventorySection.STORYBOARDS)
            assertEquals(fixture.target.workspace, branch.selection().project.workspace)
            for (node in listOf(module, target, section)) {
                fixture.tree.selectionPath = TreePath(node.path)
                assertEquals(
                    node.userObject,
                    selection(fixture.tree),
                )
            }
            fixture.tree.clearSelection()
            assertNull(selection(fixture.tree))
        }

    fun testLiveInventoryReconcilesTheExpandedSectionAndIgnoresOldSequences() =
        withInventory { fixture ->
            val owner = fixture.target.workspace
            val section = fixture.storyboards()
            val changes = setOf(WorkspaceInventorySection.STORYBOARDS.name)
            controls.inventoryChanged(WorkspaceInventoryChange(owner, changes, 1))
            UIUtil.dispatchAllInvocationEvents()
            assertEquals("Expand to load", section.firstChild.toString())

            fixture.boards(listOf(fixture.board("Arrival")))
            fixture.tree.expandPath(TreePath(section.path))
            fixture.awaitChild(section) { (it as? IntellijInventoryNode)?.entry?.title == "Arrival" }

            fixture.boards(listOf(fixture.board("New Arrival")))
            controls.inventoryChanged(WorkspaceInventoryChange(owner, changes, 2))
            fixture.awaitChild(section) { (it as? IntellijInventoryNode)?.entry?.title == "New Arrival" }
            controls.inventoryChanged(WorkspaceInventoryChange(owner, changes, 1))
            controls.inventoryChanged(WorkspaceInventoryChange(owner.copy(revision = owner.revision - 1), changes, 3))
            UIUtil.dispatchAllInvocationEvents()
            val selected = (section.firstChild as DefaultMutableTreeNode).selection()
            assertEquals("New Arrival", selected.entry?.title)
            assertEquals(owner, selected.project.workspace)
        }

    fun testExpandingAnEmptySectionShowsItsActualEmptyStateAndReopeningReloadsIt() =
        withInventory { fixture ->
            val section = fixture.storyboards()
            fixture.boards(emptyList())
            fixture.tree.expandPath(TreePath(section.path))
            assertEquals(
                "No storyboards available",
                fixture.awaitChild(section) { it.toString().startsWith("No ") }.toString(),
            )
            fixture.tree.collapsePath(TreePath(section.path))
            val current = fixture.board("Arrival")
            fixture.boards(listOf(current))
            fixture.tree.expandPath(TreePath(section.path))
            val loaded = fixture.awaitChild(section) { it is IntellijInventoryNode }
            assertEquals(
                current.board,
                (
                    (loaded.userObject as IntellijInventoryNode).entry?.selection as
                        IntellijInventorySelection.Storyboard
                ).board,
            )
            fixture.tree.selectionPath = TreePath(loaded.path)
            assertEquals(
                loaded.userObject,
                selection(fixture.tree),
            )
        }

    fun testExpandableInventoryReportsTheSdkDiagnosticAndRecoversOnReopen() =
        withInventory { fixture ->
            val section = fixture.storyboards()
            val issue = Diagnostic("CATALOGUE_STALE", "error", "Publish the revised board.", null, null, null)
            nativeReject("storyboards", issue) { assertEquals(BoardList(fixture.target, null), decode<BoardList>(it)) }
            fixture.tree.expandPath(TreePath(section.path))
            fixture.awaitChild(section) { it.toString() == issue.description() }
            fixture.tree.collapsePath(TreePath(section.path))
            val replacement = fixture.board("Departure")
            fixture.boards(listOf(replacement))
            fixture.tree.expandPath(TreePath(section.path))
            val next = fixture.awaitChild(section) { it is IntellijInventoryNode }
            assertEquals("Departure", (next.userObject as IntellijInventoryNode).entry?.title)
        }

    fun testChangingProjectsDiscardsInFlightInventoryFromThePreviousSnapshot() =
        withInventory { fixture ->
            val section = fixture.storyboards()
            val previous = fixture.awaitProject()
            val pending = CompletableFuture<Any>()
            val requested = CompletableFuture<Unit>()
            nativeExchange("storyboards") {
                assertEquals(BoardList(fixture.target, null), decode<BoardList>(it))
                requested.complete(Unit)
                pending
            }
            fixture.tree.expandPath(TreePath(section.path))
            await { requested.isDone }
            val current = fixture.target.copy(workspace = fixture.target.workspace.copy(revision = 10))
            val currentModel =
                fixture.snapshot.targets
                    .single()
                    .copy(ref = current)
            val changed =
                fixture.snapshot.copy(
                    workspace = current.workspace,
                    targets = listOf(currentModel),
                    active = current,
                )
            controls.projectChanged(ProjectChange(fixture.target.workspace.root, changed, false))
            await { fixture.branch()?.selection()?.project == changed }
            val first = fixture.board("Arrival")
            pending.complete(reply(Page(listOf(first), null, "inventory-r9")))
            assertNull(previous.parent)
            val attached = checkNotNull(fixture.branch())
            assertEquals(changed, attached.selection().project)
            assertTrue(attached.depthFirstEnumeration().toList().none { it.toString().contains("Arrival") })
        }

    fun testRunRefreshIgnoresOtherOwnersAndLeavesCollapsedSectionsUnqueried() =
        withInventory { fixture ->
            val root = fixture.awaitProject()
            val targetNode = fixture.targetNode(root)
            val section = fixture.section(targetNode, IntellijInventorySection.RUNS)
            val publisher = project.messageBus.syncPublisher(IntellijInventoryListener.TOPIC)
            for (ref in listOf(
                fixture.target.copy(
                    workspace =
                        fixture.target.workspace.copy(
                            root =
                                fixture.target.workspace.root
                                    .resolve("other/"),
                        ),
                ),
                fixture.target.copy(module = ":different"),
                fixture.target.copy(target = "preview"),
                fixture.target,
            )) {
                publisher.activeRunsChanged(ref)
                com.intellij.util.ui.UIUtil
                    .dispatchAllInvocationEvents()
                assertFalse(fixture.tree.isExpanded(TreePath(section.path)))
                assertEquals("Expand to load", section.getChildAt(0).toString())
            }
            fixture.tree.expandPath(TreePath(section.path))
            fixture.awaitChild(section) { it.toString() == "No active runs available" }
            publisher.activeRunsChanged(fixture.target)
            com.intellij.util.ui.UIUtil
                .dispatchAllInvocationEvents()
            assertEquals(1, section.childCount)
        }

    fun testFirstDiscoveredProjectIsVisibleInTheInitiallyEmptyProjectsTree() =
        withInventory { fixture ->
            val owner = fixture.awaitProject()
            val module = fixture.targetNode(owner).parent as DefaultMutableTreeNode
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
            val children =
                branch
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

    fun testExpandedRunInventoryRefreshesOnTheExactRoleAndRemovesItWhenTheOperationCompletes() {
        val execution = IntellijRunDebugViews(project)
        project.replaceService(IntellijRunDebugViews::class.java, execution, testRootDisposable)
        withInventory { fixture ->
            val section = fixture.section(fixture.targetNode(fixture.awaitProject()), IntellijInventorySection.RUNS)
            fixture.tree.expandPath(TreePath(section.path))
            fixture.awaitChild(section) { it.toString() == "No active runs available" }
            val ref = fixture.board("Arrival").board.copy(receiptId = "package-9")
            val run = RunRef("client-run", ref, "desktop-packaged", "client", "54", entryId = ":course-play")
            val cap = CapabilitySet(emptySet(), emptyMap(), "registered")
            val device = RunDestination("desktop-packaged", "macos", "desktop", "15.0", "arm64", cap)
            val grant =
                aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant(
                    fixture.target.workspace,
                    "run",
                    true,
                    fixture.target.graphFingerprint,
                    "review-r9",
                )
            val request =
                LaunchRequest(
                    fixture.target,
                    ref,
                    device.id,
                    "development",
                    run.entryId,
                    null,
                    emptyList(),
                    listOf(run.role),
                    false,
                    grant,
                )
            val snapshot =
                RunSession(
                    "course-session",
                    LaunchPlan(request, device, ref, emptyList()),
                    listOf(run),
                    OperationPhase.RUNNING,
                    emptyList(),
                )
            val console = TextConsoleBuilderFactory.getInstance().createBuilder(project).console
            try {
                execution.recordSession(console, snapshot)
                val active = fixture.awaitChild(section) { it is IntellijInventoryNode }
                assertEquals(IntellijInventorySelection.Run(run), active.selection().entry?.selection)
                execution.recordSession(console, snapshot.copy(phase = OperationPhase.COMPLETED))
                fixture.awaitChild(section) { it.toString() == "No active runs available" }
                assertTrue(execution.activeRuns(fixture.target).isEmpty())
            } finally {
                execution.recordSession(console, snapshot.copy(phase = OperationPhase.COMPLETED))
                Disposer.dispose(console)
            }
        }
    }

    fun testCollapsingAnInFlightInventoryCancelsOnlyItsOwnLookupAndReopensTheUpdatedPage() =
        withInventory { fixture ->
            val section = fixture.storyboards()
            val path = TreePath(section.path)
            val requested = CompletableFuture<Unit>()
            val pending = CompletableFuture<Any>()
            nativeExchange("storyboards") {
                assertEquals(BoardList(fixture.target, null), decode<BoardList>(it))
                requested.complete(Unit)
                pending
            }
            fixture.tree.expandPath(path)
            await { requested.isDone }
            fixture.tree.collapsePath(path)
            assertFalse(fixture.tree.isExpanded(path))
            pending.complete(reply(Page(listOf(fixture.board("PreviousArrival")), null, "old-catalogue")))
            val current = fixture.board("CurrentArrival")
            fixture.boards(listOf(current))
            fixture.tree.expandPath(path)
            val node = fixture.awaitChild(section) { it is IntellijInventoryNode }
            assertEquals(current.title, node.selection().entry?.title)
            assertEquals(IntellijInventorySelection.Storyboard(current.board), node.selection().entry?.selection)
        }

    fun testInventoryIgnoresDuplicateProjectNotificationsForTheSameSnapshot() =
        withInventory { fixture ->
            val selected = fixture.storyboards()
            val board = fixture.board("Arrival")
            fixture.boards(listOf(board))
            fixture.tree.expandPath(TreePath(selected.path))
            val child = fixture.awaitChild(selected) { it is IntellijInventoryNode }
            val publisher = project.messageBus.syncPublisher(IntellijInventoryListener.TOPIC)
            val path = TreePath(child.path)
            fixture.tree.selectionPath = path
            repeat(2) { publisher.projectChanged(fixture.target.workspace.root) }
            com.intellij.util.ui.UIUtil
                .dispatchAllInvocationEvents()
            assertSame(child, fixture.tree.lastSelectedPathComponent)
            assertEquals(IntellijInventorySelection.Storyboard(board.board), selection(fixture.tree)?.entry?.selection)
        }

    fun testReopeningWorkspaceAfterRemovedPendingInventoryShowsOnlyTheNewRevision() =
        withInventory { fixture ->
            val workspace = fixture.target.workspace
            val previous = fixture.awaitProject()
            val section = fixture.storyboards()
            val requested = CompletableFuture<Unit>()
            val pending = CompletableFuture<Any>()
            nativeExchange("storyboards") {
                assertEquals(BoardList(fixture.target, null), decode<BoardList>(it))
                requested.complete(Unit)
                pending
            }
            fixture.tree.expandPath(TreePath(section.path))
            await { requested.isDone }
            controls.projectChanged(ProjectChange(workspace.root, null, false))
            await { fixture.branch() == null }
            val newWorkspace = workspace.copy(revision = workspace.revision + 1)
            val newTarget = fixture.target.copy(workspace = newWorkspace, dialect = SourceDialect.JAVA)
            val saved =
                fixture.snapshot.copy(
                    workspace = newWorkspace,
                    dialect = newTarget.dialect,
                    targets =
                        listOf(
                            fixture.snapshot.targets
                                .single()
                                .copy(ref = newTarget),
                        ),
                    active = newTarget,
                )
            controls.projectChanged(ProjectChange(workspace.root, saved, false))
            val restored = fixture.awaitProject()
            pending.complete(reply(Page(listOf(fixture.board("PriorArrival")), null, "inventory-r9")))
            com.intellij.util.ui.UIUtil
                .dispatchAllInvocationEvents()
            assertNotSame(previous, restored)
            assertNull(previous.parent)
            assertEquals(saved, restored.selection().project)
            val restoredTarget = fixture.targetNode(restored, newTarget)
            val restoredSection = fixture.section(restoredTarget, IntellijInventorySection.STORYBOARDS)
            assertEquals("Expand to load", restoredSection.getChildAt(0).toString())
            val current = fixture.board("CurrentArrival").let { it.copy(board = it.board.copy(target = newTarget)) }
            nativeReply("storyboards", Page(listOf(current), null, "inventory-r10")) {
                assertEquals(BoardList(newTarget, null), decode<BoardList>(it))
            }
            fixture.tree.expandPath(TreePath(restoredSection.path))
            assertEquals(
                current.title,
                fixture
                    .awaitChild(restoredSection) {
                        it is IntellijInventoryNode
                    }.selection()
                    .entry
                    ?.title,
            )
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

    fun testInventoryPopupActsOnTheClickedSectionInsteadOfThePreviouslySelectedTarget() =
        withInventory { fixture ->
            val root = fixture.awaitProject()
            val target = fixture.targetNode(root)
            val section = fixture.section(target, IntellijInventorySection.STORYBOARDS)
            val tree = fixture.tree
            tree.setSize(650, 400)
            tree.expandPath(TreePath(target.path))
            tree.selectionPath = TreePath(target.path)
            val row = checkNotNull(tree.getPathBounds(TreePath(section.path)))
            val nativePopupHandlers = tree.mouseListeners.filterIsInstance<com.intellij.ui.PopupHandler>()
            // Keep the headless tree selection path while omitting the popup window itself.
            nativePopupHandlers.forEach(tree::removeMouseListener)
            try {
                val click =
                    java.awt.event.MouseEvent(
                        tree,
                        java.awt.event.MouseEvent.MOUSE_RELEASED,
                        1L,
                        0,
                        row.x + 1,
                        row.y + 1,
                        1,
                        true,
                        java.awt.event.MouseEvent.BUTTON3,
                    )
                tree.dispatchEvent(click)
                assertEquals(section.selection(), selection(tree))
                val blank =
                    java.awt.event.MouseEvent(
                        tree,
                        java.awt.event.MouseEvent.MOUSE_RELEASED,
                        2L,
                        0,
                        row.x + 1,
                        tree.height - 1,
                        1,
                        true,
                        java.awt.event.MouseEvent.BUTTON3,
                    )
                tree.dispatchEvent(blank)
                assertNull(selection(tree))
            } finally {
                nativePopupHandlers.forEach(tree::addMouseListener)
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
        val snapshot = ProjectSnapshot(target.workspace, target.dialect, listOf(model), target, emptyList())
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

        fun targetNode(
            branch: DefaultMutableTreeNode,
            ref: TargetRef = target,
        ): DefaultMutableTreeNode =
            branch
                .depthFirstEnumeration()
                .toList()
                .map { it as DefaultMutableTreeNode }
                .first {
                    (it.userObject as? IntellijInventoryNode)?.let { node ->
                        node.target == ref &&
                            node.section == null
                    } ==
                        true
                }

        fun storyboards() = section(targetNode(awaitProject()), IntellijInventorySection.STORYBOARDS)

        fun section(
            parent: DefaultMutableTreeNode,
            section: IntellijInventorySection,
        ): DefaultMutableTreeNode =
            parent
                .children()
                .toList()
                .map { it as DefaultMutableTreeNode }
                .single { it.selection().section == section }

        fun awaitChild(
            section: DefaultMutableTreeNode,
            matches: (Any) -> Boolean,
        ): DefaultMutableTreeNode {
            await { section.childCount == 1 && matches((section.getChildAt(0) as DefaultMutableTreeNode).userObject) }
            return section.getChildAt(0) as DefaultMutableTreeNode
        }

        fun board(title: String): StoryboardView {
            val receipt =
                ArtefactRef(
                    Path.of(target.workspace.root).resolve("$title.sarga").toUri(),
                    "storyboard-source",
                    "digest-$title",
                    target,
                    null,
                    null,
                )
            return StoryboardView(receipt, title, "board-r9", emptyList(), emptyList())
        }

        fun boards(items: List<StoryboardView>) {
            nativeReply("storyboards", Page(items, null, "inventory-r9")) {
                assertEquals(BoardList(target, null), decode<BoardList>(it))
            }
        }
    }

    private fun selection(tree: Tree): IntellijInventoryNode? =
        DataManager.getInstance().let { manager ->
            inventoryNodeKey.getData(manager.customizeDataContext(manager.getDataContext(tree), tree as UiDataProvider))
        }

    private fun DefaultMutableTreeNode.selection() = userObject as IntellijInventoryNode
}
