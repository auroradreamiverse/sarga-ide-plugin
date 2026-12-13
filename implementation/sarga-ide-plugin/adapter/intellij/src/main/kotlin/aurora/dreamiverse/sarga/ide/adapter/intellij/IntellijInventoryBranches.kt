package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import com.intellij.icons.AllIcons
import javax.swing.Icon
import javax.swing.tree.DefaultMutableTreeNode

/** Projects a discovered workspace into the categories shown by the native tree. */
internal class IntellijInventoryBranches {
    fun project(snapshot: ProjectSnapshot): DefaultMutableTreeNode {
        val title = "${snapshot.workspace.id} · ${snapshot.dialect.id}"
        val project = DefaultMutableTreeNode(IntellijInventoryNode(title, snapshot))
        val storyboards =
            snapshot.presentation?.let { outputSection(OutputSection.Storyboards(it.workspace)) }
                ?: inventoryGroup("Storyboards", AllIcons.Actions.Preview)
        val components = inventoryGroup("Components", AllIcons.Nodes.Class)
        val assemblies = inventoryGroup("Assemblies", AllIcons.Nodes.PpLib)
        val pipelines = inventoryGroup("Pipelines", AllIcons.FileTypes.Diagram)
        val artefacts = outputSection(OutputSection.Artefacts(snapshot.workspace))
        val modules = inventoryGroup("Modules", AllIcons.Nodes.Module)
        val branches = mutableMapOf<Pair<DefaultMutableTreeNode, String>, DefaultMutableTreeNode>()
        val targets = snapshot.targets.groupBy { it.ref.module }
        for (module in (snapshot.declaredModules.keys + targets.keys).sorted()) {
            val parts = module.split(':').filter(String::isNotEmpty)
            val category =
                when (parts.firstOrNull()) {
                    "components" -> components
                    "assemblies" -> assemblies
                    else -> modules
                }
            val path = if (category === modules) parts else parts.drop(1)
            val moduleNode =
                moduleBranch(category, branches, path.ifEmpty { listOf(parts.lastOrNull() ?: "Root module") }) {
                    IntellijInventoryNode(it, snapshot, module)
                }
            for (target in targets[module].orEmpty().sortedBy { it.ref.target }) {
                val ref = target.ref
                val label = ref.target.substringAfterLast(':')
                val targetNode = DefaultMutableTreeNode(IntellijInventoryNode(label, snapshot, module, ref))
                for (kind in targetSections) {
                    targetNode.add(inventorySection(snapshot, ref, kind, kind.title))
                }
                moduleNode.add(targetNode)
                val pipelineOwner = moduleBranch(pipelines, branches, parts)
                pipelineOwner.add(inventorySection(snapshot, ref, IntellijInventorySection.PIPELINES, label))
                if (snapshot.presentation == null) {
                    val boardOwner = moduleBranch(storyboards, branches, parts)
                    boardOwner.add(inventorySection(snapshot, ref, IntellijInventorySection.STORYBOARDS, label))
                }
            }
        }
        listOf(storyboards, components, assemblies, pipelines, artefacts, modules).forEach { group ->
            if (group.childCount == 0) group.add(DefaultMutableTreeNode("No items"))
            project.add(group)
        }
        return project
    }

    private fun inventoryGroup(
        title: String,
        icon: Icon,
    ) = DefaultMutableTreeNode(InventoryGroup(title, icon))

    private fun moduleBranch(
        root: DefaultMutableTreeNode,
        branches: MutableMap<Pair<DefaultMutableTreeNode, String>, DefaultMutableTreeNode>,
        path: List<String>,
        declared: ((String) -> IntellijInventoryNode)? = null,
    ): DefaultMutableTreeNode {
        var parent = root
        for ((index, label) in path.withIndex()) {
            val owner = parent
            parent =
                branches.getOrPut(owner to label) {
                    val module = declared?.takeIf { index == path.lastIndex }?.invoke(label)
                    (
                        module?.let(
                            ::DefaultMutableTreeNode,
                        ) ?: inventoryGroup(label, AllIcons.Nodes.Folder)
                    ).also(owner::add)
                }
        }
        return parent
    }

    private fun inventorySection(
        snapshot: ProjectSnapshot,
        target: TargetRef,
        section: IntellijInventorySection,
        title: String,
    ) = DefaultMutableTreeNode(IntellijInventoryNode(title, snapshot, target.module, target, section)).apply {
        add(DefaultMutableTreeNode("Loading…"))
    }

    fun outputSection(section: OutputSection) =
        DefaultMutableTreeNode(section).apply {
            add(DefaultMutableTreeNode("Expand to load"))
        }

    private companion object {
        val targetSections =
            listOf(
                IntellijInventorySection.ASSETS,
                IntellijInventorySection.RESULTS,
                IntellijInventorySection.TESTS,
                IntellijInventorySection.RUNS,
            )
    }
}

internal data class InventoryGroup(
    val title: String,
    val icon: Icon,
) {
    override fun toString(): String = title
}
