package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ComparisonView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ResultComparison
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestCaseRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestCaseResult
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestRunRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestRunResult
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicReference

@Service(Service.Level.PROJECT)
internal class IntellijTesting(
    private val project: Project,
) {
    private val requests get() = project.service<IntellijRequests>()
    private val views get() = project.service<IntellijEvidenceViews>()
    private val selection get() = IntellijTestSelection(requests)

    suspend fun contextual(
        action: String,
        candidate: IntellijActionCandidate,
    ) {
        candidate.diagnostic?.let { error(it.description()) }
        when (action) {
            "test.run" -> {
                runTarget(checkNotNull(candidate.target) { "Select the exact Sarga test target." })
            }

            "test.run-case", "test.run-suite" -> {
                val context = checkNotNull(candidate.workflow?.test) { "Select the exact test case or suite." }
                check(context.suite == (action == "test.run-suite")) { "The selected test scope changed." }
                runSelected(context)
            }

            "test.results", "test.retry" -> {
                val cell = checkNotNull(candidate.workflow?.testResult)
                if (action == "test.retry") {
                    check(cell.status in retryableTestStatuses) { "Select a failed or interrupted Sarga test cell." }
                }
                showRetained(listOf(cell), cell.native?.matrixReceipt)
            }

            "test.compare" -> {
                val cell = checkNotNull(candidate.workflow?.testResult)
                compare(
                    checkNotNull(cell.native?.matrixReceipt ?: cell.evidence.firstOrNull()) {
                        "This cell has no saved result to compare."
                    },
                )
            }
        }
    }

    private suspend fun runTarget(target: TargetRef) {
        val discovered =
            runCatching { selection.discover(target) }
                .getOrElse { failure ->
                    if (failure is CancellationException || failure is Error) throw failure
                    views.editorText("Sarga Run", failure.message ?: "Sarga could not discover tests.")
                    null
                } ?: return
        val (build, cases) = discovered
        showSelection(target, build, cases)
    }

    private suspend fun showSelection(
        target: TargetRef,
        build: ArtefactRef?,
        cases: List<TestCaseRef>,
    ) {
        if (cases.isEmpty()) {
            views.editorText("Sarga Run", "No tests in this scope.")
            return
        }
        openView(cases) { selected, pane ->
            val current = selection.catalogue(target, build)
            check(current.containsAll(selected)) { "The selected test catalogue changed. Discover its tests again." }
            for (test in selected) {
                try {
                    val prepared = selection.prepare(test, build) ?: continue
                    reviewRun(prepared.test, prepared, pane)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    pane.report(message = "${test.id} · ${failure.message ?: "Sarga did not report an outcome."}")
                }
            }
        }
    }

    private suspend fun openView(
        cases: List<TestCaseRef>,
        compare: (suspend () -> Unit)? = null,
        submit: (suspend (List<TestCaseRef>, IntellijTestRunView) -> Unit)? = null,
    ): IntellijTestRunView =
        withContext(Dispatchers.EDT) {
            val view =
                IntellijTestRunView(
                    cases,
                    requests,
                    views,
                    project.service<IntellijScopedResults>()::openFromInventory,
                    { cell, pane -> reviewRetry(cell.test.target, cell, pane) },
                    compare,
                    submit,
                )
            views.openEditor("Sarga Run", view.component)
            view
        }

    private suspend fun runSelected(context: IntellijContextTestSelection) {
        val test = context.test
        val build = context.build?.build
        check(
            context.build == null || context.build.target == test.target,
        ) { "The test build belongs to a different target." }
        val catalogue = selection.catalogue(test.target, build)
        val exact =
            checkNotNull(
                catalogue.singleOrNull { candidate ->
                    candidate.target == test.target && candidate.id == test.id && candidate.suite == test.suite &&
                        candidate.native?.catalogueRevision == test.native?.catalogueRevision
                },
            ) { "The selected test catalogue changed. Discover its tests again." }
        val cases = if (context.suite) catalogue.filter { it.suite == exact.suite } else listOf(exact)
        showSelection(test.target, build, cases)
    }

    suspend fun matrix(ref: ArtefactRef) {
        check(ref.receiptId != null) { "Select the exact saved test matrix." }
        val cells =
            try {
                requests.query<List<TestCaseResult>>(ref, SargaWorkflowServer::retainedTests)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: IllegalStateException) {
                showRetained(emptyList(), ref, failure.message ?: "Sarga could not open the retained test cells.")
                return
            }
        showRetained(cells, ref, if (cells.isEmpty()) "No recorded cases in this test matrix." else null)
    }

    private suspend fun showRetained(
        cells: List<TestCaseResult>,
        matrix: ArtefactRef?,
        message: String? = null,
    ) {
        val view = openView(cells.map(TestCaseResult::test), compare = matrix?.let { ref -> { compare(ref) } })
        view.showRetained(matrix?.let { "${it.receiptId} · ${it.identity} · ${it.uri}" }, cells, message)
    }

    private suspend fun compare(before: ArtefactRef) {
        val target = checkNotNull(before.target) { "The saved test result does not identify a target." }
        val peers =
            readSavedArtefacts(requests, target, before.format)
                .filter { it.isAvailable() && it.ref.target == target }
                .map { it.ref }
                .filter { if (before.receiptId != null) it.receiptId != before.receiptId else it.uri != before.uri }
        check(peers.isNotEmpty()) { "No other saved Sarga test result is available for this target and format." }
        val after =
            requests.choose("Compare Sarga Test Results", peers) { "${it.receiptId ?: it.identity} · ${it.uri}" }
                ?: return
        val comparison =
            requests.query<ComparisonView>(
                ResultComparison(before, after, "test"),
                SargaWorkflowServer::compareTests,
            )
        check(
            comparison.before == before && comparison.after == after,
        ) { "Sarga returned a different comparison selection." }
        val lines =
            listOf(
                "Before · ${before.receiptId ?: before.identity}",
                "After · ${after.receiptId ?: after.identity}",
            ) +
                comparison.differences.map { (field, value) -> "$field · $value" } +
                comparison.diagnostics.map(Diagnostic::description)
        views.show("Sarga Test Comparison", lines.joinToString("\n"))
    }

    private suspend fun reviewRetry(
        target: TargetRef,
        choice: TestCaseResult,
        pane: IntellijTestRunView,
    ) {
        check(choice.status in retryableTestStatuses) { "Select a failed or interrupted Sarga test cell." }
        val detail =
            listOfNotNull(
                choice.test.id,
                choice.destination.id,
                choice.native?.roleId,
                choice.native?.cellId,
                choice.native?.choice?.toolchainId,
                choice.native?.matrixReceipt?.let { "Matrix · ${it.receiptId} · ${it.identity}" },
                choice.native?.selectionRevision,
                choice.build?.identity,
            ).joinToString("\n")
        val grant =
            requests.review(
                target.workspace,
                "testing.run",
                target.graphFingerprint,
                "Retry this Sarga test cell?\n$detail",
            )
        if (grant != null) {
            execute(
                Confirmed(choice, grant),
                SargaWorkflowServer::rerunTest,
                pane,
            )
        }
    }

    private suspend fun reviewRun(
        test: TestCaseRef,
        selection: IntellijReviewedTest,
        pane: IntellijTestRunView,
    ) {
        val target = test.target
        val detail =
            listOfNotNull(
                "${test.suite} · ${test.id}",
                selection.build?.identity,
                selection.choice?.let { "${it.toolchainId} · ${it.toolchainRevision}" },
                selection.choice?.evidenceMode,
                selection.choice?.roleIds?.joinToString(),
                selection.destinations.joinToString { "${it.id} · ${it.platform} · ${it.architecture}" },
            ).filter(String::isNotBlank).joinToString("\n")
        val grant =
            requests.review(
                target.workspace,
                "testing.run",
                target.graphFingerprint,
                "Run this Sarga test?\n$detail",
            )
        if (grant != null) {
            val request =
                TestRunRequest(
                    listOf(test),
                    selection.build,
                    selection.destinations,
                    grant,
                    selection.choice?.evidenceMode,
                    selection.choice?.roleIds.orEmpty(),
                    listOfNotNull(selection.choice?.choiceId),
                )
            execute(request, SargaWorkflowServer::runTests, pane)
        }
    }

    private suspend fun execute(
        request: Any,
        send: SargaWorkflowServer.(JsonElement) -> CompletableFuture<JsonObject>,
        pane: IntellijTestRunView,
    ) {
        val partial = AtomicReference<TestRunResult?>()
        try {
            val result =
                requests.run<TestRunResult>("Run Sarga Test", request, {
                    val snapshot = it.snapshot?.let { value -> decode<TestRunResult>(value) }
                    if (snapshot != null) partial.set(snapshot)
                    pane.report(it, snapshot)
                }, send)
            pane.report(result = result)
            partial.set(null)
        } finally {
            withContext(NonCancellable) {
                val last = partial.get()
                if (last != null && !project.isDisposed) {
                    pane.report(result = last)
                }
            }
        }
    }

    companion object {
        private val actions =
            setOf("test.run", "test.run-case", "test.run-suite", "test.results", "test.compare", "test.retry")

        fun supports(action: String): Boolean = action in actions
    }
}

