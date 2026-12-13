package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationBoardRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationWorkspaceSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import com.intellij.icons.AllIcons
import com.intellij.ide.util.treeView.TreeState
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionPlaces
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DataSink
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.actionSystem.UiDataProvider
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.ui.ColoredTreeCellRenderer
import com.intellij.ui.PopupHandler
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.treeStructure.Tree
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.awt.BorderLayout
import java.awt.event.KeyEvent
import java.awt.event.MouseEvent
import java.net.URI
import java.nio.file.Path
import javax.swing.DefaultComboBoxModel
import javax.swing.Icon
import javax.swing.JPanel
import javax.swing.JTree
import javax.swing.event.TreeExpansionEvent
import javax.swing.event.TreeWillExpandListener
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.DefaultTreeModel
import javax.swing.tree.TreePath

internal data class IntellijInventoryNode(
    val title: String,
    val project: ProjectSnapshot,
    val module: String? = null,
    val target: TargetRef? = null,
    val section: IntellijInventorySection? = null,
    val entry: IntellijInventoryEntry? = null,
) {
    override fun toString(): String = title
}

internal class IntellijInventoryTree(
    private val project: Project,
) : Disposable {
    private val branches = IntellijInventoryBranches()
    private val reader = IntellijProjectInventory(project.service(), project.service())
    private val adapter = project.service<IntellijAdapter>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.EDT)
    private val root = DefaultMutableTreeNode()
    private val model = DefaultTreeModel(root)
    private val tree =
        object : Tree(model), UiDataProvider {
            override fun uiDataSnapshot(sink: DataSink) {
                val selected = lastSelectedPathComponent as? DefaultMutableTreeNode
                selected?.selection()?.let { sink[inventoryNodeKey] = it }
            }

            override fun processMouseEvent(event: MouseEvent) {
                if (event.isPopupTrigger) selectionPath = getPathForLocation(event.x, event.y)
                val node = getPathForLocation(event.x, event.y)?.lastPathComponent as? DefaultMutableTreeNode
                val clickCount = if (node?.userObject is OutputItem.Board) 1 else 2
                val activate =
                    event.id == MouseEvent.MOUSE_CLICKED && event.button == MouseEvent.BUTTON1 &&
                        event.clickCount == clickCount
                if (activate && openGallery(node)) return
                super.processMouseEvent(event)
            }

            override fun processKeyEvent(event: KeyEvent) {
                if (event.id == KeyEvent.KEY_PRESSED && event.keyCode == KeyEvent.VK_ENTER &&
                    openGallery(lastSelectedPathComponent)
                ) {
                    return
                }
                super.processKeyEvent(event)
            }
        }.apply {
            isRootVisible = false
            showsRootHandles = true
            accessibleContext.accessibleName = "Sarga projects"
            cellRenderer =
                object : ColoredTreeCellRenderer() {
                    override fun customizeCellRenderer(
                        tree: JTree,
                        value: Any?,
                        selected: Boolean,
                        expanded: Boolean,
                        leaf: Boolean,
                        row: Int,
                        hasFocus: Boolean,
                    ) {
                        val entry = (value as? DefaultMutableTreeNode)?.userObject
                        icon =
                            when (entry) {
                                is InventoryGroup -> {
                                    entry.icon
                                }

                                is OutputSection.Storyboards, is OutputItem.Board -> {
                                    AllIcons.Actions.Preview
                                }

                                is OutputSection.Artefacts, is OutputItem.Artefact -> {
                                    AllIcons.Nodes.Artifact
                                }

                                is PresentationInventory -> {
                                    AllIcons.Nodes.Module
                                }

                                is IntellijInventoryNode -> {
                                    when {
                                        entry.section == IntellijInventorySection.PIPELINES -> {
                                            AllIcons.FileTypes.Diagram
                                        }
                                        entry.target != null -> AllIcons.Nodes.Target
                                        else -> AllIcons.Nodes.Module
                                    }
                                }

                                else -> {
                                    if (leaf) null else AllIcons.Nodes.Folder
                                }
                            }
                        append(entry?.toString().orEmpty())
                    }
                }
        }
    private val projectChoices = DefaultComboBoxModel<ProjectChoice>()
    private val picker =
        ComboBox(projectChoices).apply {
            accessibleContext.accessibleName = "Select Sarga Project"
        }
    val component =
        JPanel(BorderLayout()).apply {
            add(picker, BorderLayout.NORTH)
            add(JBScrollPane(tree), BorderLayout.CENTER)
        }
    private var refreshing = false
    private val projects = mutableMapOf<URI, DefaultMutableTreeNode>()
    private val loading = mutableMapOf<DefaultMutableTreeNode, Job>()
    private val loaded = mutableSetOf<DefaultMutableTreeNode>()

    init {
        picker.addActionListener {
            if (!refreshing) showSelectedProject()
        }
        PopupHandler.installPopupMenu(
            tree,
            object : DefaultActionGroup() {
                override fun getActionUpdateThread() = ActionUpdateThread.EDT

                override fun getChildren(event: AnActionEvent?): Array<AnAction> =
                    actions(tree.lastSelectedPathComponent as? DefaultMutableTreeNode).toTypedArray()
            },
            ActionPlaces.TOOLWINDOW_POPUP,
        )
        tree.addTreeWillExpandListener(
            object : TreeWillExpandListener {
                override fun treeWillExpand(event: TreeExpansionEvent) {
                    val node = event.path.lastPathComponent as? DefaultMutableTreeNode ?: return
                    load(node)
                }

                override fun treeWillCollapse(event: TreeExpansionEvent) {
                    val node = event.path.lastPathComponent as? DefaultMutableTreeNode ?: return
                    loading.remove(node)?.cancel()
                    loaded.remove(node)
                }
            },
        )
        project.messageBus.connect(this).subscribe(
            IntellijInventoryListener.TOPIC,
            object : IntellijInventoryListener {
                override fun projectChanged(root: URI) {
                    scope.launch { refresh(root) }
                }

                override fun activeRunsChanged(target: TargetRef) {
                    scope.launch { refreshRuns(target) }
                }
            },
        )
        adapter.snapshots().forEach { snapshot -> addProject(snapshot) }
        adapter.presentationSnapshots().filter { it.workspace.root !in projects }.forEach(::addPresentation)
        refreshPicker()
    }

    private fun refresh(uri: URI) {
        val snapshot = adapter.snapshots().firstOrNull { it.workspace.root == uri }
        val presentation = adapter.presentationSnapshots().firstOrNull { it.workspace.root == uri }
        val previous = projects[uri]
        if (snapshot != null && previous?.selection()?.project == snapshot ||
            snapshot == null && previous?.userObject.let { it is PresentationInventory && it.snapshot == presentation }
        ) {
            return
        }
        val state = TreeState.createOn(tree)
        if (previous != null) {
            val nodes = previous.depthFirstEnumeration()
            while (nodes.hasMoreElements()) {
                val node = nodes.nextElement() as DefaultMutableTreeNode
                loading.remove(node)?.cancel()
                loaded.remove(node)
            }
            if (previous.parent === root) model.removeNodeFromParent(previous)
            projects.remove(uri)
        }
        if (snapshot != null) {
            addProject(snapshot)
        } else if (presentation != null) {
            addPresentation(presentation)
        }
        refreshPicker()
        state.applyTo(tree)
    }

    private fun addProject(snapshot: ProjectSnapshot) {
        projects[snapshot.workspace.root] = branches.project(snapshot)
    }

    private fun addPresentation(snapshot: PresentationWorkspaceSnapshot) {
        val key = snapshot.workspace.root
        val project = DefaultMutableTreeNode(PresentationInventory(snapshot))
        project.add(branches.outputSection(OutputSection.Storyboards(snapshot.workspace)))
        projects[key] = project
    }

    private fun refreshPicker() {
        val selected = (picker.selectedItem as? ProjectChoice)?.root
        val choices = projects.keys.sorted().map(::ProjectChoice)
        if ((0 until projectChoices.size).map(projectChoices::getElementAt) != choices) {
            refreshing = true
            try {
                projectChoices.removeAllElements()
                projectChoices.addAll(choices)
                picker.selectedItem = choices.firstOrNull { it.root == selected } ?: choices.firstOrNull()
            } finally {
                refreshing = false
            }
        }
        picker.isEnabled = choices.isNotEmpty()
        showSelectedProject()
    }

    private fun showSelectedProject() {
        val selected = (picker.selectedItem as? ProjectChoice)?.root?.let(projects::get)
        val current = if (root.childCount == 0) null else root.getChildAt(0)
        if (selected === current) return
        if (current != null) model.removeNodeFromParent(current as DefaultMutableTreeNode)
        if (selected != null) {
            model.insertNodeInto(selected, root, 0)
            tree.expandPath(TreePath(selected.path))
        }
    }

    private data class ProjectChoice(
        val root: URI,
    ) {
        override fun toString(): String = Path.of(root).fileName?.toString() ?: root.toString()
    }

    private fun openGallery(node: Any?): Boolean {
        val selection = (node as? DefaultMutableTreeNode)?.userObject
        if (selection !is OutputItem && selection !is OutputSection.Storyboards) return false
        project.service<IntellijRequests>().action {
            when (selection) {
                is OutputItem.Board -> {
                    project.service<IntellijPresentationGallery>().openPlayer(selection.ref)
                }

                is OutputItem.Artefact -> {
                    project.service<IntellijScopedResults>().openFromInventory(selection.ref)
                }

                is OutputSection.Storyboards -> {
                    project.service<IntellijPresentationGallery>().gallery(
                        selection.workspace,
                    )
                }

                else -> {
                    Unit
                }
            }
        }
        return true
    }

    private fun actions(node: DefaultMutableTreeNode?): List<AnAction> {
        if (node == null) return emptyList()
        return when (val item = node.userObject) {
            is OutputItem, is OutputSection.Storyboards -> {
                listOf(
                    sidebarAction("Open", AllIcons.Actions.Preview) { openGallery(node) },
                )
            }

            is IntellijInventoryNode -> {
                inventoryActions(item)
            }

            else -> {
                emptyList()
            }
        }
    }

    private fun inventoryActions(node: IntellijInventoryNode): List<AnAction> {
        fun contextual(
            id: String,
            title: String,
            icon: Icon,
        ) = sidebarAction(title, icon) {
            val selection = IntellijActionAnchor(null, node, node.project.workspace)
            project.service<IntellijRequests>().action {
                project.service<IntellijMenuContext>().invoke(selection, id)
            }
        }
        return when (val entry = node.entry?.selection) {
            is IntellijInventorySelection.Pipeline -> {
                if (entry.registration.ref == null) {
                    emptyList()
                } else {
                    listOf(
                        contextual("pipeline.view", "View", AllIcons.FileTypes.Diagram),
                        contextual("pipeline.run", "Run", AllIcons.Actions.Execute),
                    )
                }
            }

            is IntellijInventorySelection.Storyboard -> {
                listOf(contextual("storyboard.open", "Open", AllIcons.Actions.Preview))
            }

            is IntellijInventorySelection.Asset -> {
                listOf(contextual("asset.inspect", "Inspect", AllIcons.Actions.Preview))
            }

            is IntellijInventorySelection.Result -> {
                listOf(contextual("results.inspect", "Inspect", AllIcons.Actions.Preview))
            }

            is IntellijInventorySelection.Test -> {
                listOf(
                    contextual(if (entry.suite) "test.run-suite" else "test.run-case", "Run", AllIcons.Actions.Execute),
                )
            }

            is IntellijInventorySelection.Run -> {
                listOf(
                    contextual("run.inspect", "Observe", AllIcons.Actions.Preview),
                    contextual("run.results", "Results", AllIcons.Nodes.Artifact),
                    contextual("run.stop", "Stop", AllIcons.Actions.Suspend),
                )
            }

            is IntellijInventorySelection.Operation -> {
                listOf(contextual("operation.cancel", "Cancel", AllIcons.Actions.Cancel))
            }

            null -> nodeActions(node, ::contextual)
        }
    }

    private fun nodeActions(
        node: IntellijInventoryNode,
        contextual: (String, String, Icon) -> AnAction,
    ): List<AnAction> =
        when {
            node.section != null -> {
                emptyList()
            }

            node.target != null -> {
                targetActions(node, contextual)
            }

            node.module != null && node.module != ":" -> {
                listOf(contextual("project.add-submodule", "New Submodule", AllIcons.General.Add))
            }

            else -> {
                listOf(contextual("project.add-module", "New Module", AllIcons.General.Add))
            }
        }

    private fun targetActions(
        node: IntellijInventoryNode,
        contextual: (String, String, Icon) -> AnAction,
    ): List<AnAction> =
        buildList {
            val game =
                node.project.targets
                    .find { it.ref == node.target }
                    ?.gameTarget
            if (game != null && game.target.role != "content") {
                add(contextual("game.run", "Run", AllIcons.Actions.Execute))
                add(contextual("game.debug", "Debug", AllIcons.Actions.StartDebugger))
            }
            add(contextual("build.target", "Build", AllIcons.Actions.Compile))
            add(sidebarAction("Inspect", AllIcons.Actions.Preview, InspectSargaTarget()::actionPerformed))
            add(sidebarAction("Select", AllIcons.Actions.Checked, SelectSargaTarget()::actionPerformed))
            add(contextual("results.project", "Results", AllIcons.Nodes.Artifact))
        }

    private fun sidebarAction(
        title: String,
        icon: Icon,
        invoke: (AnActionEvent) -> Unit,
    ): AnAction =
        object : AnAction(title, title, icon) {
            override fun getActionUpdateThread() = ActionUpdateThread.EDT

            override fun actionPerformed(event: AnActionEvent) = invoke(event)
        }

    private fun loadOutputs(
        node: DefaultMutableTreeNode,
        section: OutputSection,
    ) {
        if (node in loaded || node in loading) return
        loading[node] =
            scope.launch {
                val entries =
                    try {
                        withContext(Dispatchers.IO) {
                            when (section) {
                                is OutputSection.Storyboards -> {
                                    storyboardNodes(project.service<IntellijPresentationGallery>().catalogue(section.workspace))
                                }

                                is OutputSection.Artefacts -> {
                                    project
                                        .service<IntellijScopedResults>()
                                        .projectReceipts(
                                            section.workspace,
                                        ).items
                                        .map {
                                            OutputItem.Artefact(
                                                it.ref.uri.path
                                                    ?.trimEnd('/')
                                                    ?.substringAfterLast('/') ?: it.ref.format,
                                                it.ref,
                                            )
                                        }
                                }
                            }
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        loading.remove(node)
                        if (node.root ===
                            root
                        ) {
                            replaceChildren(node, listOf(failure.message ?: "Sarga could not load this section."))
                        }
                        return@launch
                    }
                loading.remove(node)
                if (node.root !== root) return@launch
                loaded.add(node)
                replaceChildren(node, entries.ifEmpty { listOf("No items") })
            }
    }

    private fun storyboardNodes(boards: List<StoryboardView>): List<DefaultMutableTreeNode> {
        val root = DefaultMutableTreeNode()
        val branches = mutableMapOf<Triple<DefaultMutableTreeNode, String, String>, DefaultMutableTreeNode>()
        fun branch(parent: DefaultMutableTreeNode, kind: String, id: String, title: String): DefaultMutableTreeNode =
            branches.getOrPut(Triple(parent, kind, id)) {
                DefaultMutableTreeNode(title).also(parent::add)
            }

        for (board in boards) {
            val location = board.catalogueLocation
            var parent = root
            for (module in location?.modulePath.orEmpty()) {
                parent = branch(parent, "module", module.id, module.title ?: storyboardLabel(module.id.substringAfterLast('/')))
            }
            val type = location?.boardType ?: board.sdkIdentity?.kind ?: "storyboard"
            val category = branch(parent, "type", type, storyboardLabel(type.substringAfterLast('.')))
            val title = location?.let { "${board.title} · ${it.version}" } ?: board.title
            category.add(DefaultMutableTreeNode(OutputItem.Board(title, checkNotNull(board.presentationBoard))))
        }
        return root.children().toList().filterIsInstance<DefaultMutableTreeNode>()
    }

    private fun storyboardLabel(value: String): String =
        value.split('-', '_').joinToString(" ") { it.replaceFirstChar(Char::titlecaseChar) }

    private fun replaceChildren(
        node: DefaultMutableTreeNode,
        entries: List<Any>,
    ) {
        val path = TreePath(node.path)
        val expanded = tree.isExpanded(path)
        node.removeAllChildren()
        entries.forEach { node.add(it as? DefaultMutableTreeNode ?: DefaultMutableTreeNode(it)) }
        model.nodeStructureChanged(node)
        if (expanded) tree.expandPath(path)
    }

    private fun load(node: DefaultMutableTreeNode) {
        val sectionNode = node.userObject as? OutputSection
        if (sectionNode != null) return loadOutputs(node, sectionNode)
        val selection = node.selection() ?: return
        val section = selection.section ?: return
        val target = selection.target ?: return
        if (selection.entry != null || node in loaded || node in loading) return
        loading[node] =
            scope.launch {
                val children =
                    try {
                        val entries = withContext(Dispatchers.IO) { reader.entries(section, target) }
                        entries
                            .map { DefaultMutableTreeNode(selection.copy(title = it.toString(), entry = it)) }
                            .ifEmpty { listOf(DefaultMutableTreeNode("No ${section.title.lowercase()} available")) }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        listOf(
                            DefaultMutableTreeNode(
                                failure.message ?: "Sarga could not load ${section.title.lowercase()}",
                            ),
                        )
                    }
                loading.remove(node)
                if (node.root !== root || adapter.snapshots().none { it == selection.project }) return@launch
                loaded.add(node)
                node.removeAllChildren()
                children.forEach(node::add)
                val path = TreePath(node.path)
                val expanded = tree.isExpanded(path)
                model.nodeStructureChanged(node)
                if (expanded) tree.expandPath(path)
            }
    }

    private fun refreshRuns(target: TargetRef) {
        val branch = projects[target.workspace.root] ?: return
        val branches = branch.depthFirstEnumeration()
        while (branches.hasMoreElements()) {
            val node = branches.nextElement() as DefaultMutableTreeNode
            val selection = node.selection() ?: continue
            val owner = selection.target ?: continue
            if (selection.section != IntellijInventorySection.RUNS || selection.entry != null ||
                owner.module != target.module || owner.target != target.target
            ) {
                continue
            }
            val path = TreePath(node.path)
            loaded.remove(node)
            loading.remove(node)?.cancel()
            if (tree.isExpanded(path)) load(node)
            return
        }
    }

    private fun DefaultMutableTreeNode.selection() = userObject as? IntellijInventoryNode

    override fun dispose() = scope.cancel()
}

private data class PresentationInventory(
    val snapshot: PresentationWorkspaceSnapshot,
) {
    override fun toString(): String = "${Path.of(snapshot.workspace.root).fileName} · Presentation"
}

internal sealed class OutputSection(
    val workspace: WorkspaceRef,
    private val title: String,
) {
    class Storyboards(
        workspace: WorkspaceRef,
    ) : OutputSection(workspace, "Storyboards")

    class Artefacts(
        workspace: WorkspaceRef,
    ) : OutputSection(workspace, "Artefacts")

    override fun toString(): String = title
}

private sealed class OutputItem(
    private val title: String,
) {
    class Board(
        title: String,
        val ref: PresentationBoardRef,
    ) : OutputItem(title)

    class Artefact(
        title: String,
        val ref: ArtefactRef,
    ) : OutputItem(title)

    override fun toString(): String = title
}
