package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project

@Service(Service.Level.PROJECT)
internal class IntellijMenuContext(
    private val project: Project,
) {
    private val requests get() = project.service<IntellijRequests>()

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

    private suspend fun read(selection: IntellijActionAnchor): ResolvedContext? {
        val input = selection.takeIf { it.stillCurrent() }?.request(requests)
        if (input == null || !selection.stillCurrent()) return null
        val result = requests.actionContext(input)
        return ResolvedContext(input, result).takeIf { selection.stillCurrent() }
    }

    private data class ResolvedContext(
        val request: IntellijActionSelection,
        val context: IntellijActionContext,
    )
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
): Boolean {
    val projectGallery =
        action.id == "storyboard.gallery" && action.candidates.none { it.workflow?.presentationWorkspace != null }
    return (action.id == "results.project" || projectGallery) &&
        resource != null && resource == workspace?.root && anchor.node?.target == null
}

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
