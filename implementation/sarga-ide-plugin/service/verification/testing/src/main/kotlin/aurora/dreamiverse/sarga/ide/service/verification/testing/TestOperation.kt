package aurora.dreamiverse.sarga.ide.service.verification.testing

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationEvent
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestRunRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestRunResult
import java.util.UUID
import java.util.stream.Stream

internal class TestOperation(
    private val native: Operation<TestRunResult>,
    private val request: TestRunRequest,
    private val reports: TestResults,
) : Operation<TestRunResult> {
    override val id: String get() = native.id

    override fun cancel(): Result<Unit> = native.cancel()

    override fun events(): Stream<OperationEvent<TestRunResult>> {
        val targets = request.cases.map { it.target }.toSet() + listOfNotNull(request.build?.target)
        var sequence = -1L
        var rejected: Result.Failure? = null
        return native.events().map { event ->
            val typed = listOfNotNull(event.snapshot, (event.terminal as? Result.Success)?.value)
            if (rejected == null && (event.operationId != id || event.sequence <= sequence ||
                    event.outputs.any { !validReceipt(it) || it.target !in targets || it.producer != id } ||
                    typed.any { it.id != id || reports.reconcile(request, it) is Result.Failure })) {
                rejected = testFailure("testing.run-evidence", "The returned test evidence does not match the current run.")
            }
            sequence = event.sequence
            val failure = rejected
            if (failure == null) event else event.copy(
                operationId = id,
                phase = OperationPhase.FAILED,
                outputs = emptyList(),
                diagnostics = event.diagnostics + failure.diagnostics,
                terminal = failure.takeIf { event.terminal != null },
                snapshot = null,
            )
        }
    }

    companion object {
        fun rejected(failure: Result.Failure): Operation<TestRunResult> = object : Operation<TestRunResult> {
            override val id = UUID.randomUUID().toString()

            override fun events(): Stream<OperationEvent<TestRunResult>> = Stream.of(
                OperationEvent(id, 0, "testing.run", OperationPhase.FAILED, null, emptyList(), failure.diagnostics, failure),
            )

            override fun cancel(): Result<Unit> = Result.success(Unit)
        }
    }
}
