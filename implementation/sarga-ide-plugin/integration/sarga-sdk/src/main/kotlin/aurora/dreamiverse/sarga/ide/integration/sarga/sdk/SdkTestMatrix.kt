package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.NativeTestAssertion
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.NativeTestCell
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestCaseResult
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestRunRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestRunResult
import com.fasterxml.jackson.databind.JsonNode
import java.net.URI
import java.nio.file.Path
import java.time.Duration

/** Preserves native matrix and cell identities and associates only receipts from the selected build. */
internal class SdkTestMatrix(
    private val scope: SdkBuildScope,
    private val request: TestRunRequest,
    private val selection: ReviewedTestMatrix,
) {
    fun observe(
        operation: SdkOperation<TestRunResult>,
        native: SdkIdeOperation,
        prior: NativeTestCell?,
    ): Result<TestRunResult> {
        operation.cancelThrough(native::cancel)
        val terminal =
            native.observe { record ->
                operation.publish(
                    sdkIdeText(record, "stageId"),
                    phase(sdkIdeText(record, "state")),
                    diagnostics = sdkIdeDiagnostics(record),
                )
            }
        val state = sdkIdeText(terminal, "status")
        val diagnostics = sdkIdeDiagnostics(terminal)
        val evidence =
            terminal.get("result")?.let {
                val matrix = decode(it, native.id, operation.id, prior)
                matrix.copy(diagnostics = (matrix.diagnostics + diagnostics).distinct())
            }
        val result =
            when {
                state == "ok" && evidence != null -> Result.success(evidence)
                state == "ok" -> sdkFailure("testing.matrix-evidence", "The SDK omitted the test matrix result.")
                diagnostics.isNotEmpty() -> Result.failure(diagnostics)
                state == "cancelled" -> sdkCancelled()
                else -> sdkFailure("testing.native-failed", "The SDK test matrix failed.")
            }
        val outputs =
            evidence
                ?.cases
                .orEmpty()
                .flatMap { it.evidence }
                .plus(listOfNotNull(evidence?.matrixReceipt))
                .distinct()
        if (evidence != null && result is Result.Failure) {
            operation.publish("testing.evidence", OperationPhase.RUNNING, snapshot = evidence, outputs = outputs)
        }
        val phase =
            when {
                state == "cancelled" -> OperationPhase.CANCELLED
                result is Result.Success -> OperationPhase.COMPLETED
                else -> OperationPhase.FAILED
            }
        operation.finishNative(phase, result, outputs, (result as? Result.Failure)?.diagnostics.orEmpty())
        return result
    }

    private fun decode(
        matrix: JsonNode,
        nativeId: String,
        operationId: String,
        prior: NativeTestCell?,
    ): TestRunResult {
        val pins =
            mapOf(
                "matrixId" to nativeId,
                "selectionRevision" to selection.revision,
                "buildReceiptId" to selection.build.receiptId,
                "buildDigest" to selection.build.identity,
            )
        require(pins.all { (key, value) -> sdkIdeText(matrix, key) == value }) {
            "Sarga reported a different test matrix selection."
        }
        val retryOf = matrix.path("retryOf").textValue()
        require(retryOf == prior?.matrixId) { "Sarga reported a retry of another matrix." }
        val target = request.cases.first().target
        val matrixReceipt = matrix.get("matrixReceipt")?.let { row ->
            require(sdkIdeText(row, "format") == "sarga-test-matrix" &&
                sdkIdeText(row, "stageId") == "test-matrix" && sdkIdeText(row, "operationId") == nativeId &&
                selection.build.receiptId in row.strings("dependencyReceiptIds"))
            SdkReceiptRecord(row, scope, "current").summary(target, emptyList()).ref.copy(producer = operationId)
        }
        val cells = matrix.items("cells").map { cell(it, nativeId, operationId, retryOf, matrixReceipt) }
        val expected = request.cases.size.toLong() * selection.roles.size * request.destinations.size
        val coordinates = cells.map { Triple(it.test.id, it.destination.id, it.native?.roleId) }
        require(cells.size.toLong() == expected && coordinates.distinct().size == cells.size) {
            "Sarga returned an incomplete or repeated matrix cell selection."
        }
        prior?.let {
            require(cells.singleOrNull()?.native?.cellId == it.cellId) {
                "Sarga retried another test cell."
            }
        }
        return TestRunResult(operationId, request, cells, cells.flatMap { it.diagnostics }.distinct(), matrixReceipt)
    }

    private fun cell(
        row: JsonNode,
        nativeId: String,
        operationId: String,
        retryOf: String?,
        matrixReceipt: ArtefactRef?,
    ): TestCaseResult {
        val test =
            request.cases.single {
                it.id == sdkIdeText(row, "caseId") && it.suite == sdkIdeText(row, "suiteId")
            }
        val destination = request.destinations.single { it.id == sdkIdeText(row, "destinationId") }
        val role = sdkIdeText(row, "roleId")
        require(role in selection.roles) { "Sarga returned a different test role." }
        val state = sdkIdeText(row, "status")
        phase(state)
        val evidence = row.items("receipts").map { receipt(it, test.target, nativeId, operationId) }
        val assertions =
            row.items("assertions").map { claim ->
                val passed = claim.required("passed")
                require(passed.isBoolean) { "Sarga returned an invalid assertion result." }
                NativeTestAssertion(sdkIdeText(claim, "id"), passed.booleanValue(), claim.path("message").textValue(),
                    claim.path("source").path("file").textValue(), claim.path("source").path("line").takeIf(JsonNode::isInt)?.intValue())
            }
        val cell =
            NativeTestCell(
                nativeId,
                sdkIdeText(row, "cellId"),
                selection.revision,
                role,
                selection.mode,
                retryOf,
                assertions,
                row.strings("logs").map(::URI).filter { log -> insideTestReceipt(log, evidence) },
                matrixReceipt,
            )
        val elapsed =
            row.get("elapsedMillis")?.let {
                require(it.isIntegralNumber && it.canConvertToLong() && it.longValue() >= 0) {
                    "Sarga returned an invalid test duration."
                }
                Duration.ofMillis(it.longValue())
            }
        return TestCaseResult(
            test,
            null,
            destination,
            state,
            elapsed,
            sdkIdeDiagnostics(row),
            evidence,
            build = selection.build,
            native = cell,
        )
    }

    private fun receipt(
        row: JsonNode,
        target: TargetRef,
        nativeId: String,
        operationId: String,
    ): ArtefactRef {
        val receipt = SdkReceiptRecord(row, scope, "current").summary(target, emptyList())
        require(
            receipt.ref.nativeOperationId == nativeId &&
                receipt.ref.format == "sarga-test-cell" &&
                selection.build.receiptId in receipt.dependencyReceiptIds,
        ) { "Sarga returned test evidence from another matrix or build." }
        return receipt.ref.copy(producer = operationId)
    }

    private fun insideTestReceipt(
        log: URI,
        receipts: List<ArtefactRef>,
    ): Boolean {
        if (log.scheme != "file") return false
        val path = Path.of(log)
        return path == path.normalize() && receipts.any { it.uri.scheme == "file" && path.startsWith(Path.of(it.uri)) }
    }

    private fun phase(state: String): OperationPhase =
        when (state) {
            "started" -> OperationPhase.RUNNING
            "passed", "observed" -> OperationPhase.COMPLETED
            "failed", "infrastructureFailed" -> OperationPhase.FAILED
            "skipped", "unexecuted" -> OperationPhase.SKIPPED
            "cancelled" -> OperationPhase.CANCELLED
            else -> error("Sarga returned an unknown test matrix state.")
        }
}
