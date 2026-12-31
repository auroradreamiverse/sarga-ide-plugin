package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Page
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineEntry
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineGraph
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineRun
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PublicPipelineOutcome
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SharedRunCatalogue
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SharedRunGraph
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SharedRunRecord
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SharedRunSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SharedRunStage
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SharedRunState
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import com.google.gson.JsonElement
import com.google.gson.JsonParseException
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.ui.ColoredListCellRenderer
import com.intellij.ui.JBColor
import com.intellij.ui.JBSplitter
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.content.Content
import com.intellij.ui.content.ContentFactory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import org.eclipse.lsp4j.jsonrpc.ResponseErrorException
import java.awt.BorderLayout
import java.awt.Color
import java.awt.FlowLayout
import java.net.URI
import javax.swing.DefaultListModel
import javax.swing.JButton
import javax.swing.JList
import javax.swing.JPanel

private const val PREVIEW_WIDTH = 0.58f
private const val STAGE_HEIGHT = 0.58f
private const val DETAIL_HEIGHT = 0.55f

@Service(Service.Level.PROJECT)
internal class IntellijPipelinesView(
    private val project: Project,
) {
    private val panels = mutableMapOf<URI, WorkspacePipelinesPanel>()

    suspend fun open(
        target: TargetRef,
        run: Boolean,
    ) {
        val requests = project.service<IntellijRequests>()
        val entries =
            readPipelinePages { cursor ->
                requests.query<Page<PipelineEntry>>(
                    SavedPipelineList(target, cursor),
                    SargaWorkflowServer::listedPipelines,
                )
            }
        check(entries.isNotEmpty()) { "The selected project has no runnable saved YAML pipelines." }
        val entry = requests.choose("Sarga Pipelines", entries) { "${it.name} · ${it.id}" } ?: return
        val ref = checkNotNull(entry.ref) { "The selected registration has no saved YAML source." }
        val grant =
            requests.review(target.workspace, "pipeline.inspect", target.graphFingerprint, "Open ${entry.id}?")
                ?: return
        val selection = PipelineRequest(target, ref, null, emptyList(), null, grant, entry, authoredPreview = true)
        val graph = requests.query<PipelineGraph>(selection, SargaWorkflowServer::pipelineGraph)
        check(
            graph.pipeline == ref && graph.revision == ref.identity,
        ) { "The saved pipeline source changed. Select it again." }
        show(selection, pipelineSummary(graph), run)
    }

    suspend fun show(
        selection: PipelineRequest,
        authored: String,
        run: Boolean,
    ) = withContext(Dispatchers.EDT) {
        val root = selection.target.workspace.root
        val window =
            checkNotNull(ToolWindowManager.getInstance(project).getToolWindow("Sarga")) {
                "The Sarga tool window is unavailable."
            }
        val view =
            panels.getOrPut(root) {
                WorkspacePipelinesPanel(project.service(), project.service())
            }
        val content = view.content()
        if (content !in window.contentManager.contents) window.contentManager.addContent(content)
        view.show(selection, authored)
        window.contentManager.setSelectedContent(content)
        window.show()
        if (run) view.start()
    }
}

