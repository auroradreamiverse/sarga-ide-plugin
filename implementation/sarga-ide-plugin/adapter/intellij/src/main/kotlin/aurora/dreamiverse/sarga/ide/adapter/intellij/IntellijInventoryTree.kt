package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationBoardRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationWorkspaceSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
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
) {
    override fun toString(): String = title
}

internal class IntellijInventoryTree(
    private val project: Project,
) : Disposable {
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
                if (event.id == MouseEvent.MOUSE_CLICKED && event.button == MouseEvent.BUTTON1 &&
                    event.clickCount == clickCount && openGallery(node)
                ) {
                    return
                }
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
        }
    private val projectChoices = DefaultComboBoxModel<ProjectChoice>()
    private val picker =
        ComboBox(projectChoices).apply {
            accessibleContext.accessibleName = "Select Sarga Project"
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
                    add(picker, BorderLayout.NORTH)
                    add(commands, BorderLayout.SOUTH)
                },
                BorderLayout.NORTH,
            )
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
        PopupHandler.installPopupMenu(tree, "Sarga.ProjectActions", ActionPlaces.TOOLWINDOW_POPUP)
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
        val key = snapshot.workspace.root
        val title = "${snapshot.workspace.id} · ${snapshot.dialect.id}"
        val project = DefaultMutableTreeNode(IntellijInventoryNode(title, snapshot))
        snapshot.presentation?.let { project.add(outputSection(OutputSection.Storyboards(it.workspace))) }
        project.add(outputSection(OutputSection.Artefacts(snapshot.workspace)))
        val targets = snapshot.targets.groupBy { it.ref.module }
        for (module in (snapshot.declaredModules.keys + targets.keys).sorted()) {
            val moduleNode = DefaultMutableTreeNode(IntellijInventoryNode(module, snapshot, module))
            for (target in targets[module].orEmpty().sortedBy { it.ref.target }) {
                val ref = target.ref
                val targetNode = DefaultMutableTreeNode(IntellijInventoryNode(ref.target, snapshot, module, ref))
                for (section in IntellijInventorySection.entries) {
                    if (section == IntellijInventorySection.STORYBOARDS && snapshot.presentation != null) continue
                    val sectionNode =
                        DefaultMutableTreeNode(IntellijInventoryNode(section.title, snapshot, module, ref, section))
                    sectionNode.add(DefaultMutableTreeNode("Expand to load"))
                    targetNode.add(sectionNode)
                }
                moduleNode.add(targetNode)
            }
            project.add(moduleNode)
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
        boardsAction.isEnabled = selected?.children()?.toList()?.any {
            (it as DefaultMutableTreeNode).userObject is OutputSection.Storyboards
        } == true
        artefactsAction.isEnabled = selected?.selection() != null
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
        val selection = (node as? DefaultMutableTreeNode)?.userObject as? OutputItem ?: return false
        project.service<IntellijRequests>().action {
            when (selection) {
                is OutputItem.Board -> project.service<IntellijPresentationGallery>().openPlayer(selection.ref)
                is OutputItem.Artefact -> project.service<IntellijScopedResults>().openFromInventory(selection.ref)
            }
        }
        return true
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

private sealed class OutputSection(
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
