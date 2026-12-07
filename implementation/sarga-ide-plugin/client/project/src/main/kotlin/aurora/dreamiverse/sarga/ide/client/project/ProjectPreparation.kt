package aurora.dreamiverse.sarga.ide.client.project

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationEvent
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PreparedProjectTarget
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectClientApi
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectModelPort
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import java.util.UUID
import java.util.stream.Stream

/** Carries a target from the initiating action through its authorized Gradle preparation. */
internal class ProjectPreparation(
    private val model: ProjectModelPort,
) {
    fun prepare(
        target: TargetRef,
        grant: ActionGrant,
    ): Operation<PreparedProjectTarget> {
        if (!approved(target, grant)) {
            return rejected(failure("project.unapproved", "Approve Gradle preparation for the exact target."))
        }
        return when (val current = model.current(target.workspace)) {
            is Result.Failure -> {
                rejected(current)
            }

            is Result.Success -> {
                if (current.value.targets.any { it.ref == target }) {
                    observe(model.refresh(target.workspace, grant), target)
                } else {
                    rejected(failure("project.target", "Select an exact target from this workspace revision."))
                }
            }
        }
    }

    private fun approved(
        target: TargetRef,
        grant: ActionGrant,
    ): Boolean =
        grant.workspace == target.workspace &&
            grant.action == ProjectClientApi.PREPARE_ACTION &&
            grant.trusted &&
            grant.confirmation.isNotBlank() &&
            grant.selectionFingerprint == ProjectClientApi.preparationFingerprint(target)

    private fun observe(
        source: Operation<ProjectSnapshot>,
        target: TargetRef,
    ): Operation<PreparedProjectTarget> =
        object : Operation<PreparedProjectTarget> {
            override val id: String = source.id

            override fun events(): Stream<OperationEvent<PreparedProjectTarget>> =
                source.events().map { event ->
                    val result =
                        when (val imported = event.terminal) {
                            is Result.Success -> Result.success(prepared(imported.value, target))
                            is Result.Failure -> imported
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
                        terminal = result,
                        elapsed = event.elapsed,
                    )
                }

            override fun cancel(): Result<Unit> = source.cancel()
        }

    private fun prepared(
        snapshot: ProjectSnapshot,
        target: TargetRef,
    ): PreparedProjectTarget {
        val selected =
            snapshot.targets.firstOrNull {
                it.ref.module == target.module && it.ref.target == target.target &&
                    "gradle" in it.capabilities.available
            }
        val id = "${target.module.trimEnd(':')}:${target.target}"
        val resolution =
            selected?.let { Result.success(it) }
                ?: failure("project.prepared-target", "Gradle did not prepare $id.")
        return PreparedProjectTarget(snapshot, resolution)
    }

    private fun rejected(reason: Result.Failure): Operation<PreparedProjectTarget> =
        object : Operation<PreparedProjectTarget> {
            override val id: String = UUID.randomUUID().toString()

            override fun events(): Stream<OperationEvent<PreparedProjectTarget>> =
                Stream.of(
                    OperationEvent(
                        operationId = id,
                        sequence = 0,
                        stage = ProjectClientApi.PREPARE_ACTION,
                        phase = OperationPhase.FAILED,
                        progress = null,
                        outputs = emptyList(),
                        diagnostics = reason.diagnostics,
                        terminal = reason,
                    ),
                )

            override fun cancel(): Result<Unit> = Result.success(Unit)
        }

    private fun failure(
        code: String,
        message: String,
    ): Result.Failure = Result.Failure(listOf(Diagnostic(code, "error", message, null, null, null)))
}