private class WorkspacePipelinesPanel(
    private val requests: IntellijRequests,
    private val views: IntellijEvidenceViews,
) {
    private class Selection(
        val request: PipelineRequest,
        val authored: String,
    ) {
        var running: Job? = null
        var observer: Job? = null
        var launchToken: Any? = null
        var observerToken: Any? = null
        var graph: SharedRunGraph? = null
        var outcome: PublicPipelineOutcome? = null
        var runStatus: String? = null
        var observationStatus: String? = null
    }

    private val selections = mutableMapOf<PipelineRequest, Selection>()
    private var active: Selection? = null
    private val preview = JBTextArea().apply { isEditable = false }
    private val status = JBLabel()
    private val stageModel = DefaultListModel<SharedRunStage>()
    private val stages =
        JBList(stageModel).apply {
            accessibleContext.accessibleName = "Runtime stages"
            cellRenderer =
                object : ColoredListCellRenderer<SharedRunStage>() {
                    override fun customizeCellRenderer(
                        list: JList<out SharedRunStage>,
                        value: SharedRunStage?,
                        index: Int,
                        selected: Boolean,
                        hasFocus: Boolean,
                    ) {
                        val stage = value ?: return
                        val role = runStageRoles.getValue(stage.update?.state ?: SharedRunState.WAITING)
                        val marker = if (selected) SimpleTextAttributes.REGULAR_ATTRIBUTES else role.attributes
                        append("${role.icon} ", marker)
                        val label =
                            listOfNotNull(
                                stage.declaration.label,
                                role.label,
                                stage.update?.let { "${it.elapsedMillis} ms" },
                                stage.update?.progress?.let { progress ->
                                    progress.completed?.let { completed ->
                                        listOfNotNull(
                                            progress.total?.let { "$completed / $it" } ?: completed.toString(),
                                            progress.unit,
                                        ).joinToString(" ")
                                    }
                                },
                            ).joinToString(" · ")
                        append(label)
                        accessibleContext?.accessibleName = "${stage.declaration.label} · ${role.description}"
                    }
                }
        }
    private val stageDetails = JBTextArea().apply { isEditable = false }
    private val outputModel = DefaultListModel<URI>()
    private val outputs = JBList(outputModel).apply { accessibleContext.accessibleName = "Run results" }
    private val run = JButton("Run").apply { addActionListener { start() } }
    private val cancel = JButton("Cancel").apply { addActionListener { active?.running?.cancel() } }
    private val attach = JButton("Attach to Run").apply { addActionListener { active?.let(::attach) } }
    private val detach = JButton("Detach").apply { addActionListener { active?.observer?.cancel() } }
    private val source =
        JButton("Open YAML").apply {
            addActionListener {
                active?.request?.pipeline?.let { ref ->
                    requests.action { views.source(ref.uri, ref.source) }
                }
            }
        }
    private val result =
        JButton("Open Result").apply {
            addActionListener { outputs.selectedValue?.let { uri -> requests.action { views.open(uri) } } }
        }
    private val log =
        JButton("Open Log").apply {
            addActionListener {
                active
                    ?.outcome
                    ?.log
                    ?.uri
                    ?.let { uri -> requests.action { views.open(uri) } }
            }
        }
    private val component = component()
    private var mounted: Content? = null

    fun content(): Content =
        mounted ?: ContentFactory.getInstance().createContent(component, "Pipelines", false).also { content ->
            content.isCloseable = true
            mounted = content
            content.setDisposer {
                if (mounted === content) {
                    active?.observer?.cancel()
                    active = null
                    mounted = null
                }
            }
        }

    fun show(
        request: PipelineRequest,
        authored: String,
    ) {
        val selection = request.copy(grant = null)
        val state = selections.getOrPut(selection) { Selection(selection, authored) }
        if (active !== state) {
            active?.observer?.cancel()
            active = state
            preview.text = state.authored
            preview.caretPosition = 0
        }
        mounted?.displayName = checkNotNull(request.registration).name
        refresh(state)
    }

    fun start() {
        val state = active ?: return
        if (state.running != null) return
        val selection = state.request
        val entry = checkNotNull(selection.registration)
        val token = Any()
        state.launchToken = token
        state.running =
            requests.launchOperation {
                try {
                    val target = selection.target
                    val grant =
                        requests.review(target.workspace, "pipeline.run", target.graphFingerprint, "Run ${entry.id}?")
                            ?: return@launchOperation
                    if (!withContext(Dispatchers.EDT) { active === state }) return@launchOperation
                    withContext(Dispatchers.EDT) {
                        state.outcome = null
                        state.runStatus = "Running"
                        refresh(state)
                    }
                    val reply =
                        requests.run<PipelineRun>(
                            "Run ${entry.name}",
                            selection.copy(
                                grant = grant,
                                authoredPreview = false,
                            ),
                            { update -> update.snapshot?.let { acceptRunProgress(state, token, it) } },
                            SargaWorkflowServer::runPipeline,
                        )
                    withContext(Dispatchers.EDT) {
                        state.outcome = reply.outcome ?: state.outcome
                        state.runStatus = state.outcome?.let { "Exit ${it.exitCode}" } ?: "Finished"
                    }
                } catch (cancelled: CancellationException) {
                    withContext(Dispatchers.EDT + NonCancellable) { state.runStatus = "Cancelled" }
                    throw cancelled
                } catch (failure: IllegalStateException) {
                    reportRunFailure(state, failure)
                } catch (failure: IllegalArgumentException) {
                    reportRunFailure(state, failure)
                } catch (failure: ResponseErrorException) {
                    reportRunFailure(state, failure)
                } catch (failure: JsonParseException) {
                    reportRunFailure(state, failure)
                } finally {
                    withContext(Dispatchers.EDT + NonCancellable) {
                        state.running = null
                        refresh(state)
                    }
                }
            }
        refresh(state)
    }

    private fun acceptRunProgress(
        state: Selection,
        token: Any,
        snapshot: JsonElement,
    ) {
        requests.action {
            withContext(Dispatchers.EDT) {
                if (state.launchToken === token) {
                    state.outcome = decode<PipelineRun>(snapshot).outcome ?: state.outcome
                    refresh(state)
                }
            }
        }
    }

    private suspend fun reportRunFailure(
        state: Selection,
        failure: Exception,
    ) = withContext(Dispatchers.EDT) {
        val exit = state.outcome?.let { "Exit ${it.exitCode}" }
        state.runStatus = listOfNotNull(exit, failure.message).joinToString(" · ")
    }

    private fun attach(state: Selection) {
        if (state.observer != null) return
        val token = Any()
        state.observerToken = token
        state.observer =
            requests.launchOperation {
                try {
                    val target = state.request.target
                    val catalogue: SharedRunCatalogue =
                        requests.query(target, SargaWorkflowServer::listSharedPipelineRuns)
                    val choices = catalogue.items.filter { it.target == state.request.registration?.id }
                    val chosen =
                        requests.choose("Attach to Run", choices) { "${it.target} · ${it.runId} · ${it.startedAt}" }
                            ?: return@launchOperation
                    val previous =
                        withContext(Dispatchers.EDT) {
                            state.graph.takeIf { it?.scope == catalogue.scope && it.runId == chosen.runId }.also {
                                state.graph = it
                                state.observationStatus = "Attaching"
                                refresh(state)
                            }
                        }
                    val observe =
                        SharedRunSelection(target, catalogue.scope, chosen.runId, previous?.lastSequence ?: 0, previous)

                    val final =
                        requests.run<SharedRunRecord>("Observe Sarga Run", observe, { update ->
                            update.snapshot?.let { snapshot ->
                                requests.action {
                                    withContext(
                                        Dispatchers.EDT,
                                    ) { applyObservation(state, token, observe, decode(snapshot)) }
                                }
                            }
                        }, SargaWorkflowServer::observeSharedPipelineRun)
                    withContext(Dispatchers.EDT) { applyObservation(state, token, observe, final) }
                } catch (cancelled: CancellationException) {
                    withContext(Dispatchers.EDT + NonCancellable) { state.observationStatus = "Detached" }
                    throw cancelled
                } catch (failure: IllegalStateException) {
                    reportObservationFailure(state, failure)
                } catch (failure: IllegalArgumentException) {
                    reportObservationFailure(state, failure)
                } catch (failure: ResponseErrorException) {
                    reportObservationFailure(state, failure)
                } catch (failure: JsonParseException) {
                    reportObservationFailure(state, failure)
                } finally {
                    withContext(Dispatchers.EDT + NonCancellable) {
                        if (state.observerToken === token) {
                            state.observerToken = null
                            state.observer = null
                            refresh(state)
                        }
                    }
                }
            }
        refresh(state)
    }

    private suspend fun reportObservationFailure(
        state: Selection,
        failure: Exception,
    ) = withContext(Dispatchers.EDT) {
        state.observationStatus = failure.message ?: "Observation ended."
    }

    private fun applyObservation(
        state: Selection,
        token: Any,
        selection: SharedRunSelection,
        record: SharedRunRecord,
    ) {
        val graph = record.graph ?: return
        val live = state.observerToken === token && state.observer?.isActive == true
        val exact = record.scope == selection.scope && record.runId == selection.runId
        if (live && exact && graph.lastSequence >= (state.graph?.lastSequence ?: 0)) {
            state.graph = graph
            state.observationStatus = graph.exit?.let { "Observed exit ${it.exitCode}" } ?: "Attached"
            refresh(state)
        }
    }

    private fun component() =
        JPanel(BorderLayout()).apply {
            add(
                JPanel(FlowLayout(FlowLayout.LEADING)).apply {
                    listOf(run, cancel, attach, detach, source, result, log).forEach(::add)
                },
                BorderLayout.NORTH,
            )
            add(
                JBSplitter(false, PREVIEW_WIDTH).apply {
                    firstComponent = JBScrollPane(preview)
                    secondComponent =
                        JBSplitter(true, STAGE_HEIGHT).apply {
                            firstComponent =
                                JPanel(BorderLayout()).apply {
                                    add(
                                        JPanel(FlowLayout(FlowLayout.LEADING)).apply {
                                            accessibleContext.accessibleName = "Stage status legend"
                                            runStageRoles.values.forEach { role ->
                                                add(
                                                    JBLabel("${role.icon} ${role.label}").apply {
                                                        toolTipText =
                                                            role.description
                                                    },
                                                )
                                            }
                                        },
                                        BorderLayout.NORTH,
                                    )
                                    add(JBScrollPane(stages), BorderLayout.CENTER)
                                }
                            secondComponent =
                                JBSplitter(true, DETAIL_HEIGHT).apply {
                                    firstComponent = JBScrollPane(stageDetails)
                                    secondComponent = JBScrollPane(outputs)
                                }
                        }
                },
                BorderLayout.CENTER,
            )
            add(status, BorderLayout.SOUTH)
            stages.addListSelectionListener { updateStageDetails() }
            outputs.addListSelectionListener { result.isEnabled = outputs.selectedValue != null }
        }

    private fun refresh(state: Selection) {
        if (active !== state) return
        run.isEnabled = state.running == null
        cancel.isVisible = state.running != null
        attach.isEnabled = state.observer == null
        detach.isVisible = state.observer != null
        log.isVisible = state.outcome != null
        result.isEnabled = outputs.selectedValue != null
        status.text = listOfNotNull(state.runStatus, state.observationStatus).joinToString(" · ")
        val current = state.graph?.stages.orEmpty()
        if (stageModel.elements().toList() != current) {
            val selected = stages.selectedValue?.declaration?.id
            stageModel.clear()
            stageModel.addAll(current)
            stages.selectedIndex = current.indexOfFirst { it.declaration.id == selected }
        }
        val paths = state.outcome?.outputPaths.orEmpty()
        if (outputModel.elements().toList() != paths) {
            outputModel.clear()
            outputModel.addAll(paths)
        }
        updateStageDetails()
    }

    private fun updateStageDetails() {
        val selected = stages.selectedValue
        val step = selected?.declaration
        stageDetails.text =
            listOfNotNull(
                step?.label,
                step?.parentId?.let { "Parent · $it" },
                step?.dependencies?.takeIf(List<String>::isNotEmpty)?.joinToString("\n") { "$it → ${step.id}" },
                selected?.update?.detail,
            ).joinToString("\n")
    }
}

