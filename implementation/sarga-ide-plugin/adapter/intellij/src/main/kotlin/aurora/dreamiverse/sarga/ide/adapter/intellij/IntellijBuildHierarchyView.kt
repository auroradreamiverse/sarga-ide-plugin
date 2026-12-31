package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildHierarchyItem
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildHierarchyKind
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildHierarchyStage
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildMeasurementQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import com.intellij.openapi.components.service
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
    private val measurements: MutableMap<BuildMeasurementQuery, IntellijMeasurementSelection> = mutableMapOf(),
) {
    val title: String get() = placement?.stage?.id ?: item.label()

    fun children(parent: IntellijInventoryNode): List<DefaultMutableTreeNode> =
        item.measurementInputs.map { input ->
            DefaultMutableTreeNode(
                parent.copy(
                    title = measurementName(input),
                    measurement = measurement(parent.project.workspace, input),
                ),
            )
        } + visibleChildren().map { it.treeNode(parent.project) }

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
            if (item.measurementInputs.isNotEmpty() || visibleChildren().isNotEmpty()) {
                add(DefaultMutableTreeNode("Expand to load"))
            }
        }
    }

    fun related(id: String): IntellijBuildBranch =
        IntellijBuildBranch(items.getValue(id), items, measurements = measurements)

    fun stageNode(
        id: String,
        project: ProjectSnapshot,
    ): IntellijInventoryNode? {
        val pipeline = item.takeIf { it.kind == BuildHierarchyKind.PIPELINE } ?: placement?.pipeline ?: return null
        val stage = pipeline.stages.singleOrNull { it.id == id }
        val producer = stage?.itemId?.let(items::get)
        return if (stage == null || producer == null) {
            null
        } else {
            IntellijBuildBranch(
                producer,
                items,
                placement = IntellijBuildPlacement(pipeline, stage),
                measurements = measurements,
            ).treeNode(project).userObject as? IntellijInventoryNode
        }
    }

    fun measurement(
        workspace: WorkspaceRef,
        input: String,
    ): IntellijMeasurementSelection {
        val query = BuildMeasurementQuery(workspace, item.selector, input)
        return measurements.getOrPut(query) { IntellijMeasurementSelection(query) }
    }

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
                        measurements,
                    )
                }
            }
        val unplaced =
            item.uses.filterNot(represented::contains).mapNotNull { id ->
                available(id)?.let { IntellijBuildBranch(it, items, ancestors + it.id, measurements = measurements) }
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
    workspace: WorkspaceRef,
    branch: IntellijBuildBranch,
) {
    val manager = FileEditorManager.getInstance(project)
    val existing =
        manager.openFiles.filterIsInstance<SargaEditorFile>().firstOrNull {
            it.view is IntellijBuildHierarchyView
        }
    val adapter = project.service<IntellijAdapter>()
    val openMeasurement = { selection: IntellijMeasurementSelection ->
        openBuildMeasurement(project, adapter, selection)
    }
    if (existing != null) {
        (existing.view as IntellijBuildHierarchyView).show(workspace, branch)
        manager.openFile(existing, true)
    } else {
        val view = IntellijBuildHierarchyView(workspace, branch, openMeasurement)
        manager.openFile(SargaEditorFile(branch.title, view, null), true)
    }
}

internal class IntellijBuildHierarchyView(
    workspace: WorkspaceRef,
    initial: IntellijBuildBranch,
    private val openMeasurement: (IntellijMeasurementSelection) -> Unit,
) : JPanel(BorderLayout()) {
    init {
        show(workspace, initial)
    }

    fun show(
        workspace: WorkspaceRef,
        branch: IntellijBuildBranch,
    ) {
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
                        add(relationships("Uses", workspace, branch, item.uses))
                        add(relationships("Used by", workspace, branch, item.usedBy))
                    },
                )
                if (item.measurementInputs.isNotEmpty()) {
                    add(
                        group("Measurements").apply {
                            for (input in item.measurementInputs) {
                                add(
                                    ActionLink(
                                        measurementName(input),
                                    ) { openMeasurement(branch.measurement(workspace, input)) },
                                )
                            }
                        },
                    )
                }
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
        workspace: WorkspaceRef,
        branch: IntellijBuildBranch,
        ids: List<String>,
    ): JPanel =
        group(title).apply {
            for (id in ids) {
                val related = branch.related(id)
                add(
                    moduleField(
                        related.item.kind.label(),
                        ActionLink(related.item.label()) { show(workspace, related) },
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

private fun measurementName(input: String): String = input.substringBeforeLast('/').substringAfterLast('/')
