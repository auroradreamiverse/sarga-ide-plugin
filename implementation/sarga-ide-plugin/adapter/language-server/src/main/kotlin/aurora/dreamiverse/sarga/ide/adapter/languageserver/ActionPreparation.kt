package aurora.dreamiverse.sarga.ide.adapter.languageserver

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationEvent
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PreparedProjectTarget
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectClientApi
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceSpan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetModel
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import java.util.stream.Stream

/** Prepares the initiating target and returns a fresh action selection for separate review. */
internal class ActionPreparation(
    private val project: ProjectClientApi,
    private val workspaces: SargaWorkspaceService,
    private val actions: WorkspaceActionContext,
    private val sources: SourceLineageReader,
) {
    fun start(
        selection: ActionPreparationSelection,
        grant: ActionGrant,
    ): Result<Operation<PreparedActionContext>> {
        val target = selection.candidate.target ?: return staleAction()
        return when (val admission = admit(selection, target)) {
            is Result.Failure -> admission
            is Result.Success -> Result.success(observe(project.prepare(target, grant), selection, admission.value))
        }
    }

    private fun admit(
        selection: ActionPreparationSelection,
        target: TargetRef,
    ): Result<String?> =
        when (val resolved = actions.resolve(selection.context)) {
            is Result.Failure -> {
                resolved
            }

            is Result.Success -> {
                val offered = resolved.value.actions.singleOrNull { it.id == selection.actionId }
                val choice = offered?.candidates?.singleOrNull { it == selection.candidate }
                val sameContext =
                    resolved.value.scope.workspace == target.workspace &&
                        resolved.value.scope.source == selection.source
                if (choice?.requiresGradlePreparation != true || choice.diagnostic != null || !sameContext) {
                    staleAction()
                } else {
                    val source = selection.source
                    if (source == null) Result.success(null) else sources.sourceFingerprint(target.workspace, source)
                }
            }
        }

    private fun observe(
        source: Operation<PreparedProjectTarget>,
        selection: ActionPreparationSelection,
        fingerprint: String?,
    ): Operation<PreparedActionContext> =
        object : Operation<PreparedActionContext> {
            override val id: String = source.id

            override fun events(): Stream<OperationEvent<PreparedActionContext>> =
                source.events().map { event ->
                    val terminal =
                        when (val prepared = event.terminal) {
                            is Result.Failure -> prepared
                            is Result.Success -> Result.success(finish(prepared.value, selection, fingerprint))
                            null -> null
                        }
                    OperationEvent(
                        operationId = event.operationId,
                        sequence = event.sequence,
                        stage = event.stage,
                        phase = event.phase,
                        progress = event.progress,
                        outputs = event.outputs,
                        diagnostics = event.diagnostics,
                        terminal = terminal,
                        elapsed = event.elapsed,
                    )
                }

            override fun cancel(): Result<Unit> = source.cancel()
        }

    private fun finish(
        prepared: PreparedProjectTarget,
        selection: ActionPreparationSelection,
        fingerprint: String?,
    ): PreparedActionContext {
        workspaces.accept(prepared.project)
        val current = workspaces.current(prepared.project.workspace)
        if (current is Result.Failure) return PreparedActionContext(prepared.project, diagnostics = current.diagnostics)
        val snapshot = (current as Result.Success).value
        return when (val target = prepared.target) {
            is Result.Failure -> {
                PreparedActionContext(snapshot, diagnostics = target.diagnostics)
            }

            is Result.Success -> {
                when (val rebound = resolveAgain(selection, target.value.ref, fingerprint)) {
                    is Result.Failure -> {
                        PreparedActionContext(snapshot, target.value, diagnostics = rebound.diagnostics)
                    }

                    is Result.Success -> {
                        val action = rebound.value.actions.single()
                        val ready = action.candidates.any { !it.requiresGradlePreparation && it.diagnostic == null }
                        PreparedActionContext(
                            snapshot,
                            target.value,
                            rebound.value,
                            diagnostics = listOfNotNull(action.diagnostic),
                            reviewRequired = ready && selection.actionId != "project.resolve-dependencies",
                        )
                    }
                }
            }
        }
    }

    private fun resolveAgain(
        selection: ActionPreparationSelection,
        target: TargetRef,
        fingerprint: String?,
    ): Result<ActionContextResult> {
        val previous = selection.context.subject ?: return staleAction()
        val subject = if (previous.target == null) previous else previous.copy(target = target)
        val context = selection.context.copy(subject = subject, workspace = target.workspace)
        return when (val resolved = actions.resolve(context)) {
            is Result.Failure -> {
                resolved
            }

            is Result.Success -> {
                val source = resolved.value.scope.source
                val current = source?.let { sources.sourceFingerprint(target.workspace, it) }
                if (source != selection.source || current is Result.Failure ||
                    (current as? Result.Success)?.value != fingerprint
                ) {
                    workspaceFailure(
                        "actions.source-stale",
                        "Select the current source before reviewing the prepared action.",
                    )
                } else {
                    scopedAction(selection, resolved.value, target)
                }
            }
        }
    }

    private fun scopedAction(
        selection: ActionPreparationSelection,
        result: ActionContextResult,
        target: TargetRef,
    ): Result<ActionContextResult> {
        val offered = result.actions.singleOrNull { it.id == selection.actionId } ?: return staleAction()
        val selected = offered.candidates.filter { it.target == target && selection.matches(it) }
        return if (selected.isEmpty()) {
            offered.diagnostic?.let { Result.failure(listOf(it)) } ?: staleAction()
        } else {
            Result.success(result.copy(actions = listOf(action(offered.id, offered.label, selected))))
        }
    }

    private fun staleAction() =
        workspaceFailure("actions.preparation", "Select the current action and target that need Gradle preparation.")
}

/** The exact original action context and the candidate presented for preparation. */
internal data class ActionPreparationSelection(
    val context: ActionContextSelection,
    val actionId: String,
    val candidate: ContextualActionCandidate,
    val source: SourceSpan? = null,
) {
    fun matches(prepared: ContextualActionCandidate): Boolean {
        val expected = candidate
        return (expected.entryId == null || expected.entryId == prepared.entryId) &&
            (expected.sourceEntry == null || expected.sourceEntry == prepared.sourceEntry) &&
            (expected.nativeEntryLocation == null || expected.nativeEntryLocation == prepared.nativeEntryLocation) &&
            (expected.role == null || expected.role == prepared.role) &&
            (expected.destination == null || expected.destination.id == prepared.destination?.id) &&
            sameBuild(prepared)
    }

    private fun sameBuild(prepared: ContextualActionCandidate): Boolean {
        val before = candidate.buildAction ?: return true
        val after = prepared.buildAction
        return after != null && before.copy(
            inputRevision = after.inputRevision,
            prerequisites = after.prerequisites,
            selectionFingerprint = after.selectionFingerprint,
        ) == after
    }
}

/** Includes the refreshed project even when the initiating action cannot continue. */
internal data class PreparedActionContext(
    val project: ProjectSnapshot,
    val target: TargetModel? = null,
    val context: ActionContextResult? = null,
    val diagnostics: List<Diagnostic> = emptyList(),
    val reviewRequired: Boolean = false,
)
