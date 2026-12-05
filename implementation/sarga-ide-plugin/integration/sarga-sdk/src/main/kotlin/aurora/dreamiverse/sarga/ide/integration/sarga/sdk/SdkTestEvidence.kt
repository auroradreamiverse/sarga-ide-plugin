package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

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
