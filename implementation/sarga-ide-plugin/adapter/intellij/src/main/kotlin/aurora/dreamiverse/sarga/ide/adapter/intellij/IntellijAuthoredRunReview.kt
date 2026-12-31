package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.AuthoredRunOutcome
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.AuthoredRunRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildHierarchyKind
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildItemReview
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildItemReviewQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildMeasurementSet
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineGraph
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SharedRunGraph
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Uri
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.awt.BorderLayout
import javax.swing.BoxLayout
import javax.swing.JButton
import javax.swing.JMenuItem
import javax.swing.JPanel
import javax.swing.JPopupMenu

private enum class AuthoredAction { BUILD, RUN, DEBUG }

internal suspend fun openAuthoredRunReview(
    project: Project,
    query: BuildItemReviewQuery,
    stageMenu: ((String, BuildItemReview) -> JPopupMenu?)? = null,
    actions: IntellijAuthoredRunActions? = null,
    run: suspend (BuildItemReview, (SargaProgress) -> Unit) -> Unit,
) {
    val requests = project.service<IntellijRequests>()
    val review = requests.read { it.reviewRunItem(query) }
    val choices = review.measurements.map { binding -> requests.read { it.measurements(binding.query) } }
    withContext(Dispatchers.EDT) {
        val view =
            IntellijAuthoredRunReview(
                requests,
                review,
                choices,
                IntellijRunProgressView(project, interactiveLogs = true),
                stageMenu,
                actions,
            ) { current, scope, observe ->
                if (current.publicRun) {
                    startAuthoredRun(requests, current, scope, observe)
                } else {
                    run(current, observe)
                    null
                }
            }
        FileEditorManager.getInstance(project).openFile(SargaEditorFile("Sarga Run", JBScrollPane(view), view), true)
    }
}

private suspend fun startAuthoredRun(
    requests: IntellijRequests,
    review: BuildItemReview,
    scope: Uri?,
    observe: (SargaProgress) -> Unit,
): AuthoredRunOutcome? {
    val target = review.query.target
    val action = "run.authored"
    val draft = AuthoredRunRequest(review, ActionGrant(target.workspace, action, false, "", ""), scope)
    val grant =
        requests.review(
            target.workspace,
            action,
            draft.approvalFingerprint,
            "Run the selected Sarga item?\n${review.item.selector}\n${review.source.uri}\n${cacheSummary(scope)}",
        ) ?: return null
    return requests.run(
        "Running the selected Sarga item",
        draft.copy(grant = grant),
        observe,
        SargaWorkflowServer::runAuthored,
    )
}

