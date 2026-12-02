package aurora.dreamiverse.sarga.ide.service.verification.testing

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildOutput
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Duration
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationEvent
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunDestination
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestCaseRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestCaseResult
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestRunRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestRunResult
import java.util.stream.Stream

/** Projects observed Gradle task evidence without inventing a native assertion report. */
internal class GradleTestOperation(
    private val native: Operation<BuildOutput>,
    private val selection: TestRunRequest,
    private val test: TestCaseRef,
    private val destination: RunDestination,
    private val task: String,
) : Operation<TestRunResult> {
    override val id: String get() = native.id

    override fun cancel(): Result<Unit> = native.cancel()

    override fun events(): Stream<OperationEvent<TestRunResult>> {
        var state: OperationPhase? = null
        var duration: Duration? = null
        val logs = linkedSetOf<ArtefactRef>()
        val diagnostics = linkedSetOf<Diagnostic>()
        return native.events().map { event ->
            val receipts = event.outputs.filter { validReceipt(it) && it.target == test.target && it.producer == id }
            logs.addAll(receipts)
            diagnostics.addAll(event.diagnostics)
            if (event.stage == task && event.terminal == null && event.phase in taskOutcomes) {
                state = event.phase
                duration = event.elapsed
            }
            val terminal = event.terminal
            if (terminal is Result.Failure) diagnostics.addAll(terminal.diagnostics)
            val snapshot = terminal?.let { result(state, duration, event.phase, diagnostics, logs) }
            val outcome = when (terminal) {
                is Result.Success -> Result.success(checkNotNull(snapshot))
                is Result.Failure -> terminal
                null -> null
            }
            OperationEvent(id, event.sequence, event.stage, event.phase, event.progress, receipts, event.diagnostics,
                outcome, snapshot, event.elapsed)
        }
    }

    private companion object {
        val taskOutcomes = setOf(OperationPhase.COMPLETED, OperationPhase.FAILED, OperationPhase.SKIPPED, OperationPhase.REUSED)
    }

    private fun result(
        taskPhase: OperationPhase?,
        elapsed: Duration?,
        phase: OperationPhase,
        diagnostics: Set<Diagnostic>,
        receipts: Set<ArtefactRef>,
    ): TestRunResult {
        val outcome = when {
            phase == OperationPhase.CANCELLED -> "cancelled"
            taskPhase == OperationPhase.SKIPPED -> "skipped"
            taskPhase == null -> "not-run"
            else -> "unreported"
        }
        val details = if (outcome == "unreported") diagnostics + testDiagnostic(
            "testing.report-unavailable", "Gradle reported the task outcome. The SDK did not publish individual test results.", "info",
        ) else diagnostics
        val case = TestCaseResult(test, null, destination, outcome, elapsed, details.toList(), receipts.toList(), taskPhase)
        return TestRunResult(id, selection, listOf(case), details.toList())
    }
}
