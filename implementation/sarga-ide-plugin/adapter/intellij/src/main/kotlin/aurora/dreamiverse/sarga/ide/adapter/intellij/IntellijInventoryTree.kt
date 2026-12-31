package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildHierarchyKind
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationBoardRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationWorkspaceSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetModel
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceInventoryChange
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceInventorySection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import com.intellij.icons.AllIcons
import com.intellij.ide.util.treeView.TreeState
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionPlaces
import com.intellij.openapi.actionSystem.DataSink
import com.intellij.openapi.actionSystem.UiDataProvider
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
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
import javax.swing.JButton
import javax.swing.JPanel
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
    val hierarchy: IntellijBuildBranch? = null,
    val measurement: IntellijMeasurementSelection? = null,
) {
    override fun toString(): String = title
}

internal class IntellijInventoryTree(
    private val project: Project,
) : Disposable {
    private val reader = IntellijProjectInventory(project.service(), project.service())
    private val adapter = project.service<IntellijAdapter>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.EDT)
    private val emptyRoot = DefaultMutableTreeNode()
    private val model = DefaultTreeModel(emptyRoot)
    private val tree =
        object : Tree(model), UiDataProvider {
            override fun uiDataSnapshot(sink: DataSink) {
                val selected = lastSelectedPathComponent as? DefaultMutableTreeNode
                selected?.selection()?.let { sink[inventoryNodeKey] = it }
            }

            override fun processMouseEvent(event: MouseEvent) {
                if (event.isPopupTrigger) selectionPath = getPathForLocation(event.x, event.y)
                val node = getPathForLocation(event.x, event.y)?.lastPathComponent as? DefaultMutableTreeNode
                val selection = node?.selection()
                val buildItem = selection?.hierarchy != null || selection?.measurement != null
                val singleClick = node?.userObject is OutputItem.Board || buildItem
                val clickCount = if (singleClick) 1 else 2
                if (event.id == MouseEvent.MOUSE_CLICKED && event.button == MouseEvent.BUTTON1 &&
                    event.clickCount == clickCount && openItem(node)
                ) {
                    return
                }
                super.processMouseEvent(event)
            }

            override fun processKeyEvent(event: KeyEvent) {
                if (event.id == KeyEvent.KEY_PRESSED && event.keyCode == KeyEvent.VK_ENTER &&
                    openItem(lastSelectedPathComponent)
                ) {
                    return
                }
                super.processKeyEvent(event)
            }
        }.apply {
            isRootVisible = false
            showsRootHandles = true
            accessibleContext.accessibleName = "Sarga projects"
        }
    private val projectChoices = DefaultComboBoxModel<ProjectChoice>()
    private val picker =
        ComboBox(projectChoices).apply {
            accessibleContext.accessibleName = "Sarga project"
        }
    private val newModuleAction =
        JButton(AllIcons.Actions.NewFolder).apply {
            isEnabled = false
            toolTipText = "New Module"
            accessibleContext.accessibleName = "New Module"
            addActionListener {
                val choice = picker.selectedItem as? ProjectChoice ?: return@addActionListener
                val workspace = projects[choice.root]?.selection()?.project?.workspace ?: return@addActionListener
                openScaffoldModuleForm(project, workspace, choice.label)
            }
        }
    private val boardsAction =
        JButton("View Storyboards").apply {
            isEnabled = false
            addActionListener {
                val root = (picker.selectedItem as? ProjectChoice)?.root ?: return@addActionListener
                projects[root]?.children()?.toList()?.filterIsInstance<DefaultMutableTreeNode>()
                    ?.firstOrNull { it.userObject is OutputSection.Storyboards }?.let { tree.expandPath(TreePath(it.path)) }
                project.service<IntellijRequests>().action {
                    project.service<IntellijPresentationGallery>().openWorkspace(
                        root,
                    )
                }
            }
        }
    private val artefactsAction =
        JButton("Inspect Artefacts").apply {
            isEnabled = false
            addActionListener {
                val selected = (picker.selectedItem as? ProjectChoice)?.root ?: return@addActionListener
                val workspace = projects[selected]?.selection()?.project?.workspace ?: return@addActionListener
                project.service<IntellijRequests>().action {
                    project.service<IntellijScopedResults>().workspace(
                        workspace,
                        null,
                    )
                }
            }
        }
    val component =
        JPanel(BorderLayout()).apply {
            val commands =
                JPanel().apply {
                    add(boardsAction)
                    add(artefactsAction)
                }
            add(
                JPanel(BorderLayout()).apply {
                    add(
                        JPanel(BorderLayout()).apply {
                            add(picker, BorderLayout.CENTER)
                            add(newModuleAction, BorderLayout.EAST)
                        },
                        BorderLayout.NORTH,
                    )
                    add(commands, BorderLayout.SOUTH)
                },
                BorderLayout.NORTH,
            )
            add(JBScrollPane(tree), BorderLayout.CENTER)
        }
    private var refreshing = false
    private var createdProject: URI? = null
    private val createdModules = mutableMapOf<URI, String>()
    private val projects = mutableMapOf<URI, DefaultMutableTreeNode>()
    private val loading = mutableMapOf<DefaultMutableTreeNode, Job>()
    private val loaded = mutableSetOf<DefaultMutableTreeNode>()

    init {
        picker.addActionListener {
            if (!refreshing) showSelectedProject()
        }
        PopupHandler.installPopupMenu(tree, "Sarga.SidebarActions", ActionPlaces.TOOLWINDOW_POPUP)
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

                override fun scaffoldCreated(root: URI) {
                    createdProject = root
                    refreshPicker()
                }

                override fun moduleCreated(
                    root: URI,
                    module: String,
                ) {
                    createdModules[root] = module
                    revealCreatedModule(tree, (picker.selectedItem as? ProjectChoice)?.root, createdModules)
                }

                override fun inventoryChanged(change: WorkspaceInventoryChange) {
                    scope.launch {
                        val branch = projects[change.workspace.root] ?: return@launch
                        watchedBranches(branch, change).forEach(::refreshBranch)
                    }
                }

                override fun activeRunsChanged(target: TargetRef) {
                    scope.launch {
                        val project = projects[target.workspace.root] ?: return@launch
                        activeRunBranch(project, target)?.let(::refreshBranch)
                    }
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
            projects.remove(uri)
        }
        if (snapshot != null) {
            addProject(snapshot)
        } else if (presentation != null) {
            addPresentation(presentation)
        }
        refreshPicker()
        state.applyTo(tree)
        revealCreatedModule(tree, (picker.selectedItem as? ProjectChoice)?.root, createdModules)
    }

    private fun addProject(snapshot: ProjectSnapshot) {
        val key = snapshot.workspace.root
        val title = "${snapshot.workspace.id} · ${snapshot.dialect.id}"
        val project = DefaultMutableTreeNode(IntellijInventoryNode(title, snapshot))
        project.add(outputSection(OutputSection.Pipelines(snapshot)))
        snapshot.presentation?.let { project.add(outputSection(OutputSection.Storyboards(it.workspace))) }
        project.add(outputSection(OutputSection.Artefacts(snapshot.workspace)))
        val gameTargets = snapshot.targets.filter { it.gameTarget != null }
        if (gameTargets.isNotEmpty()) {
            val games = DefaultMutableTreeNode("Game Targets")
            gameTargets.sortedBy { it.gameTarget?.target?.targetId }.forEach { games.add(targetNode(snapshot, it)) }
            project.insert(games, 1)
        }
        val targets = snapshot.targets.filter { it.gameTarget == null }.groupBy { it.ref.module }
        val modules =
            (snapshot.declaredModules.keys + targets.keys).sorted().associateWith { module ->
                DefaultMutableTreeNode(IntellijInventoryNode(module, snapshot, module))
            }
        for ((module, node) in modules) {
            val parent =
                generateSequence(module) { candidate ->
                    if (candidate == ":") null else candidate.substringBeforeLast(':').ifEmpty { ":" }
                }.drop(1).firstNotNullOfOrNull(modules::get) ?: project
            parent.add(node)
            targets[module].orEmpty().sortedBy { it.ref.target }.forEach { node.add(targetNode(snapshot, it)) }
        }
        projects[key] = project
    }

    private fun addPresentation(snapshot: PresentationWorkspaceSnapshot) {
        val key = snapshot.workspace.root
        val project = DefaultMutableTreeNode(PresentationInventory(snapshot))
        project.add(outputSection(OutputSection.Storyboards(snapshot.workspace)))
        projects[key] = project
    }

    private fun refreshPicker() {
        val selected = (picker.selectedItem as? ProjectChoice)?.root
        val paths = projects.keys.map { it to Path.of(it) }
        val labels = paths.groupingBy { it.second.fileName?.toString() }.eachCount()
        val choices =
            paths
                .map { (uri, path) ->
                    val name = path.fileName?.toString() ?: path.toString()
                    val label = if ((labels[name] ?: 0) > 1) "$name · $path" else name
                    ProjectChoice(uri, label)
                }.sortedBy(ProjectChoice::label)
        val created = choices.firstOrNull { it.root == createdProject }
        if (created != null) createdProject = null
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
        if (created != null) picker.selectedItem = created
        picker.isEnabled = choices.isNotEmpty()
        showSelectedProject()
    }

    private fun showSelectedProject() {
        val selected = (picker.selectedItem as? ProjectChoice)?.root?.let(projects::get)
        boardsAction.isEnabled = selected?.children()?.toList()?.any {
            (it as DefaultMutableTreeNode).userObject is OutputSection.Storyboards
        } == true
        artefactsAction.isEnabled = selected?.selection() != null
        newModuleAction.isEnabled = selected?.selection() != null
        val next = selected ?: emptyRoot
        if (next === model.root) {
            revealCreatedModule(tree, (picker.selectedItem as? ProjectChoice)?.root, createdModules)
            return
        }
        loading.values.forEach { it.cancel() }
        loading.clear()
        model.setRoot(next)
        tree.expandPath(TreePath(next.path))
        revealCreatedModule(tree, (picker.selectedItem as? ProjectChoice)?.root, createdModules)
    }

    private data class ProjectChoice(
        val root: URI,
        val label: String,
    ) {
        override fun toString(): String = label
    }

    private fun openItem(node: Any?): Boolean =
        when (val item = (node as? DefaultMutableTreeNode)?.userObject) {
            is IntellijInventoryNode -> {
                openBuildOrMeasurement(item, project, adapter)
            }

            is OutputItem -> {
                project.service<IntellijRequests>().action {
                    when (item) {
                        is OutputItem.Board -> project.service<IntellijPresentationGallery>().openPlayer(item.ref)
                        is OutputItem.Artefact -> project.service<IntellijScopedResults>().openFromInventory(item.ref)
                    }
                }
                true
            }

            else -> {
                false
            }
        }

    private fun outputSection(section: OutputSection) =
        DefaultMutableTreeNode(section).apply {
            add(DefaultMutableTreeNode("Expand to load"))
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
                                is OutputSection.Pipelines -> {
                                    val graph = reader.hierarchy(section.workspace)
                                    val items = graph.items.associateBy { it.id }
                                    graph.items.filter { it.kind == BuildHierarchyKind.PIPELINE }.map {
                                        IntellijBuildBranch(it, items).treeNode(section.project)
                                    } + graph.diagnostics.map { it.message }
                                }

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
                        if (node.root === model.root) {
                            replaceChildren(node, listOf(failure.message ?: "Sarga could not load this section."))
                        }
                        return@launch
                    }
                loading.remove(node)
                if (node.root !== model.root) return@launch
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
        when (val item = node.userObject) {
            is OutputSection -> {
                loadOutputs(node, item)
            }

            is IntellijInventoryNode -> {
                val hierarchy = item.hierarchy
                if (hierarchy == null) {
                    loadTarget(node, item)
                } else if (loaded.add(node)) {
                    replaceChildren(node, hierarchy.children(item))
                }
            }
        }
    }

    private fun loadTarget(
        node: DefaultMutableTreeNode,
        selection: IntellijInventoryNode,
    ) {
        val target = selection.target ?: return
        val section = selection.section
        if (section == null) {
            loadGameEntries(node, selection.project, target)
        } else if (selection.entry == null && node !in loaded && node !in loading) {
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
                    if (node.root === model.root && adapter.snapshots().any { it == selection.project }) {
                        loaded.add(node)
                        replaceChildren(node, children)
                    }
                }
        }
    }

    private fun loadGameEntries(
        node: DefaultMutableTreeNode,
        snapshot: ProjectSnapshot,
        ref: TargetRef,
    ) {
        val placeholder =
            node
                .children()
                .toList()
                .filterIsInstance<DefaultMutableTreeNode>()
                .firstOrNull { it.userObject == PendingGameEntries }
        if (placeholder == null || node in loading || snapshot.targets.none { it.ref == ref }) return
        loading[node] =
            scope.launch {
                val entries =
                    try {
                        withContext(Dispatchers.IO) {
                            reader.gameEntries(ref).map { gameEntryNode(snapshot, ref, it) }
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: IllegalStateException) {
                        listOf(DefaultMutableTreeNode(failure.message ?: "Sarga could not discover launch entries."))
                    }
                loading.remove(node)
                if (node.root !== model.root) return@launch
                loaded.add(node)
                model.removeNodeFromParent(placeholder)
                entries.forEachIndexed { index, entry -> model.insertNodeInto(entry, node, index) }
            }
    }

    private fun refreshBranch(node: DefaultMutableTreeNode) {
        val path = TreePath(node.path)
        loaded.remove(node)
        loading.remove(node)?.cancel()
        when {
            node.root !== model.root -> {
                node.removeAllChildren()
                node.add(DefaultMutableTreeNode("Expand to load"))
            }

            tree.isExpanded(path) && tree.getRowForPath(path) >= 0 -> {
                load(node)
            }

            else -> {
                replaceChildren(node, listOf("Expand to load"))
            }
        }
    }

    override fun dispose() = scope.cancel()
}

