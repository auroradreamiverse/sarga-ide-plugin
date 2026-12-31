package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildHierarchyItem
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildHierarchyKind
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildHierarchyStage
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectSnapshot
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.project.Project
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.util.ui.JBUI
import java.awt.BorderLayout
import java.awt.GridLayout
import javax.swing.BoxLayout
import javax.swing.JPanel
import javax.swing.tree.DefaultMutableTreeNode

internal class IntellijBuildBranch(
    val item: BuildHierarchyItem,
    private val items: Map<String, BuildHierarchyItem>,
    private val ancestors: Set<String> = setOf(item.id),
    internal val placement: IntellijBuildPlacement? = null,
) {
    val title: String get() = placement?.stage?.id ?: item.label()

    fun children(project: ProjectSnapshot): List<DefaultMutableTreeNode> =
        visibleChildren().map { it.treeNode(project) }

    fun treeNode(project: ProjectSnapshot): DefaultMutableTreeNode {
        val target =
            project.targets
                .firstOrNull {
                    val ref = it.ref
                    (if (ref.target.startsWith(':')) ref.target else "${ref.module.trimEnd(':')}:${ref.target}") ==
                        item.targetId
                }?.ref
        return DefaultMutableTreeNode(
            IntellijInventoryNode(title, project, target?.module, target, hierarchy = this),
        ).apply {
            if (visibleChildren().isNotEmpty()) add(DefaultMutableTreeNode("Expand to load"))
        }
    }

    fun related(id: String): IntellijBuildBranch = IntellijBuildBranch(items.getValue(id), items)

    private fun visibleChildren(): List<IntellijBuildBranch> {
        val pipeline = if (item.kind == BuildHierarchyKind.PIPELINE) item else placement?.pipeline
        val steps = pipeline?.stages.orEmpty()
        val producerSteps = steps.flatMap(BuildHierarchyStage::dependencies).toSet()
        val placements =
            steps.filter { stage ->
                if (pipeline ==
                    item
                ) {
                    stage.id !in producerSteps
                } else {
                    stage.id in placement?.stage?.dependencies.orEmpty()
                }
            }
        val represented = (if (pipeline == item) steps else placements).map(BuildHierarchyStage::itemId).toSet()
        val located =
            placements.mapNotNull { stage ->
                available(stage.itemId)?.let {
                    IntellijBuildBranch(
                        it,
                        items,
                        ancestors + it.id,
                        IntellijBuildPlacement(checkNotNull(pipeline), stage),
                    )
                }
            }
        val unplaced =
            item.uses.filterNot(represented::contains).mapNotNull { id ->
                available(id)?.let { IntellijBuildBranch(it, items, ancestors + it.id) }
            }
        return located + unplaced
    }

    private fun available(id: String): BuildHierarchyItem? = items[id]?.takeUnless { id in ancestors }
}

internal data class IntellijBuildPlacement(
    val pipeline: BuildHierarchyItem,
    val stage: BuildHierarchyStage,
)

internal fun openBuildHierarchyItem(
    project: Project,
    branch: IntellijBuildBranch,
) {
    val manager = FileEditorManager.getInstance(project)
    val existing =
        manager.openFiles.filterIsInstance<SargaEditorFile>().firstOrNull {
            it.view is IntellijBuildHierarchyView
        }
    if (existing != null) {
        (existing.view as IntellijBuildHierarchyView).show(branch)
        manager.openFile(existing, true)
    } else {
        manager.openFile(SargaEditorFile(branch.title, IntellijBuildHierarchyView(branch), null), true)
    }
}

internal class IntellijBuildHierarchyView(
    initial: IntellijBuildBranch,
) : JPanel(BorderLayout()) {
    init {
        show(initial)
    }

    fun show(branch: IntellijBuildBranch) {
        removeAll()
        val item = branch.item
        val body =
            JPanel().apply {
                layout = BoxLayout(this, BoxLayout.Y_AXIS)
                border = JBUI.Borders.empty(18)
                add(JBLabel(item.kind.label()))
                add(JBLabel(branch.title).apply { font = JBUI.Fonts.label().deriveFont(22f) })
                add(
                    JPanel(GridLayout(1, 2, JBUI.scale(12), 0)).apply {
                        add(relationships("Uses", branch, item.uses))
                        add(relationships("Used by", branch, item.usedBy))
                    },
                )
                add(
                    group("Declaration").apply {
                        add(moduleField("Selector", JBLabel(item.selector)))
                        item.targetId?.let { add(moduleField("Owning target", JBLabel(it))) }
                        (item.sourceType ?: item.source?.path)?.let { add(moduleField("Source", JBLabel(it))) }
                        if (item.outputs.isNotEmpty()) add(moduleField("Outputs", JBLabel(item.outputs.joinToString())))
                    },
                )
            }
        add(JBScrollPane(JPanel(BorderLayout()).apply { add(body, BorderLayout.NORTH) }), BorderLayout.CENTER)
        revalidate()
        repaint()
    }

    private fun relationships(
        title: String,
        branch: IntellijBuildBranch,
        ids: List<String>,
    ): JPanel =
        group(title).apply {
            for (id in ids) {
                val related = branch.related(id)
                add(
                    moduleField(
                        related.item.kind.label(),
                        ActionLink(related.item.label()) { show(related) },
                    ),
                )
            }
            if (ids.isEmpty()) add(JBLabel("None declared"))
        }

    private fun group(title: String): JPanel =
        JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            border = JBUI.Borders.empty(GROUP_PADDING)
            add(JBLabel(title).apply { font = JBUI.Fonts.label().asBold() })
        }
}

private fun BuildHierarchyItem.label() = selector.substringAfterLast(':')

private fun BuildHierarchyKind.label() =
    if (this ==
        BuildHierarchyKind.GAME_TARGET
    ) {
        "Game target"
    } else {
        name.lowercase().replaceFirstChar(Char::titlecaseChar)
    }

private const val GROUP_PADDING = 12