private fun cellLabel(cell: TestCaseResult): String =
    listOfNotNull(
        cell.test.suite,
        cell.test.id,
        cell.destination.id,
        cell.native?.roleId,
        cell.status,
    ).joinToString(" · ")

internal fun describeTestCell(cell: TestCaseResult): String =
    buildList {
        add(cellLabel(cell))
        cell.native?.let {
            add("Cell · ${it.cellId} · ${it.selectionRevision}")
            it.matrixReceipt?.let { ref -> add("Matrix · ${ref.receiptId} · ${ref.identity}") }
            it.assertions.orEmpty().forEach { assertion ->
                val status = if (assertion.passed) "Passed" else "Failed"
                add("$status · ${assertion.id} · ${assertion.message.orEmpty()}")
            }
            it.logs.orEmpty().forEach { log -> add("Log · $log") }
        }
        cell.duration?.let { add("Duration · $it") }
        cell.build?.let { add("Build · ${it.receiptId} · ${it.identity}") }
        cell.diagnostics.orEmpty().forEach { add(it.description()) }
        cell.evidence.orEmpty().forEach { add("${it.format} · ${it.receiptId ?: it.identity} · ${it.uri}") }
    }.joinToString("\n")

internal val retryableTestStatuses = setOf("failed", "skipped", "cancelled", "not-run", "unreported", "observed")