private fun watchedBranches(
    project: DefaultMutableTreeNode,
    change: WorkspaceInventoryChange,
): List<DefaultMutableTreeNode> =
    project
        .depthFirstEnumeration()
        .toList()
        .filterIsInstance<DefaultMutableTreeNode>()
        .filter { node -> watchedSection(node)?.name?.let(change.sections::contains) == true }

private fun activeRunBranch(
    project: DefaultMutableTreeNode,
    target: TargetRef,
): DefaultMutableTreeNode? =
    project
        .depthFirstEnumeration()
        .asSequence()
        .filterIsInstance<DefaultMutableTreeNode>()
        .firstOrNull {
            val selection = it.selection()
            val owner = selection?.target
            selection?.section == IntellijInventorySection.RUNS && selection.entry == null &&
                owner?.module == target.module && owner.target == target.target
        }

private fun watchedSection(node: DefaultMutableTreeNode): WorkspaceInventorySection? =
    when (val item = node.userObject) {
        is OutputSection.Pipelines -> WorkspaceInventorySection.PIPELINES
        is OutputSection.Storyboards -> WorkspaceInventorySection.STORYBOARDS
        is OutputSection.Artefacts -> WorkspaceInventorySection.RESULTS
        is IntellijInventoryNode -> if (item.entry == null) item.section?.watched() else null
        else -> null
    }

