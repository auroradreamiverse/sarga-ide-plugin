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
        return when (state) {
            IntellijMenuState.Loading -> {
                arrayOf(MenuStatus("Checking Sarga actions…"))
            }

            is IntellijMenuState.Failure -> {
                arrayOf(MenuStatus(state.message))
            }

            is IntellijMenuState.Ready -> {
                state.context
                    ?.actions
                    .orEmpty()
                    .filter { SargaWorkflowAction.supportsContextual(it.id) }
                    .map { ContextItem(anchor, it) }
                    .toTypedArray()
            }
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
    ) : AnAction(action.label) {
        override fun getActionUpdateThread() = ActionUpdateThread.BGT

        override fun update(event: AnActionEvent) {
            val unavailable = action.unavailable()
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
                        IntellijMenuState.Ready(read(selection))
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
    ) {
        val first = checkNotNull(read(selection)) { "The Sarga selection changed. Open the menu again." }
        val offered =
            checkNotNull(first.actions.singleOrNull { it.id == actionId }) {
                "The selected Sarga action is no longer available."
            }
        offered.unavailable()?.let { error(it) }
        val choice =
            when (offered.candidates.size) {
                0 -> null
                1 -> offered.candidates.single()
                else -> requests.choose(offered.label, offered.candidates) { candidateLabel(it) } ?: return
            }
        choice?.diagnostic?.let { error(it.description()) }
        val current =
            if (offered.candidates.size <= 1) {
                first
            } else {
                checkNotNull(read(selection)) { "The Sarga selection changed. Open the menu again." }
            }
        val applicable =
            checkNotNull(current.actions.singleOrNull { it.id == actionId }) {
                "The selected Sarga action is no longer available."
            }
        applicable.unavailable()?.let { error(it) }
        val selected = choice?.let { original -> applicable.candidates.singleOrNull { it.sameSelection(original) } }
        check(current.scope == first.scope && (choice == null || selected != null)) {
            "The Sarga selection changed. Open the menu again."
        }
        selected?.diagnostic?.let { error(it.description()) }
        SargaWorkflowAction.dispatchContextual(project, selection, actionId, current.scope, selected)
    }

    private suspend fun read(selection: IntellijActionAnchor): IntellijActionContext? {
        if (!selection.stillCurrent()) return null
        val input = selection.request(requests) ?: return null
        if (!selection.stillCurrent()) return null
        val result = requests.actionContext(input)
        return result.takeIf { selection.stillCurrent() }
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

    private fun candidateLabel(candidate: IntellijActionCandidate): String =
        listOfNotNull(
            candidate.label,
            candidate.target?.let { "${it.module} · ${it.target}" },
            candidate.entryId ?: candidate.sourceEntry?.className,
            candidate.role,
            candidate.destination?.id,
            candidate.diagnostic?.description(),
        ).distinct()
            .joinToString(" · ")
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

private fun Diagnostic.description() = "$code: $message"