private data class RunStageRole(
    val icon: String,
    val label: String,
    val description: String,
    val color: JBColor,
) {
    val attributes get() = SimpleTextAttributes(SimpleTextAttributes.STYLE_PLAIN, color)
}

private val runStageRoles =
    mapOf(
        SharedRunState.WAITING to RunStageRole("○", "Waiting", "Waiting for the stage to start", JBColor.GRAY),
        SharedRunState.RUNNING to RunStageRole("▶", "Running", "Running", runColor("Running", 0x2858A6, 0x79B8FB)),
        SharedRunState.SUCCEEDED to
            RunStageRole("✓", "Succeeded", "Succeeded", runColor("Succeeded", 0x227644, 0x70C68F)),
        SharedRunState.REUSED to
            RunStageRole(
                "↶",
                "Reused",
                "Reused cached output",
                runColor("Reused", 0x7040A0, 0xCA9AF4),
            ),
        SharedRunState.FAILED to RunStageRole("×", "Failed", "Failed", runColor("Failed", 0xAD2D31, 0xFF9295)),
        SharedRunState.BLOCKED to
            RunStageRole("🔒︎", "Blocked", "Blocked by a dependency", runColor("Blocked", 0x815600, 0xF5C568)),
        SharedRunState.CANCELLED to RunStageRole("■", "Cancelled", "Cancelled", JBColor.GRAY),
    )

private fun runColor(
    role: String,
    light: Int,
    dark: Int,
): JBColor = JBColor.namedColor("Sarga.Pipelines.$role", JBColor(Color(light), Color(dark)))