private fun IntellijInventorySection.watched(): WorkspaceInventorySection? =
    when (this) {
        IntellijInventorySection.PIPELINES -> WorkspaceInventorySection.PIPELINES
        IntellijInventorySection.STORYBOARDS -> WorkspaceInventorySection.STORYBOARDS
        IntellijInventorySection.ASSETS -> WorkspaceInventorySection.ASSETS
        IntellijInventorySection.RESULTS -> WorkspaceInventorySection.RESULTS
        IntellijInventorySection.TESTS -> WorkspaceInventorySection.TESTS
        IntellijInventorySection.RUNS -> null
    }

private fun DefaultMutableTreeNode.selection() = userObject as? IntellijInventoryNode

private fun targetNode(
    project: ProjectSnapshot,
    target: TargetModel,
): DefaultMutableTreeNode {
    val ref = target.ref
    val game = target.gameTarget
    val label = game?.target?.targetId?.substringAfterLast(':') ?: ref.target
    val node = DefaultMutableTreeNode(IntellijInventoryNode(label, project, ref.module, ref))
    if (readsNativeEntries(target)) {
        node.add(DefaultMutableTreeNode(PendingGameEntries))
    } else if (game != null) {
        gameEntrySelections(target.buildActions).forEach { node.add(gameEntryNode(project, ref, it)) }
    }
    for (section in IntellijInventorySection.entries) {
        if (section == IntellijInventorySection.STORYBOARDS && project.presentation != null) continue
        val branch = DefaultMutableTreeNode(IntellijInventoryNode(section.title, project, ref.module, ref, section))
        branch.add(DefaultMutableTreeNode("Expand to load"))
        node.add(branch)
    }
    return node
}

