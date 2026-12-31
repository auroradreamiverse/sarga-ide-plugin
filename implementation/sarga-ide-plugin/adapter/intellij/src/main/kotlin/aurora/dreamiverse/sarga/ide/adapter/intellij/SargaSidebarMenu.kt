package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactProducerSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildHierarchyItem
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildHierarchyKind
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildItemReview
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildItemReviewQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildItemSourceQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildMeasurementBinding
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineGraph
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationBoardRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunItemScope
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetModel
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DataKey
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.project.Project
import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.JBUI
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.URI
import java.nio.file.Path
import javax.swing.BoxLayout
import javax.swing.Icon
import javax.swing.JMenuItem
import javax.swing.JPanel
import javax.swing.JPopupMenu

internal val storyboardRowKey = DataKey.create<PresentationBoardRef>("sarga.storyboard.row")

/** The Sarga tool window uses direct menu actions for the exact selected tree row. */
internal class SargaSidebarMenu : DefaultActionGroup() {
    override fun getActionUpdateThread() = ActionUpdateThread.BGT

    override fun getChildren(event: AnActionEvent?): Array<AnAction> {
        val project = event?.project ?: return AnAction.EMPTY_ARRAY
        val board = event.getData(storyboardRowKey)
        val node = event.getData(inventoryNodeKey)
        return when {
            board != null -> {
                arrayOf(OpenBoard(board))
            }

            node != null -> {
                SidebarEligibility
                    .actionsFor(node, itemTarget(node))
                    .map {
                        ItemAction(project, node, it)
                    }.toTypedArray()
            }

            else -> {
                AnAction.EMPTY_ARRAY
            }
        }
    }

    private class OpenBoard(
        private val board: PresentationBoardRef,
    ) : AnAction("Open", null, AllIcons.Actions.MenuOpen) {
        override fun getActionUpdateThread() = ActionUpdateThread.BGT

        override fun actionPerformed(event: AnActionEvent) {
            val project = event.project ?: return
            project.service<IntellijRequests>().action {
                project.service<IntellijPresentationGallery>().openPlayer(board)
            }
        }
    }

    private class ItemAction(
        private val project: Project,
        private val node: IntellijInventoryNode,
        private val action: SidebarAction,
    ) : AnAction(action.title, null, action.icon) {
        override fun getActionUpdateThread() = ActionUpdateThread.BGT

        override fun update(event: AnActionEvent) {
            val problem = SidebarEligibility.problem(node, itemTarget(node), action)
            event.presentation.description = problem
            event.presentation.isEnabled =
                problem == null &&
                project.service<IntellijAdapter>().snapshots().any { it.workspace == node.project.workspace }
        }

        override fun actionPerformed(event: AnActionEvent) {
            project.service<IntellijRequests>().action { IntellijSidebarActions(project).perform(node, action) }
        }
    }
}

private enum class SidebarAction(
    val title: String,
    val icon: Icon,
    val capability: String? = null,
) {
    OPEN("Open", AllIcons.Actions.MenuOpen),
    SOURCE("Open Source", AllIcons.FileTypes.Any_type),
    BUILD("Build", AllIcons.Actions.BuildLoadChanges, "build.actions.list"),
    RUN("Run", AllIcons.Actions.Execute, "run.plan"),
    DEBUG("Debug", AllIcons.Actions.StartDebugger, "debug.launch"),
    RUN_GAME("Run Game", AllIcons.Actions.Execute, "run.plan"),
    DEBUG_GAME("Debug Game", AllIcons.Actions.StartDebugger, "debug.launch"),
    ARTEFACTS("View Artefacts", AllIcons.Nodes.Artifact, "receipts.list"),
    TESTS("Run Tests", AllIcons.RunConfigurations.TestState.Run, "tests.discover"),
}

