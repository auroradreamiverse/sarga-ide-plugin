package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationWorkspaceSnapshot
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
import java.awt.event.MouseEvent
import java.awt.event.KeyEvent
import java.net.URI
import java.nio.file.Path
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
                if (event.id == MouseEvent.MOUSE_CLICKED && event.clickCount == 2 &&
                    openGallery(getPathForLocation(event.x, event.y)?.lastPathComponent)) return
                super.processMouseEvent(event)
            }

            override fun processKeyEvent(event: KeyEvent) {
                if (event.id == KeyEvent.KEY_PRESSED && event.keyCode == KeyEvent.VK_ENTER &&
                    openGallery(lastSelectedPathComponent)) return
                super.processKeyEvent(event)
            }
        }.apply {
            isRootVisible = false
            showsRootHandles = true
            accessibleContext.accessibleName = "Sarga projects"
        }
    val component = JBScrollPane(tree)
    private val projects = mutableMapOf<URI, DefaultMutableTreeNode>()
    private val loading = mutableMapOf<DefaultMutableTreeNode, Job>()
    private val loaded = mutableSetOf<DefaultMutableTreeNode>()

    init {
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
    }

    private fun refresh(uri: URI) {
        val snapshot = adapter.snapshots().firstOrNull { it.workspace.root == uri }
        val presentation = adapter.presentationSnapshots().firstOrNull { it.workspace.root == uri }
        val previous = projects[uri]
        if (snapshot != null && previous?.selection()?.project == snapshot ||
            snapshot == null && previous?.userObject.let { it is PresentationInventory && it.snapshot == presentation }) return
        val state = TreeState.createOn(tree)
        if (previous != null) {
            val nodes = previous.depthFirstEnumeration()
            while (nodes.hasMoreElements()) {
                val node = nodes.nextElement() as DefaultMutableTreeNode
                loading.remove(node)?.cancel()
                loaded.remove(node)
            }
            model.removeNodeFromParent(previous)
            projects.remove(uri)
        }
        if (snapshot != null) addProject(snapshot)
        else if (presentation != null) addPresentation(presentation)
        state.applyTo(tree)
    }

    private fun addProject(snapshot: ProjectSnapshot) {
        val key = snapshot.workspace.root
        val title = "${snapshot.workspace.id} · ${snapshot.dialect.id}"
        val project = DefaultMutableTreeNode(IntellijInventoryNode(title, snapshot))
        snapshot.presentation?.let { project.add(DefaultMutableTreeNode(PresentationGalleryNode(it.workspace))) }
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
        val position = projects.keys.count { it.toString() < key.toString() }
        projects[key] = project
        model.insertNodeInto(project, root, position)
        tree.expandPath(TreePath(root.path))
    }

    private fun addPresentation(snapshot: PresentationWorkspaceSnapshot) {
        val key = snapshot.workspace.root
        val project = DefaultMutableTreeNode(PresentationInventory(snapshot))
        project.add(DefaultMutableTreeNode(PresentationGalleryNode(snapshot.workspace)))
        val position = projects.keys.count { it.toString() < key.toString() }
        projects[key] = project
        model.insertNodeInto(project, root, position)
        tree.expandPath(TreePath(root.path))
    }

    private fun openGallery(node: Any?): Boolean {
        val selected = (node as? DefaultMutableTreeNode)?.userObject as? PresentationGalleryNode ?: return false
        project.service<IntellijRequests>().action { IntellijPresentationGallery(project).gallery(selected.workspace) }
        return true
    }

    private fun load(node: DefaultMutableTreeNode) {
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

private data class PresentationInventory(val snapshot: PresentationWorkspaceSnapshot) {
    override fun toString(): String = "${Path.of(snapshot.workspace.root).fileName} · Presentation"
}

private data class PresentationGalleryNode(val workspace: WorkspaceRef) {
    override fun toString(): String = "View Storyboards"
}