private object PendingGameEntries {
    override fun toString(): String = "Loading launch entries"
}

private fun readsNativeEntries(target: TargetModel): Boolean =
    target.gameTarget != null && target.buildActions.isEmpty() && "build.actions.list" in target.capabilities.available

private fun gameEntryNode(
    project: ProjectSnapshot,
    target: TargetRef,
    entry: IntellijInventoryEntry,
) = DefaultMutableTreeNode(IntellijInventoryNode(entry.title, project, target.module, target, entry = entry))

private data class PresentationInventory(
    val snapshot: PresentationWorkspaceSnapshot,
) {
    override fun toString(): String = "${Path.of(snapshot.workspace.root).fileName} · Presentation"
}

private sealed class OutputSection(
    val workspace: WorkspaceRef,
    private val title: String,
) {
    class Pipelines(
        val project: ProjectSnapshot,
    ) : OutputSection(project.workspace, "Pipelines")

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

private fun revealCreatedModule(
    tree: Tree,
    project: URI?,
    pending: MutableMap<URI, String>,
) {
    val root = tree.model.root as? DefaultMutableTreeNode ?: return
    val workspace = (root.userObject as? IntellijInventoryNode)?.project
    val module = pending[project]
    if (workspace?.declaredModules?.containsKey(module) != true ||
        workspace.workspace.root != project
    ) {
        return
    }
    root
        .depthFirstEnumeration()
        .toList()
        .filterIsInstance<DefaultMutableTreeNode>()
        .firstOrNull {
            val node = it.userObject as? IntellijInventoryNode
            node != null && node.module == module && node.target == null
        }?.let {
            pending.remove(project)
            val path = TreePath(it.path)
            tree.selectionPath = path
            tree.scrollPathToVisible(path)
        }
}

private fun storyboardLabel(value: String): String =
    value.split('-', '_').joinToString(" ") { it.replaceFirstChar(Char::titlecaseChar) }

private fun openBuildOrMeasurement(
    item: IntellijInventoryNode,
    project: Project,
    adapter: IntellijAdapter,
): Boolean {
    val measurement = item.measurement
    if (measurement ==
        null
    ) {
        return item.hierarchy?.let { openBuildHierarchyItem(project, item.project.workspace, it) } != null
    }
    openBuildMeasurement(project, adapter, measurement)
    return true
}
