package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildItemReview
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineGraph
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SharedRunCatalogue
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SharedRunGraph
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SharedRunRecord
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SharedRunSelection
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.project.Project
import com.intellij.ui.components.JBLabel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.awt.BorderLayout
import javax.swing.BoxLayout
import javax.swing.JButton
import javax.swing.JPanel

internal suspend fun observeReviewedRun(
    requests: IntellijRequests,
    review: BuildItemReview,
    previous: SharedRunGraph?,
    display: (SharedRunGraph) -> Unit,
): SharedRunGraph? {
    val target = review.query.target
    val registration = review.placement?.pipeline?.selector ?: review.item.selector
    val catalogue = requests.query<SharedRunCatalogue>(target, SargaWorkflowServer::listSharedPipelineRuns)
    val eligible = catalogue.items.filter { it.target == registration }
    check(eligible.isNotEmpty()) { "Sarga reports no live Run for this pipeline." }
    val chosen =
        requests.choose("Observe Sarga Run", eligible) { "${it.target} · ${it.runId} · ${it.startedAt}" } ?: return null
    val carried = previous?.takeIf { it.runId == chosen.runId && it.scope == catalogue.scope }
    val selection = SharedRunSelection(target, catalogue.scope, chosen.runId, carried?.lastSequence ?: 0, carried)

    fun matching(record: SharedRunRecord): SharedRunGraph? =
        record.graph?.takeIf { it.runId == selection.runId && it.scope == selection.scope }
    val complete =
        requests.run<SharedRunRecord>("Observe Sarga Run", selection, { update ->
            update.snapshot?.let { matching(decode<SharedRunRecord>(it)) }?.let(display)
        }, SargaWorkflowServer::observeSharedPipelineRun)
    return matching(complete)
}

internal suspend fun openScopedPipelineRun(
    project: Project,
    selection: PipelineRequest,
    graph: PipelineGraph,
) {
    withContext(Dispatchers.EDT) {
        val content = IntellijScopedPipelineRun(project, selection, graph)
        FileEditorManager.getInstance(project).openFile(SargaEditorFile("Sarga Run", content, content), true)
    }
}

private class IntellijScopedPipelineRun(
    project: Project,
    selection: PipelineRequest,
    graph: PipelineGraph,
) : JPanel(BorderLayout()),
    Disposable {
    private val requests = project.service<IntellijRequests>()
    private val progress = IntellijRunProgressView(project, interactiveLogs = true)
    private var running: Job? = null

    init {
        val run = JButton("Run")
        val status = JBLabel()
        val inputs =
            JPanel().apply {
                layout = BoxLayout(this, BoxLayout.Y_AXIS)
                add(JBLabel(selection.registration?.id.orEmpty()))
                selection.stageId?.let { add(JBLabel(it)) }
                add(JBLabel(selection.pipeline.uri.toString()))
                add(JBLabel(graph.revision))
            }
        add(
            JPanel(BorderLayout()).apply {
                add(inputs, BorderLayout.CENTER)
                add(run, BorderLayout.EAST)
            },
            BorderLayout.NORTH,
        )
        add(progress, BorderLayout.CENTER)
        add(status, BorderLayout.SOUTH)
        run.addActionListener {
            if (running?.isActive != true) {
                val observe = progress.begin(observesPipeline = true)
                run.isEnabled = false
                status.text = ""
                running =
                    requests.launchOperation {
                        try {
                            runPipeline(selection, graph, requests, observe = observe)
                        } catch (failure: IllegalStateException) {
                            withContext(Dispatchers.EDT) { status.text = failure.message.orEmpty() }
                        } finally {
                            withContext(Dispatchers.EDT + NonCancellable) { run.isEnabled = true }
                        }
                    }
            }
        }
    }

    override fun dispose() {
        running?.cancel()
        progress.close()
    }
}