private class IntellijAuthoredRunReview(
    private val requests: IntellijRequests,
    original: BuildItemReview,
    initialChoices: List<BuildMeasurementSet>,
    private val progress: IntellijRunProgressView,
    stageMenu: ((String, BuildItemReview) -> JPopupMenu?)?,
    private val actions: IntellijAuthoredRunActions?,
    private val run: suspend (BuildItemReview, Uri?, (SargaProgress) -> Unit) -> AuthoredRunOutcome?,
) : JPanel(BorderLayout()),
    Disposable {
    private var review = original
    private var choices = initialChoices
    private var job: Job? = null
    private var observer: Job? = null
    private var observation: SharedRunGraph? = null
    private var observationVisible = false
    private var observationOwner: Any? = null
    private var message = ""
    private var result: AuthoredRunOutcome? = null
    private var cold = false
    private val summary = JBTextArea().apply { isEditable = false }
    private val fields = JPanel().apply { layout = BoxLayout(this, BoxLayout.Y_AXIS) }
    private val runButton = JButton("Run")
    private val more = JButton("▾")
    private val debugButton = JButton("Debug")
    private val observeButton = JButton("Observe Run")
    private val subjectLabel = JBLabel()
    private val debugger =
        IntellijRunDebugger(requests, actions?.stop, actions?.detach) {
            renderControls(job?.isActive == true, observer != null)
        }

    init {
        progress.stageMenu = stageMenu?.let { actions -> { stage -> actions(stage, review) } }
        add(
            JPanel(BorderLayout()).apply {
                add(subjectLabel, BorderLayout.CENTER)
                add(
                    JPanel().apply {
                        add(observeButton)
                        add(runButton)
                        add(more)
                        add(debugButton)
                    },
                    BorderLayout.EAST,
                )
            },
            BorderLayout.NORTH,
        )
        add(
            JPanel().apply {
                layout = BoxLayout(this, BoxLayout.Y_AXIS)
                add(fields)
                add(progress)
                add(debugger)
                add(summary)
            },
            BorderLayout.CENTER,
        )
        observeButton.addActionListener {
            val current = observer
            if (current == null) attach() else current.cancel()
        }
        runButton.addActionListener {
            if (review.diagnostics.isEmpty()) update(review.query, AuthoredAction.RUN)
        }
        more.accessibleContext.accessibleName = "Run actions"
        more.toolTipText = "Run actions"
        more.addActionListener { actionMenu().show(more, 0, more.height) }
        debugButton.addActionListener { update(review.query, AuthoredAction.DEBUG) }
        render()
    }

    private fun actionMenu(): JPopupMenu =
        JPopupMenu().apply {
            for (action in AuthoredAction.entries) {
                val label = action.name.lowercase().replaceFirstChar(Char::uppercase)
                add(
                    JMenuItem(label).apply {
                        toolTipText =
                            if (action == AuthoredAction.DEBUG) debugProblem() else null
                        isEnabled = toolTipText == null
                        addActionListener { update(review.query, action) }
                    },
                )
            }
        }

    override fun dispose() {
        job?.cancel()
        observer?.cancel()
        observationOwner = null
        debugger.close()
        progress.close()
    }

    private fun render(running: Boolean = false) {
        val placement = review.placement
        subjectLabel.text = placement?.let { "${it.pipeline.selector} › ${it.stage.id}" } ?: review.item.selector
        val observing = observer != null
        renderControls(running, observing)
        fields.removeAll()
        if (review.measurements.isNotEmpty()) fields.add(JBLabel("Measurement inputs"))
        review.measurements.zip(choices).forEachIndexed { index, (binding, set) ->
            val options = ComboBox(set.variants.map { it.label }.toTypedArray())
            options.selectedIndex = set.variants.indexOfFirst { it.binding == binding }
            options.isEnabled = !running && !observing
            options.addActionListener {
                val selected = set.variants.getOrNull(options.selectedIndex)?.binding ?: return@addActionListener
                val inputs = review.measurements.toMutableList().apply { set(index, selected) }
                update(review.query.copy(measurements = inputs))
            }
            fields.add(moduleField("${binding.query.itemSelector} · ${set.title}", options))
            fields.add(JBLabel("${binding.variant} · ${binding.digest.digest}"))
        }
        val choices = listOf(WARM_BUILD_CACHE) + listOfNotNull("Cold · Refresh".takeIf { review.refreshScope != null })
        val cache = ComboBox(choices.toTypedArray())
        cache.selectedIndex = if (cold) 1 else 0
        cache.isEnabled = !running && !observing && review.refreshScope != null
        cache.addActionListener {
            cold = cache.selectedIndex == 1
            render()
        }
        fields.add(moduleField("Cache", cache))
        summary.text = runSummary()
        revalidate()
        repaint()
    }

    private fun debugProblem(current: BuildItemReview = review): String? =
        actions?.debugProblem?.invoke(current)
            ?: "The SDK cannot apply Cold to this debugger build. Choose Warm to review Debug.".takeIf { cold }

    private fun renderControls(
        running: Boolean,
        observing: Boolean,
    ) {
        runButton.isEnabled = !observing && !running && review.diagnostics.isEmpty() && !debugger.acceptingControls
        more.isVisible = actions != null
        more.isEnabled = runButton.isEnabled
        debugButton.isVisible = actions?.showDebug == true
        debugButton.toolTipText = debugProblem()
        debugButton.isEnabled = runButton.isEnabled && debugButton.toolTipText == null
        observeButton.isVisible = review.placement != null || review.item.kind == BuildHierarchyKind.PIPELINE
        observeButton.isEnabled = !running
        observeButton.text = if (observing) "Detach" else "Observe Run"
    }

    private fun runSummary(): String =
        buildList {
            add("Target · ${review.query.target.module} · ${review.query.target.target}")
            add("Source · ${review.source.uri} · ${review.source.contentDigest}")
            review.placement?.let {
                add("Pipeline source · ${it.source.uri} · ${it.source.contentDigest}")
                if (it.stage.dependencies.isNotEmpty()) {
                    add(
                        "Predecessor stages · ${it.stage.dependencies.joinToString()}",
                    )
                }
            }
            add(cacheSummary(review.refreshScope.takeIf { cold }))
            if (review.refreshScope == null) add("This SDK route supports Warm execution.")
            result?.let {
                add(cacheSummary(it.refreshScope))
                addAll(it.outputPaths.map(Uri::toString))
            }
            addAll(review.diagnostics.map { it.description() })
            if (observationVisible) {
                observation?.exit?.let {
                    add(
                        "Observed exit ${it.exitCode} · ${it.elapsedMillis} ms",
                    )
                }
            }
            if (actions?.showDebug == true) debugProblem()?.let(::add)
            if (message.isNotBlank()) add(message)
        }.joinToString("\n")

    private fun attach() {
        if (observer != null || job?.isActive == true) return
        val owner = Any()
        val previous = observation
        val selected = review
        observationOwner = owner
        observer =
            requests.launchOperation {
                try {
                    observeReviewedRun(requests, selected, previous) { next ->
                        ApplicationManager.getApplication().invokeLater {
                            if (observationOwner === owner && observer?.isActive == true) {
                                acceptObservation(next)
                            }
                        }
                    }?.let { latest -> withContext(Dispatchers.EDT) { acceptObservation(latest) } }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: IllegalStateException) {
                    withContext(Dispatchers.EDT) { message = failure.message.orEmpty() }
                } finally {
                    withContext(Dispatchers.EDT + NonCancellable) {
                        observer = null
                        observationOwner = null
                        render()
                    }
                }
            }
        render()
    }

    private fun acceptObservation(next: SharedRunGraph) {
        val previous = observation
        if (next.runId == previous?.runId && next.lastSequence < previous.lastSequence) return
        if (!observationVisible || previous?.runId != next.runId) progress.begin()
        observation = next
        observationVisible = true
        progress.showShared(next)
        render()
    }

    private fun update(
        query: BuildItemReviewQuery,
        action: AuthoredAction? = null,
    ) {
        if (job?.isActive == true || observer != null) return
        message = ""
        render(running = true)
        job =
            requests.launchOperation {
                try {
                    val current = requests.read { it.reviewRunItem(query) }
                    val changed = withContext(Dispatchers.EDT) { review != current }
                    if (changed) {
                        val available =
                            current.measurements.map { binding ->
                                requests.read { it.measurements(binding.query) }
                            }
                        withContext(Dispatchers.EDT) {
                            review = current
                            choices = available
                            cold = cold && current.refreshScope != null
                            if (action != null) message = "The authored inputs changed. Review the current selection."
                        }
                    }
                    if (!changed && current.diagnostics.isEmpty()) {
                        performAction(action, current)
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: IllegalStateException) {
                    withContext(Dispatchers.EDT) { message = failure.message.orEmpty() }
                } finally {
                    withContext(Dispatchers.EDT) { render() }
                }
            }
    }

    private suspend fun performAction(
        action: AuthoredAction?,
        current: BuildItemReview,
    ) {
        when (action) {
            AuthoredAction.BUILD -> {
                actions?.build?.invoke(current)
            }

            AuthoredAction.DEBUG -> {
                withContext(Dispatchers.EDT) { debugProblem(current) }?.let { error(it) }
                val report = withContext(Dispatchers.EDT) { debugger.observe() }
                actions?.debug?.invoke(current, report)
            }

            AuthoredAction.RUN -> {
                executeRun(current)
            }

            null -> {
                Unit
            }
        }
    }

    private suspend fun executeRun(current: BuildItemReview) {
        val scope = withContext(Dispatchers.EDT) { current.refreshScope.takeIf { cold } }
        val observe =
            withContext(Dispatchers.EDT) {
                observationVisible = false
                progress.begin(current.placement != null)
            }
        val output = run(current, scope, observe)
        withContext(Dispatchers.EDT) {
            result = output
            if (output != null) progress.completeOutputs(listOf(output.log))
        }
    }
}

internal suspend fun runReviewedPipelineStage(
    selection: PipelineRequest,
    requests: IntellijRequests,
    observe: (SargaProgress) -> Unit,
) {
    val target = selection.target
    val registration = checkNotNull(selection.registration)
    val grant =
        requests.review(
            target.workspace,
            "pipeline.inspect",
            target.graphFingerprint,
            listOf(
                "Open the selected pipeline graph?",
                "${registration.id} · ${selection.stageId}",
                selection.pipeline.identity,
            ).joinToString("\n"),
        ) ?: return
    val graph = requests.query<PipelineGraph>(selection.copy(grant = grant), SargaWorkflowServer::pipelineGraph)
    check(graph.pipeline == selection.pipeline) { "The selected pipeline changed. Review it again." }
    runPipeline(
        selection.copy(graphRevision = graph.revision),
        graph,
        requests,
        observe = observe,
    )
}