private object SidebarEligibility {
    fun problem(
        node: IntellijInventoryNode,
        target: TargetModel?,
        action: SidebarAction,
    ): String? {
        if (action == SidebarAction.DEBUG ||
            action == SidebarAction.DEBUG_GAME
        ) {
            return debugProblem(node, target, action)
        }
        val authoredBuild = action == SidebarAction.BUILD && node.hierarchy != null
        val fallback = action in setOf(SidebarAction.BUILD, SidebarAction.TESTS) && target?.exposes("gradle") == true
        return action.capability?.takeUnless { authoredBuild || fallback }?.let {
            target
                ?.capabilities
                ?.unavailable
                ?.get(it)
                ?.message
        }
    }

    fun debugProblem(
        node: IntellijInventoryNode,
        target: TargetModel?,
        action: SidebarAction,
        reviewed: List<BuildMeasurementBinding>? = null,
    ): String? {
        val branch = node.hierarchy
        val bindings = reviewed ?: node.runMeasurements ?: listOfNotNull(node.measurement?.binding)
        return when {
            branch?.placement != null -> {
                "The installed Sarga SDK exposes no debugger launch for this pipeline step."
            }

            branch?.item?.kind == BuildHierarchyKind.PIPELINE -> {
                "The installed Sarga SDK exposes no debugger launch for this pipeline."
            }

            action == SidebarAction.DEBUG && bindings.any { !isDeclaredMeasurement(it) } -> {
                "This Sarga action does not admit a measurement override."
            }

            target?.capabilities?.available?.contains("debug.launch") == true -> {
                null
            }

            else -> {
                target
                    ?.capabilities
                    ?.unavailable
                    ?.get("debug.launch")
                    ?.message
                    ?: "Sarga does not advertise an interactive debugger for this target."
            }
        }
    }

    fun actionsFor(
        node: IntellijInventoryNode,
        target: TargetModel?,
    ): List<SidebarAction> {
        val entry = node.entry?.selection
        val game = target?.gameTarget != null && node.entry == null && node.section == null
        return when {
            entry is IntellijInventorySelection.Test -> {
                listOf(SidebarAction.TESTS)
            }

            entry is IntellijInventorySelection.GameEntry || game -> {
                gameActions(
                    entry as? IntellijInventorySelection.GameEntry,
                    target,
                )
            }

            node.hierarchy != null || node.measurement != null -> {
                buildItemActions(node, target)
            }

            else -> {
                testScope(node, target)
            }
        }
    }

    private fun gameActions(
        entry: IntellijInventorySelection.GameEntry?,
        target: TargetModel?,
    ): List<SidebarAction> {
        val launchable = entry?.actions?.isNotEmpty() ?: (target?.gameTarget?.target?.role != "content")
        val owner = entry == null && target != null
        return listOfNotNull(
            SidebarAction.OPEN,
            SidebarAction.SOURCE.takeIf { owner },
            SidebarAction.BUILD.takeIf { owner },
            SidebarAction.RUN_GAME.takeIf { launchable && target.exposes("run.plan") },
            SidebarAction.DEBUG_GAME.takeIf {
                launchable &&
                    (target.exposes("run.plan") || target.exposes("debug.launch"))
            },
            SidebarAction.ARTEFACTS.takeIf { target.exposes("receipts.list") },
            SidebarAction.TESTS.takeIf { owner && target.exposes("tests.discover") },
        )
    }

    private fun buildItemActions(
        node: IntellijInventoryNode,
        target: TargetModel?,
    ): List<SidebarAction> {
        val item = node.hierarchy?.item
        val pipeline = item?.kind == BuildHierarchyKind.PIPELINE
        val scopedPipeline = pipeline && itemBuildTarget(node, target) != null
        val source = node.measurement != null || item?.source != null || item?.sourceType != null
        val build = itemBuildTarget(node, target) != null
        val run = scopedPipeline || target.exposes("run.plan")
        return listOfNotNull(
            SidebarAction.OPEN,
            SidebarAction.SOURCE.takeIf { source },
            SidebarAction.BUILD.takeIf { build },
            SidebarAction.RUN.takeIf { run },
            SidebarAction.DEBUG.takeIf { run || target.exposes("debug.launch") },
            SidebarAction.ARTEFACTS.takeIf { scopedPipeline || target.exposes("receipts.list") },
        )
    }

