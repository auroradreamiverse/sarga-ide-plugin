package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import com.intellij.ide.ActivityTracker
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.util.concurrent.TimeUnit

/** Renders the shared context without waiting on the SDK during a native menu update. */
internal class SargaContextMenu : DefaultActionGroup() {
    override fun getActionUpdateThread() = ActionUpdateThread.BGT

    override fun getChildren(event: AnActionEvent?): Array<AnAction> {
        val project = event?.project ?: return AnAction.EMPTY_ARRAY
        val anchor = IntellijActionAnchor.capture(event) ?: return AnAction.EMPTY_ARRAY
        val state = project.service<IntellijMenuContext>().cached(anchor)
        val contextual: List<AnAction> =
            when (state) {
                IntellijMenuState.Loading -> {
                    listOf(MenuStatus("Checking Sarga actions…"))
                }

                is IntellijMenuState.Failure -> {
                    listOf(MenuStatus(state.message))
                }

                is IntellijMenuState.Ready -> {
                    val scope = state.context?.scope
                    state.context
                        ?.actions
                        .orEmpty()
                        .filter { SargaWorkflowAction.supportsContextual(it.id) }
                        .map { ContextItem(anchor, it, scope?.wholeProjectView(it, anchor) == true) }
                }
            }
        val definition = anchor.file?.takeIf(IntellijPipelineDefinitions::supports)
        val storyboard = anchor.file?.takeIf(IntellijStoryboards::supportsSource)
        val fileActions =
            listOfNotNull(definition?.let(::PipelineDefinitionActions), storyboard?.let(::StoryboardSourceAction))
        return (fileActions + contextual).toTypedArray()
    }

    private class PipelineDefinitionActions(
        private val file: VirtualFile,
    ) : AnAction("Pipeline Definition Actions") {
        override fun getActionUpdateThread() = ActionUpdateThread.BGT

        override fun actionPerformed(event: AnActionEvent) {
            val project = event.project ?: return
            project.service<IntellijRequests>().action { project.service<IntellijMenuContext>().definition(file) }
        }
    }

    private class StoryboardSourceAction(
        private val file: VirtualFile,
    ) : AnAction("Open This Storyboard") {
        override fun getActionUpdateThread() = ActionUpdateThread.BGT

        override fun actionPerformed(event: AnActionEvent) {
            val project = event.project ?: return
            project.service<IntellijRequests>().action { project.service<IntellijStoryboards>().authored(file) }
        }
    }

    private class MenuStatus(
        message: String,
    ) : AnAction(message) {
        override fun getActionUpdateThread() = ActionUpdateThread.BGT

        override fun update(event: AnActionEvent) {
            event.presentation.isEnabled = false
        }

        override fun actionPerformed(event: AnActionEvent) = Unit
    }

    private class ContextItem(
        private val anchor: IntellijActionAnchor,
        private val action: IntellijContextualAction,
        private val wholeProjectView: Boolean,
    ) : AnAction(action.label) {
        override fun getActionUpdateThread() = ActionUpdateThread.BGT

        override fun update(event: AnActionEvent) {
            val unavailable = action.unavailable().takeUnless { wholeProjectView }
            event.presentation.description = unavailable
            event.presentation.isEnabled = unavailable == null && anchor.stillCurrent()
        }

        override fun actionPerformed(event: AnActionEvent) {
            val project = event.project ?: return
            project.service<IntellijRequests>().action {
                project.service<IntellijMenuContext>().invoke(anchor, action.id)
            }
        }
    }
}

