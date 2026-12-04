package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.NativeTestCell
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestCaseRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestCaseResult
import com.fasterxml.jackson.databind.JsonNode

/** Reopens retryable cells from the SDK's verified matrix in a fresh session. */
internal class SdkRetainedTests(
    private val saved: SdkSavedReceipts,
    private val catalogue: SdkTestCatalogue,
    private val requests: SdkIdeRequests,
    private val scope: SdkBuildScope,
) {
    fun open(matrix: ArtefactRef): Result<List<TestCaseResult>> =
        when (val page = pages(matrix)) {
            is Result.Failure -> {
                page
            }

            is Result.Success -> {
                if (page.value.cells.isEmpty()) {
                    page.value.changedCell?.let { changedCell(matrix, it) } ?: Result.success(emptyList())
                } else {
                    project(matrix, page.value)
                }
            }
        }

    private fun pages(matrix: ArtefactRef): Result<RetainedPage> {
        val receipt = checkNotNull(matrix.receiptId)
        val pin = mapOf("receiptId" to receipt, "digest" to matrix.identity)
        val cells = mutableListOf<JsonNode>()
        val cursors = mutableSetOf<String>()
        var original: JsonNode? = null
        var cursor: String? = null
        var changed: String? = null
        do {
            val reply =
                requests.query(
                    "tests.matrices.open",
                    mapOf("matrixReceipt" to pin) + listOfNotNull(cursor?.let { "cursor" to it }),
                )
            val page =
                when (reply) {
                    is Result.Failure -> return reply
                    is Result.Success -> reply.value
                }
            val archived = page.required("matrixReceipt")
            require(sdkIdeText(archived, "receiptId") == receipt && sdkIdeText(archived, "digest") == matrix.identity) {
                "Sarga returned a different retained matrix."
            }
            val selection = page.required("originalSelection")
            require(
                original == null || original == selection,
            ) { "Sarga changed the retained test selection during paging." }
            original = selection
            val entries = page.items("cells")
            cells += entries.filter { it.path("retryEligible").booleanValue() }
            if (changed == null) {
                changed =
                    entries
                        .firstOrNull {
                            sdkIdeText(it.items("attempts").last().required("outcome"), "status") in interrupted
                        }?.let { sdkIdeText(it, "cellId") }
            }
            cursor = page.path("nextCursor").textValue()
            require(cursor == null || cursors.add(cursor)) { "Sarga repeated a retained matrix page." }
        } while (cursor != null)
        require(
            cells.distinctBy { sdkIdeText(it, "cellId") }.size == cells.size,
        ) { "Sarga repeated a retained test cell." }
        return Result.success(RetainedPage(checkNotNull(original), cells, changed))
    }

    private fun changedCell(
        matrix: ArtefactRef,
        cellId: String,
    ): Result<List<TestCaseResult>> {
        val pin = mapOf("receiptId" to checkNotNull(matrix.receiptId), "digest" to matrix.identity)
        val query = mapOf("matrixReceipt" to pin, "cellId" to cellId, "retryPlan" to true)
        return when (val reply = requests.query("tests.matrices.open", query)) {
            is Result.Failure -> {
                reply
            }

            is Result.Success -> {
                val reasons = sdkIdeDiagnostics(reply.value, "retryPrerequisites")
                if (reasons.isEmpty()) Result.success(emptyList()) else Result.failure(reasons)
            }
        }
    }

    private fun project(
        matrix: ArtefactRef,
        page: RetainedPage,
    ): Result<List<TestCaseResult>> {
        val pin = page.selection.required("build")
        val build =
            when (val resolved = saved.resolve(scope, sdkIdeText(pin, "receiptId"), sdkIdeText(pin, "digest"))) {
                is Result.Failure -> return resolved
                is Result.Success -> resolved.value
            }
        return when (val cases = catalogue.discover(scope.target, build)) {
            is Result.Failure -> cases
            is Result.Success -> Result.success(page.cells.map { cell(matrix, build, page.selection, it, cases.value) })
        }
    }

    private fun cell(
        matrix: ArtefactRef,
        build: ArtefactRef,
        selection: JsonNode,
        retained: JsonNode,
        cases: List<TestCaseRef>,
    ): TestCaseResult {
        val attempt = retained.items("attempts").last()
        val row = attempt.required("outcome")
        val test = cases.single { it.id == sdkIdeText(row, "caseId") && it.suite == sdkIdeText(row, "suiteId") }
        val native = checkNotNull(test.native)
        val revision = sdkIdeText(selection, "selectionRevision")
        require(native.catalogueRevision == revision) { "The retained test no longer matches the SDK catalogue." }
        val destination = native.destinations.single { it.id == sdkIdeText(row, "destinationId") }
        val role = sdkIdeText(row, "roleId")
        val choice =
            native.cellChoices.single {
                it.choiceId in selection.strings("choiceIds") && it.destinationId == destination.id &&
                    role in it.roleIds
            }
        val evidence =
            row.items("receipts").map {
                val receipt = SdkReceiptRecord(it, scope, "current").summary(scope.target, emptyList())
                require(
                    receipt.ref.format == "sarga-test-cell" &&
                        receipt.ref.nativeOperationId == sdkIdeText(attempt, "operationId") &&
                        build.receiptId in receipt.dependencyReceiptIds,
                ) { "Sarga returned evidence for another retained attempt or build." }
                receipt.ref
            }
        val nativeCell =
            NativeTestCell(
                checkNotNull(matrix.nativeOperationId),
                sdkIdeText(retained, "cellId"),
                revision,
                role,
                sdkIdeText(selection, "mode"),
                null,
                sdkTestAssertions(row),
                sdkTestLogs(row, evidence),
                matrix,
                choice,
            )
        return TestCaseResult(
            test,
            null,
            destination,
            sdkIdeText(row, "status"),
            sdkTestDuration(row),
            sdkIdeDiagnostics(row),
            evidence,
            build = build,
            native = nativeCell,
        )
    }

    private data class RetainedPage(
        val selection: JsonNode,
        val cells: List<JsonNode>,
        val changedCell: String?,
    )

    private companion object {
        val interrupted = setOf("failed", "cancelled")
    }
}
