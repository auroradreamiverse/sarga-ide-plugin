package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceSpan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetModel
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import java.nio.file.Path

/** Rebinds the initiating action to a prepared target before its separate workflow review. */
internal class IntellijActionPreparation(
    private val requests: IntellijRequests,
) {
    suspend fun prepare(
        selection: IntellijActionSelection,
        invocation: IntellijContextualInvocation,
        stillCurrent: () -> Boolean,
    ): IntellijContextualInvocation? {
        val (scope, action, candidate) = invocation
        val resolve = action.id == RESOLVE_DEPENDENCIES_ACTION
        if (!resolve && candidate?.requiresGradlePreparation != true) return invocation
        val target = checkNotNull(candidate?.target) { "Select the target that needs Gradle preparation." }
        val name = "${target.module} · ${target.target}"
        if (!candidate.requiresGradlePreparation) {
            requests.inform("Gradle dependencies are current for $name.")
            return null
        }
        val fingerprint =
            checkNotNull(candidate.preparationFingerprint) { "Select a current Gradle preparation choice." }
        val review =
            listOfNotNull(
                if (resolve) "Resolve Gradle dependencies?" else "Prepare Gradle for ${action.label}?",
                Path.of(target.workspace.root).toString(),
                name,
                scope.source?.let { "${it.uri} · ${it.range.start}–${it.range.end}" },
            ).joinToString("\n")
        check(stillCurrent()) { "The Sarga selection changed. Open the menu again." }
        val grant = requests.review(target.workspace, "gradle.import", fingerprint, review) ?: return null
        check(stillCurrent()) { "The Sarga selection changed. Open the menu again." }
        val title = if (resolve) "Resolving Gradle dependencies for $name" else "Preparing Gradle for ${action.label}"
        val input = Confirmed(IntellijPreparationSelection(selection, action.id, candidate, scope.source), grant)
        val prepared = requests.run<IntellijPreparedAction>(title, input, send = SargaWorkflowServer::prepareAction)
        check(
            prepared.diagnostics.isEmpty(),
        ) { prepared.diagnostics.joinToString("\n", transform = Diagnostic::description) }
        val ready = preparedTarget(prepared, target)
        if (resolve) {
            requests.inform("Resolved Gradle dependencies for $name.")
            return null
        }
        return resume(invocation, prepared, ready, stillCurrent)
    }

    private fun preparedTarget(
        prepared: IntellijPreparedAction,
        target: TargetRef,
    ): TargetRef {
        val ready =
            checkNotNull(prepared.target?.ref) { "Gradle preparation did not return the selected Sarga target." }
        check(
            ready.workspace.id == target.workspace.id && ready.workspace.root == target.workspace.root &&
                ready.workspace.revision > target.workspace.revision && ready.workspace == prepared.project.workspace &&
                ready.module == target.module && ready.target == target.target,
        ) { "Gradle preparation did not return the same Sarga target on a refreshed project revision." }
        return ready
    }

    private suspend fun resume(
        invocation: IntellijContextualInvocation,
        prepared: IntellijPreparedAction,
        ready: TargetRef,
        stillCurrent: () -> Boolean,
    ): IntellijContextualInvocation? {
        val context = prepared.context
        val action = context?.actions?.singleOrNull { it.id == invocation.action.id }
        check(
            context != null && action != null && prepared.reviewRequired &&
                context.scope.workspace == ready.workspace && context.scope.source == invocation.scope.source &&
                stillCurrent(),
        ) { "Open Sarga Actions again to review this target after Gradle preparation." }
        action.diagnostic?.let { error(it.description()) }
        val choices = action.candidates.filter { it.target == ready && !it.requiresGradlePreparation }
        check(choices.isNotEmpty()) { "The prepared Sarga target has no current choice for this action." }
        val choice =
            choices.singleOrNull()
                ?: requests.choose("Review ${action.label}", choices, IntellijActionCandidate::menuLabel)
                ?: return null
        check(stillCurrent()) { "The Sarga selection changed. Open the menu again." }
        choice.diagnostic?.let { error(it.description()) }
        return IntellijContextualInvocation(context.scope, action, choice)
    }
}

internal data class IntellijContextualInvocation(
    val scope: IntellijActionScope,
    val action: IntellijContextualAction,
    val candidate: IntellijActionCandidate?,
)

internal const val RESOLVE_DEPENDENCIES_ACTION = "project.resolve-dependencies"

private data class IntellijPreparationSelection(
    val context: IntellijActionSelection,
    val actionId: String,
    val candidate: IntellijActionCandidate,
    val source: SourceSpan?,
)

private data class IntellijPreparedAction(
    val project: ProjectSnapshot,
    val target: TargetModel?,
    val context: IntellijActionContext?,
    val diagnostics: List<Diagnostic>,
    val reviewRequired: Boolean,
)