@Service(Service.Level.PROJECT)
internal class IntellijMenuContext(
    private val project: Project,
    private val scope: CoroutineScope,
) {
    private val requests get() = project.service<IntellijRequests>()
    private var anchor: IntellijActionAnchor? = null
    private var state: IntellijMenuState = IntellijMenuState.Loading
    private var reading: Job? = null
    private var resolvedAt = 0L

    @Synchronized
    fun cached(selection: IntellijActionAnchor): IntellijMenuState {
        val fresh = state == IntellijMenuState.Loading || System.nanoTime() - resolvedAt < TimeUnit.SECONDS.toNanos(5)
        if (anchor == selection && fresh) return state
        reading?.cancel()
        anchor = selection
        state = IntellijMenuState.Loading
        reading =
            scope.launch {
                val resolved =
                    try {
                        IntellijMenuState.Ready(read(selection)?.context)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        IntellijMenuState.Failure(failure.message ?: "Sarga could not resolve the selected resource.")
                    }
                publish(selection, resolved)
            }
        return state
    }

    suspend fun invoke(
        selection: IntellijActionAnchor,
        actionId: String,
        accepts: ((IntellijActionCandidate) -> Boolean)? = null,
    ) {
        val first = checkNotNull(read(selection)) { "The Sarga selection changed. Open the menu again." }
        val offered =
            checkNotNull(first.context.actions.singleOrNull { it.id == actionId }) {
                "The selected Sarga action is no longer available."
            }
        val wholeProjectView = first.context.scope.wholeProjectView(offered, selection)
        val candidates =
            if (wholeProjectView) {
                emptyList()
            } else {
                offered.candidates.filter {
                    accepts?.invoke(
                        it,
                    ) != false
                }
            }
        check(accepts == null || candidates.isNotEmpty() || offered.diagnostic != null) {
            "Sarga did not offer this action for the exact selected entry."
        }
        if (!wholeProjectView) offered.unavailable()?.let { error(it) }
        val choice =
            when (candidates.size) {
                0 -> null
                1 -> candidates.single()
                else -> requests.choose(offered.label, candidates, IntellijActionCandidate::menuLabel) ?: return
            }
        choice?.diagnostic?.let { error(it.description()) }
        val current =
            if (candidates.size <= 1) {
                first
            } else {
                checkNotNull(read(selection)) { "The Sarga selection changed. Open the menu again." }
            }
        val invocation = checkedInvocation(first.context, current.context, actionId, wholeProjectView, choice, accepts)
        val ready =
            IntellijActionPreparation(requests).prepare(current.request, invocation, selection::stillCurrent) ?: return
        SargaWorkflowAction.dispatchContextual(project, selection, ready.action.id, ready.scope, ready.candidate)
    }

    suspend fun definition(file: VirtualFile) {
        val source = IntellijPipelineDefinitions.savedSource(file)
        val selection = IntellijActionAnchor(file, null, null, pipelineDefinition = source)
        val resolved = checkNotNull(read(selection)) { "The saved definition changed. Open the actions again." }
        val actions = resolved.context.actions.filter { SargaWorkflowAction.supportsContextual(it.id) }
        val chosen =
            requests.choose("Saved Pipeline Definition", actions) { action ->
                listOfNotNull(action.label, action.unavailable()).joinToString(" · ")
            } ?: return
        invoke(selection, chosen.id)
    }

    private suspend fun read(selection: IntellijActionAnchor): ResolvedContext? {
        if (!selection.stillCurrent()) return null
        val input = selection.request(requests) ?: return null
        if (!selection.stillCurrent()) return null
        val result = requests.actionContext(input)
        return ResolvedContext(input, result).takeIf { selection.stillCurrent() }
    }

    @Synchronized
    private fun publish(
        selection: IntellijActionAnchor,
        result: IntellijMenuState,
    ) {
        if (anchor != selection || !selection.stillCurrent() || project.isDisposed) return
        state = result
        resolvedAt = System.nanoTime()
        ActivityTracker.getInstance().inc()
    }

    private data class ResolvedContext(
        val request: IntellijActionSelection,
        val context: IntellijActionContext,
    )
}

internal sealed interface IntellijMenuState {
    data object Loading : IntellijMenuState

    data class Failure(
        val message: String,
    ) : IntellijMenuState

    data class Ready(
        val context: IntellijActionContext?,
    ) : IntellijMenuState
}

private fun IntellijContextualAction.unavailable(): String? =
    diagnostic?.description() ?: candidates
        .takeIf { it.isNotEmpty() && it.all { candidate -> candidate.diagnostic != null } }
        ?.mapNotNull { it.diagnostic?.description() }
        ?.distinct()
        ?.joinToString("\n")

internal fun IntellijActionCandidate.menuLabel(): String =
    listOfNotNull(
        label,
        target?.let { "${it.module} · ${it.target}" },
        entryId ?: sourceEntry?.className,
        role,
        destination?.id,
        diagnostic?.description(),
    ).distinct()
        .joinToString(" · ")

internal fun Diagnostic.description() = "$code: $message"

private fun IntellijActionScope.wholeProjectView(
    action: IntellijContextualAction,
    anchor: IntellijActionAnchor,
): Boolean =
    (action.id == "results.project" || action.id == "storyboard.gallery" &&
        action.candidates.none { it.workflow?.presentationWorkspace != null }) &&
        resource != null && resource == workspace?.root && anchor.node?.target == null

private fun checkedInvocation(
    initial: IntellijActionContext,
    current: IntellijActionContext,
    actionId: String,
    wholeProjectView: Boolean,
    choice: IntellijActionCandidate?,
    accepts: ((IntellijActionCandidate) -> Boolean)?,
): IntellijContextualInvocation {
    val applicable =
        checkNotNull(current.actions.singleOrNull { it.id == actionId }) {
            "The selected Sarga action is no longer available."
        }
    if (!wholeProjectView) applicable.unavailable()?.let { error(it) }
    val selected =
        choice?.let { original ->
            applicable.candidates.singleOrNull { it.sameSelection(original) && accepts?.invoke(it) != false }
        }
    check(current.scope == initial.scope && (choice == null || selected != null)) {
        "The Sarga selection changed. Open the menu again."
    }
    selected?.diagnostic?.let { error(it.description()) }
    return IntellijContextualInvocation(current.scope, applicable, selected)
}
