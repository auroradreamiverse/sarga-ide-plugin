package aurora.dreamiverse.sarga.ide.service.creative.pipelines

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationEvent
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SharedRunGraph
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SharedRunRecord
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SharedRunSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SharedRunStage
import java.util.stream.Stream

/** Keeps the observed runtime stages independent of the saved YAML preview. */
internal class SharedRunProjection(
    private val observer: Operation<SharedRunRecord>,
    private val request: SharedRunSelection,
) : Operation<SharedRunRecord> by observer {
    override fun events(): Stream<OperationEvent<SharedRunRecord>> {
        val graph = RuntimeStages(request)
        return observer.events().map { event ->
            val snapshot = event.snapshot?.let(graph::apply)
            val terminal =
                when (val result = event.terminal) {
                    is Result.Success -> Result.success(graph.apply(result.value))
                    else -> result
                }
            event.copy(snapshot = snapshot, terminal = terminal)
        }
    }
}

private class RuntimeStages(
    request: SharedRunSelection,
) {
    private val scope = request.scope
    private val runId = request.runId
    private var sequence = request.afterSequence
    private var exit = request.previousGraph?.exit
    private val stages =
        request.previousGraph
            ?.stages
            .orEmpty()
            .associateByTo(linkedMapOf()) { it.declaration.id }

    fun apply(record: SharedRunRecord): SharedRunRecord {
        require(
            record.scope == scope && record.runId == runId,
        ) { "Run progress belongs to another workspace, SDK or UUID." }
        val cursor = record.sequence
        if (cursor != null && cursor > sequence) {
            sequence = cursor
            record.declaration?.let { step -> stages[step.id] = SharedRunStage(step, stages[step.id]?.update) }
            record.removedStep?.let(::remove)
            record.update?.let { update ->
                stages.computeIfPresent(update.stepId) { _, step -> step.copy(update = update) }
            }
        }
        if (record.exit != null && cursor == sequence) exit = record.exit
        return record.copy(graph = SharedRunGraph(scope, runId, sequence, stages.values.toList(), exit))
    }

    private fun remove(id: String) {
        stages.remove(id)
        stages.replaceAll { _, stage ->
            val step = stage.declaration
            if (step.parentId == id || id in step.dependencies) {
                stage.copy(
                    declaration =
                        step.copy(
                            parentId = step.parentId.takeUnless { it == id },
                            dependencies =
                                step.dependencies - id,
                        ),
                )
            } else {
                stage
            }
        }
    }
}