    private fun testScope(
        node: IntellijInventoryNode,
        target: TargetModel?,
    ): List<SidebarAction> {
        val eligible =
            if (node.target != null) {
                target.exposes("tests.discover") || target?.kind == "TEST"
            } else {
                node.project.targets.any { model ->
                    (node.module == null || model.ref.module == node.module) &&
                        ("tests.discover" in model.capabilities.available || model.kind == "TEST")
                }
            }
        return if (eligible && node.entry == null) listOf(SidebarAction.TESTS) else emptyList()
    }

    private fun TargetModel?.exposes(capability: String): Boolean =
        this?.capabilities?.let { capability in it.available || capability in it.unavailable } == true
}

private class IntellijSidebarActions(
    private val project: Project,
) {
    private val requests = project.service<IntellijRequests>()
    private val adapter = project.service<IntellijAdapter>()

    suspend fun perform(
        node: IntellijInventoryNode,
        action: SidebarAction,
    ) {
        check(
            adapter.snapshots().any { it.workspace == node.project.workspace },
        ) { "Select the current Sarga project." }
        val owner = itemTarget(node)
        val target =
            if (action in
                setOf(SidebarAction.BUILD, SidebarAction.RUN, SidebarAction.DEBUG, SidebarAction.ARTEFACTS)
            ) {
                itemBuildTarget(node, owner)
            } else {
                owner
            }
        val entry = node.entry?.selection as? IntellijInventorySelection.GameEntry
        if (action == SidebarAction.TESTS) {
            val test = node.entry?.selection as? IntellijInventorySelection.Test
            val id =
                when (test?.suite) {
                    true -> "test.run-suite"
                    false -> "test.run-case"
                    null -> "test.run"
                }
            project.service<IntellijMenuContext>().invoke(IntellijActionAnchor(null, node, node.project.workspace), id)
            return
        }
        when (action) {
            SidebarAction.OPEN -> {
                open(node, target)
            }

            SidebarAction.SOURCE -> {
                openSource(node, target)
            }

            else -> {
                checkNotNull(target) { "The selected build item has no exact owning target." }
                SidebarEligibility.problem(node, target, action)?.let { error(it) }
                if (entry != null || (target.gameTarget != null && node.hierarchy == null)) {
                    game(node, target, entry, action)
                } else {
                    execute(node, target, action)
                }
            }
        }
    }

    private suspend fun open(
        node: IntellijInventoryNode,
        target: TargetModel?,
    ) {
        val workspace = node.project.workspace
        val entry = node.entry?.selection as? IntellijInventorySelection.GameEntry
        if (entry != null) {
            withContext(Dispatchers.EDT) { showEntry(entry) }
            return
        }
        node.measurement?.let {
            openBuildMeasurement(project, adapter, it)
            return
        }
        val branch =
            node.hierarchy ?: target?.gameTarget?.let {
                val hierarchy = requests.read { server -> server.buildHierarchy(workspace) }
                val model =
                    hierarchy.items.singleOrNull { item ->
                        item.kind == BuildHierarchyKind.GAME_TARGET &&
                            item.selector == it.target.targetId
                    }
                model?.let { item -> IntellijBuildBranch(item, hierarchy.items.associateBy { value -> value.id }) }
            }
        if (branch != null) withContext(Dispatchers.EDT) { openBuildHierarchyItem(project, workspace, branch) }
    }

    private fun showEntry(entry: IntellijInventorySelection.GameEntry) {
        val title = entry.id.substringAfterLast(':')
        val panel =
            JPanel().apply {
                layout = BoxLayout(this, BoxLayout.Y_AXIS)
                border = JBUI.Borders.empty(16)
                add(JBLabel(entry.id))
                entry.actions.forEach { action ->
                    add(
                        moduleField(
                            action.variant,
                            JBLabel(
                                listOf(action.native?.role, action.platform, action.architecture)
                                    .filterNotNull()
                                    .joinToString(" · "),
                            ),
                        ),
                    )
                }
            }
        FileEditorManager.getInstance(project).openFile(SargaEditorFile(title, panel, null), true)
    }

    private suspend fun openSource(
        node: IntellijInventoryNode,
        target: TargetModel?,
    ) {
        val source = source(node, target, includeMeasurement = true)
        project.service<IntellijSourceActions>().revealAuthoredSource(Path.of(source.uri), source)
    }

    private suspend fun source(
        node: IntellijInventoryNode,
        target: TargetModel?,
        includeMeasurement: Boolean,
    ) = requests.read {
        val measurement = node.measurement?.takeIf { includeMeasurement }
        val game = target?.takeIf { it.gameTarget != null && node.hierarchy == null }
        it.buildItemSource(
            BuildItemSourceQuery(
                node.project.workspace,
                node.hierarchy?.item?.id,
                measurement?.query,
                measurement?.binding?.variant,
                game?.ref,
            ),
        )
    }

    private suspend fun game(
        node: IntellijInventoryNode,
        target: TargetModel,
        entry: IntellijInventorySelection.GameEntry?,
        action: SidebarAction,
    ) {
        if (action == SidebarAction.BUILD) {
            openGameBuildView(project, target.ref, target.gameTarget?.target?.targetId ?: target.ref.target, entry?.id)
            return
        }
        if (action == SidebarAction.ARTEFACTS) {
            val label = entry?.id ?: target.gameTarget?.target?.targetId ?: target.ref.target
            project.service<IntellijScopedResults>().scoped(
                "Artefacts for $label",
                ArtefactQuery(target.ref, null, null, null, selection = ArtefactProducerSelection(entryId = entry?.id)),
            )
            return
        }
        val actionId =
            when (action) {
                SidebarAction.RUN_GAME -> "game.run"
                SidebarAction.DEBUG_GAME -> "game.debug"
                SidebarAction.TESTS -> "test.run"
                else -> error("The selected game action has no SDK workflow.")
            }
        val checkEntry: ((IntellijActionCandidate) -> Boolean)? =
            entry?.let {
                { candidate ->
                    candidate.entryId == it.id &&
                        it.actions.any { build ->
                            candidate.buildAction?.id == build.id && candidate.buildAction.variant == build.variant &&
                                candidate.buildAction.inputRevision == build.inputRevision
                        }
                }
            }
        val anchor =
            IntellijActionAnchor(
                null,
                node,
                target.ref.workspace,
                sidebarSubject = IntellijActionSubject(target = target.ref),
            )
        project.service<IntellijMenuContext>().invoke(anchor, actionId, checkEntry)
    }

    private suspend fun execute(
        node: IntellijInventoryNode,
        target: TargetModel,
        action: SidebarAction,
    ) {
        val buildItem = node.hierarchy?.item
        val workspace = target.ref.workspace
        val stage = node.hierarchy?.placement
        if (action == SidebarAction.ARTEFACTS) {
            val item = checkNotNull(buildItem) { "Select a current registered build item." }
            openProducerArtefacts(project, target.ref, item, stage)
        } else if (action == SidebarAction.BUILD) {
            val hierarchy = checkNotNull(node.hierarchy) { "Select a current registered build item." }
            val bindings =
                node.runMeasurements
                    ?: hierarchy.item.measurementInputs.mapNotNull { hierarchy.measurement(workspace, it).binding }
            IntellijBuildItemFlow(project).open(BuildItemReviewQuery(target.ref, hierarchy.item.id, bindings))
        } else if (action in setOf(SidebarAction.RUN, SidebarAction.DEBUG) && buildItem != null) {
            val hierarchy = checkNotNull(node.hierarchy)
            val bindings =
                node.runMeasurements
                    ?: buildItem.measurementInputs.mapNotNull { hierarchy.measurement(workspace, it).binding }
            val scope = if (stage == null) RunItemScope() else RunItemScope(stage.pipeline.id, stage.stage.id)
            val query = BuildItemReviewQuery(target.ref, buildItem.id, bindings, scope)
            openAuthoredRunReview(
                project,
                query,
                stageMenu = { id, review -> stageMenu(node, id, review) },
                actions =
                    IntellijAuthoredRunActions(
                        build = { review ->
                            IntellijBuildItemFlow(
                                project,
                            ).open(BuildItemReviewQuery(review.query.target, review.item.id, review.measurements))
                        },
                        debug = { review, report -> debugAuthored(node, review, report) },
                        stop = project.service<IntellijRunDebugViews>()::stop,
                        detach = project.service<IntellijRunDebugViews>()::detach,
                        debugProblem = { review ->
                            SidebarEligibility.debugProblem(node, target, SidebarAction.DEBUG, review.measurements)
                        },
                        showDebug = action == SidebarAction.DEBUG,
                    ),
            ) { review, observe ->
                launchAuthored(node, review, observe)
            }
        } else if (buildItem?.kind == BuildHierarchyKind.PIPELINE) {
            pipeline(node, target, buildItem.selector)
        }
    }

    private suspend fun debugAuthored(
        node: IntellijInventoryNode,
        review: BuildItemReview,
        report: IntellijDebuggerObserver,
    ) {
        val authored = review.source
        val target = review.query.target
        check(!authored.contentDigest.isNullOrBlank()) { "Sarga did not verify the authored source revision." }
        val subject = IntellijActionSubject(resource = authored.uri)
        val anchor =
            IntellijActionAnchor(null, node, target.workspace, sidebarSubject = subject, reportDebugger = report)
        project.service<IntellijMenuContext>().invoke(anchor, "source.debug-entry") { candidate ->
            val entry = candidate.sourceEntry
            candidate.target == target && entry != null && entry.selector == review.item.selector &&
                entry.declaration.uri == authored.uri && entry.declaration.contentDigest == authored.contentDigest
        }
    }

    private fun stageMenu(
        origin: IntellijInventoryNode,
        id: String,
        review: BuildItemReview,
    ): JPopupMenu? {
        val stage = origin.hierarchy?.stageNode(id, origin.project) ?: return null
        val selector = stage.hierarchy?.item?.selector
        val node = stage.copy(runMeasurements = review.measurements.filter { it.query.itemSelector == selector })
        val target = itemTarget(node)
        val offered =
            SidebarEligibility.actionsFor(node, target).filter {
                it in setOf(SidebarAction.BUILD, SidebarAction.RUN, SidebarAction.DEBUG, SidebarAction.ARTEFACTS)
            }
        return offered.takeIf { it.isNotEmpty() }?.let { permitted ->
            JPopupMenu().apply {
                for (action in permitted) {
                    add(
                        JMenuItem(action.title, action.icon).apply {
                            val problem = SidebarEligibility.problem(node, target, action)
                            toolTipText = problem
                            isEnabled = problem == null
                            addActionListener {
                                requests.action { perform(node, action) }
                            }
                        },
                    )
                }
            }
        }
    }

    private suspend fun launchAuthored(
        node: IntellijInventoryNode,
        review: BuildItemReview,
        observe: (SargaProgress) -> Unit,
    ) {
        val target = review.query.target
        val placement = review.placement
        val pipeline = placement?.pipeline ?: review.item.takeIf { it.kind == BuildHierarchyKind.PIPELINE }
        if (pipeline == null) {
            val subject = IntellijActionSubject(resource = review.source.uri)
            val anchor = IntellijActionAnchor(null, node, target.workspace, sidebarSubject = subject)
            project.service<IntellijMenuContext>().invoke(anchor, "source.run-declared-operation") {
                val entry = it.sourceEntry
                entry != null && entry.selector == review.item.selector && entry.declaration.uri == review.source.uri
            }
        } else {
            val registration = checkNotNull(IntellijProjectInventory(requests).pipeline(target, pipeline.selector))
            val ref = checkNotNull(registration.ref)
            val origin = placement?.source ?: review.source
            check(ref.identity == origin.contentDigest && ref.uri == origin.uri) {
                "The authored pipeline changed. Review it again."
            }
            val request = PipelineRequest(target, ref, placement?.stage?.id, emptyList(), null, null, registration)
            if (placement != null) {
                runReviewedPipelineStage(request.copy(itemReview = review), requests, observe)
            } else {
                val workflow = IntellijWorkflowSelection(pipeline = IntellijPipelineSelection(request, null))
                val subject = IntellijActionSubject(workflow = workflow)
                val anchor = IntellijActionAnchor(null, node, target.workspace, sidebarSubject = subject)
                project.service<IntellijMenuContext>().invoke(anchor, "pipeline.run")
            }
        }
    }

    private suspend fun pipeline(
        node: IntellijInventoryNode,
        target: TargetModel,
        selector: String,
    ) {
        val reader = IntellijProjectInventory(requests)
        val registration = checkNotNull(reader.pipeline(target.ref, selector))
        val source = checkNotNull(registration.ref)
        val request = PipelineRequest(target.ref, source, null, emptyList(), null, null, registration)
        val subject =
            IntellijActionSubject(workflow = IntellijWorkflowSelection(pipeline = IntellijPipelineSelection(request)))
        val anchor = IntellijActionAnchor(null, node, target.ref.workspace, sidebarSubject = subject)
        project.service<IntellijMenuContext>().invoke(anchor, "pipeline.run")
    }
}

