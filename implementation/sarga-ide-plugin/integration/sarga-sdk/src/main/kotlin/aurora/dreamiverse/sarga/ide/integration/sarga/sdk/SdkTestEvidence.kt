package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RetainedTestMatrix
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SavedTestAttempt
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SavedTestCell
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestMatrixQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestRetryReview
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ComparisonView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ResultComparison
import com.fasterxml.jackson.databind.JsonNode

/** Compares metrics only from the two exact SDK receipts submitted by the editor. */
internal class SdkTestEvidence(
    private val channel: SdkConnection,
) {
    private val saved = SdkSavedReceipts(channel)

    fun openMatrix(query: TestMatrixQuery): Result<RetainedTestMatrix> = try {
        val scope = query.matrixReceipt.target?.let(saved::scope)
        if (scope == null || query.matrixReceipt.receiptId == null || query.matrixReceipt.format != "sarga-test-matrix") {
            sdkFailure("testing.matrix-selection", "Select an exact retained test matrix receipt.")
        } else {
            val payload = buildMap {
                put("matrixReceipt", mapOf("receiptId" to query.matrixReceipt.receiptId, "digest" to query.matrixReceipt.identity))
                put("retryPlan", query.retryPlan)
                put("limit", query.limit)
                query.cellId?.let { put("cellId", it) }
                query.cursor?.let { put("cursor", it) }
            }
            when (val reply = channel.ideAt(scope.root).projectRequests(scope.target).query("tests.matrices.open", payload)) {
                is Result.Failure -> reply
                is Result.Success -> Result.success(retainedMatrix(scope, query, reply.value))
            }
        }
    } catch (failure: Exception) {
        sdkFailure("sdk.test-matrix", failure, "The selected SDK could not reopen the retained test matrix.")
    }

    private fun retainedMatrix(scope: SdkBuildScope, query: TestMatrixQuery, row: JsonNode): RetainedTestMatrix {
        val matrix = sdkIdeText(row, "matrixId")
        val revision = sdkIdeText(row, "selectionRevision")
        val receipt = row.required("matrixReceipt")
        require(sdkIdeText(receipt, "receiptId") == query.matrixReceipt.receiptId &&
            sdkIdeText(receipt, "digest") == query.matrixReceipt.identity && sdkIdeText(receipt, "operationId") == matrix)
        val original = row.required("originalSelection")
        require(sdkIdeText(original, "selectionRevision") == revision)
        val target = checkNotNull(query.matrixReceipt.target)
        val cells = row.items("cells").map { cell ->
            val id = sdkIdeText(cell, "cellId")
            val retry = cell.required("retryEligible")
            require(retry.isBoolean && (query.cellId == null || query.cellId == id))
            val attempts = cell.items("attempts")
            val last = attempts.last().required("outcome")
            val suite = sdkIdeText(last, "suiteId")
            val caseId = sdkIdeText(last, "caseId")
            val role = sdkIdeText(last, "roleId")
            val destination = sdkIdeText(last, "destinationId")
            SavedTestCell(id, suite, caseId, role, destination, attempts.map { attempt ->
                val result = attempt.required("outcome")
                val operation = sdkIdeText(attempt, "operationId")
                require(sdkIdeText(result, "cellId") == id && sdkIdeText(result, "caseId") == caseId &&
                    sdkIdeText(result, "suiteId") == suite && sdkIdeText(result, "roleId") == role &&
                    sdkIdeText(result, "destinationId") == destination)
                val evidence = result.items("receipts").map { record ->
                    require(sdkIdeText(record, "operationId") == operation)
                    SdkReceiptRecord(record, scope, "current").summary(target, emptyList()).ref
                }
                SavedTestAttempt(sdkIdeText(attempt, "attemptId"), operation, sdkIdeText(result, "status"), evidence,
                    sdkIdeDiagnostics(result))
            }, retry.booleanValue())
        }
        require(cells.size <= query.limit && (query.cellId == null || cells.size == 1))
        val retry = row.get("retryPlan")?.let { plan ->
            require(query.retryPlan && cells.single().retryEligible)
            TestRetryReview(sdkIdeText(plan, "planId"), sdkIdeText(plan, "planRevision"))
        }
        val build = original.required("build")
        return RetainedTestMatrix(matrix, revision, query.matrixReceipt, sdkIdeText(build, "receiptId"), sdkIdeText(build, "digest"),
            sdkIdeText(original, "toolchainId"), sdkIdeText(original, "toolchainRevision"), original.strings("roleIds"),
            original.strings("destinationIds"), sdkIdeText(original, "mode"), cells, row.path("nextCursor").textValue(), retry,
            sdkIdeDiagnostics(row, "retryPrerequisites"))
    }

    @Suppress("TooGenericExceptionCaught")
    fun compare(request: ResultComparison): Result<ComparisonView> =
        try {
            val target = request.before.target
            val scope = target?.let(saved::scope)
            if (scope == null || !sharesInventory(request)) {
                channel.unsupported("structured test or performance evidence comparison")
            } else {
                compare(scope, request)
            }
        } catch (failure: Exception) {
            sdkFailure("sdk.evidence", failure, "The selected SDK could not compare these receipts.")
        }

    private fun sharesInventory(request: ResultComparison): Boolean {
        val before = request.before.target
        val after = request.after.target
        val ids = listOfNotNull(request.before.receiptId, request.after.receiptId)
        return before != null && after != null && ids.distinct().size == 2 &&
            before.workspace.root == after.workspace.root && before.sdk == after.sdk &&
            before.module == after.module && before.target == after.target
    }

    private fun compare(
        scope: SdkBuildScope,
        request: ResultComparison,
    ): Result<ComparisonView> {
        val selected = listOf(request.before, request.after)
        val requests = channel.ideAt(scope.root).projectRequests(scope.target)
        return when (
            val reply =
                requests.query(
                    "evidence.compare",
                    mapOf("receiptIds" to selected.map { it.receiptId }),
                )
        ) {
            is Result.Failure -> reply
            is Result.Success -> Result.success(decode(scope, request, reply.value))
        }
    }

    private fun decode(
        scope: SdkBuildScope,
        request: ResultComparison,
        reply: JsonNode,
    ): ComparisonView {
        val selected = listOf(request.before, request.after)
        val receipts = reply.items("receipts").toList()
        require(
            receipts.size == selected.size &&
                receipts.zip(selected).all { (row, ref) ->
                    sameReceipt(scope, row, ref)
                },
        ) {
            "Sarga compared a different receipt revision."
        }
        val metrics = reply.items("metrics").toList()
        val changes =
            metrics.associate { row ->
                require(
                    sdkIdeText(row, "baselineId") == request.before.receiptId &&
                        sdkIdeText(row, "candidateId") == request.after.receiptId,
                ) { "Sarga returned a metric for another receipt pair." }
                val key = sdkIdeText(row, "metricId")
                val unit =
                    row
                        .path("unit")
                        .textValue()
                        ?.let { " $it" }
                        .orEmpty()
                val before = row.path("baseline").textValue() ?: "unreported"
                val after = row.path("candidate").textValue() ?: "unreported"
                val delta =
                    row
                        .path("delta")
                        .textValue()
                        ?.let { " (Δ $it$unit)" }
                        .orEmpty()
                key to "$before$unit → $after$unit$delta"
            }
        require(changes.size == metrics.size) { "Sarga repeated a comparison metric." }
        val diagnostics =
            metrics.mapNotNull { row ->
                val reasons = row.strings("incompatibilities")
                reasons.takeIf { it.isNotEmpty() }?.let {
                    sdkDiagnostic("testing.metric-unavailable", "${sdkIdeText(row, "metricId")}: ${it.joinToString()}")
                        .copy(severity = "info")
                }
            }
        val empty =
            if (metrics.isEmpty()) {
                listOf(
                    sdkDiagnostic(
                        "testing.no-published-metrics",
                        "The selected SDK receipts publish no measured metrics.",
                    ).copy(severity = "info"),
                )
            } else {
                emptyList()
            }
        return ComparisonView(request.before, request.after, provenance(receipts) + changes, diagnostics + empty)
    }

    private fun provenance(receipts: List<JsonNode>): Map<String, String> {
        val measurements = receipts.map { it.path("receipt").path("measurements") }
        val fields = listOf("platform", "device", "hardware", "roleId", "inputDigest", "settings")
        return buildMap {
            for (field in fields) {
                val before = measurements[0].get(field)?.asTextValue()
                val after = measurements[1].get(field)?.asTextValue()
                if (before != null || after != null) {
                    put("measurement.$field", "${before ?: "unreported"} → ${after ?: "unreported"}")
                }
            }
        }
    }

    private fun JsonNode.asTextValue(): String? =
        if (isNull) {
            null
        } else if (isTextual) {
            textValue()
        } else {
            toString()
        }

    private fun sameReceipt(
        scope: SdkBuildScope,
        row: JsonNode,
        ref: ArtefactRef,
    ): Boolean {
        val parsed =
            SdkReceiptRecord(row.required("receipt"), scope, sdkIdeText(row, "availability"))
                .summary(checkNotNull(ref.target), listOf(ref))
                .ref
        return parsed.receiptId == ref.receiptId && parsed.identity == ref.identity && parsed.uri == ref.uri &&
            parsed.format == ref.format
    }
}