private suspend fun openProducerArtefacts(
    project: Project,
    target: TargetRef,
    item: BuildHierarchyItem,
    stage: IntellijBuildPlacement?,
) {
    val requests = project.service<IntellijRequests>()
    val pipeline = stage?.pipeline ?: item.takeIf { it.kind == BuildHierarchyKind.PIPELINE }
    val result = project.service<IntellijScopedResults>()
    if (pipeline != null) {
        val registration = IntellijProjectInventory(requests).pipeline(target, pipeline.selector)
        check(registration?.ref != null) { "The selected pipeline has no current Sarga registration." }
        val query =
            ArtefactQuery(
                target,
                null,
                null,
                null,
                stageId = stage?.stage?.id,
                selection = ArtefactProducerSelection(pipelineRef = registration.id),
            )
        result.scoped("Artefacts for ${stage?.stage?.id ?: registration.name}", query)
    } else {
        val authored = requests.read { it.buildItemSource(BuildItemSourceQuery(target.workspace, item.id)) }
        val query =
            ArtefactQuery(
                target,
                null,
                null,
                null,
                source = authored,
                selection = ArtefactProducerSelection(sourceSelector = item.selector),
            )
        result.scoped("Artefacts for ${item.selector.substringAfterLast(':')}", query)
    }
}

private fun itemTarget(node: IntellijInventoryNode): TargetModel? {
    val project = node.project
    val target = node.target
    if (target != null) return project.targets.singleOrNull { it.ref == target }
    val source =
        node.hierarchy
            ?.item
            ?.source
            ?.let(Path::of)
    val owner =
        source?.let { path ->
            project.declaredModules.entries
                .filter { (_, directory) -> path.startsWith(Path.of(directory)) }
                .maxByOrNull { (_, directory) -> Path.of(directory).nameCount }
                ?.key
        }
    return project.targets.singleOrNull { it.ref.module == owner }
}

private fun itemBuildTarget(
    node: IntellijInventoryNode,
    owner: TargetModel?,
): TargetModel? =
    owner ?: node.hierarchy
        ?.item
        ?.libraryTargets
        .orEmpty()
        .firstNotNullOfOrNull { id ->
            node.project.targets.find { model ->
                val ref = model.ref
                id == if (ref.target.startsWith(':')) ref.target else "${ref.module.trimEnd(':')}:${ref.target}"
            }
        }

private fun isDeclaredMeasurement(binding: BuildMeasurementBinding): Boolean =
    Path.of(binding.variant) == Path.of(binding.query.workspace.root).resolve(binding.query.input)
