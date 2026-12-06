package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ComparisonView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ResultComparison
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunDestination
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestCaseRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestCaseResult
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestRunRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestRunResult
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.intellij.execution.Executor
import com.intellij.execution.configurations.RunProfile
import com.intellij.execution.executors.DefaultRunExecutor
import com.intellij.execution.process.ProcessOutputTypes
import com.intellij.execution.runners.ExecutionEnvironment
import com.intellij.execution.testframework.sm.SMTestRunnerConnectionUtil
import com.intellij.execution.testframework.sm.runner.SMTRunnerConsoleProperties
import com.intellij.execution.testframework.sm.runner.SMTestProxy
import com.intellij.execution.ui.RunContentDescriptor
import com.intellij.execution.ui.RunContentManager
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.vfs.VirtualFile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference

@Service(Service.Level.PROJECT)
internal class IntellijTesting(
    private val project: Project,
) {
    private val requests get() = project.service<IntellijRequests>()
    private val projects get() = project.service<IntellijProjectActions>()
    private val views get() = project.service<IntellijEvidenceViews>()
    private val selection get() = IntellijTestSelection(requests)

    private val outcomes = ConcurrentHashMap<TargetRef, List<TestCaseResult>>()

    suspend fun run(file: VirtualFile?) {
        val target = projects.activeTarget(file) ?: return
        runTarget(target)
    }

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

            "test.results" -> {
                showCell(checkNotNull(candidate.workflow?.testResult))
            }

            "test.compare" -> {
                val cell = checkNotNull(candidate.workflow?.testResult)
                compare(
                    checkNotNull(cell.native?.matrixReceipt ?: cell.evidence.firstOrNull()) {
                        "This cell has no saved result to compare."
                    },
                )
            }

            "test.retry" -> {
                val cell = checkNotNull(candidate.workflow?.testResult)
                reviewRetry(cell.test.target, cell)
            }
        }
    }

    private suspend fun runTarget(target: TargetRef) {
        val prepared = selection.select(target) ?: return
        reviewRun(prepared.test, prepared)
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
        if (!context.suite) {
            val prepared = selection.prepare(exact, build) ?: return
            reviewRun(prepared.test, prepared)
            return
        }
        val cases = catalogue.filter { it.target == exact.target && it.suite == exact.suite }
        val failures = mutableListOf<String>()
        for (case in cases) {
            try {
                val prepared = selection.prepare(case, build) ?: continue
                reviewRun(prepared.test, prepared)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                failures.add("${case.id} · ${failure.message ?: "Sarga did not report an outcome."}")
            }
        }
        if (failures.isNotEmpty()) {
            views.show("Sarga Test Suite · ${exact.suite}", failures.joinToString("\n"))
        }
    }

    suspend fun matrix(ref: ArtefactRef) {
        check(ref.receiptId != null) { "Select the exact saved test matrix." }
        val details = mutableListOf("Matrix · ${ref.receiptId} · ${ref.identity}", ref.uri.toString())
        val cells =
            try {
                requests.query<List<TestCaseResult>>(ref, SargaWorkflowServer::retainedTests)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                details += failure.message ?: "Sarga could not open the retained test cells."
                emptyList()
            }
        details += cells.map(::cellLabel)
        val actions = linkedMapOf<String, suspend () -> Unit>("Compare Saved Matrices" to { compare(ref) })
        if (cells.isNotEmpty()) {
            actions["Test Cell Actions"] = actions@{
                val cell = requests.choose("Saved Sarga Test Cells", cells, ::cellLabel) ?: return@actions
                cellActions(cell)
            }
        }
        views.show("Sarga Test Matrix", details.joinToString("\n"), actions)
    }

    private suspend fun cellActions(cell: TestCaseResult) {
        val subject = IntellijActionSubject(workflow = IntellijWorkflowSelection(testResult = cell))
        val context = requests.actionContext(IntellijActionSelection(subject, cell.test.target.workspace))
        val options =
            context.actions.filter { supports(it.id) }.flatMap { action ->
                action.candidates.map { candidate -> action to candidate }
            }
        val (action, candidate) =
            requests.choose("Actions for ${cell.test.id}", options) { item ->
                listOfNotNull(
                    item.first.label,
                    (item.first.diagnostic ?: item.second.diagnostic)?.description(),
                ).joinToString(" · ")
            } ?: return
        action.diagnostic?.let { error(it.description()) }
        contextual(action.id, candidate)
    }

    private fun cellLabel(cell: TestCaseResult): String =
        listOfNotNull(
            cell.test.suite,
            cell.test.id,
            cell.destination.id,
            cell.native?.roleId,
            cell.status,
        ).joinToString(" · ")

    private suspend fun showCell(cell: TestCaseResult) {
        val text =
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
        val actions = linkedMapOf<String, suspend () -> Unit>()
        val logs = cell.native?.logs.orEmpty()
        if (logs.isNotEmpty()) {
            actions["View Test Logs"] = {
                val console = views.console("Sarga Test Logs · ${cell.test.id}")
                logs.forEach { views.location(console, it) }
            }
        }
        views.show("Sarga Test Result", text, actions)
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

    suspend fun retry(file: VirtualFile?) {
        val target = projects.activeTarget(file) ?: return
        val current = outcomes[target].orEmpty().filter { it.status in retryable }
        val choices =
            if (current.isNotEmpty()) {
                current
            } else {
                selectRetainedMatrix(target)?.filter {
                    it.status in
                        retryable
                }
                    ?: return
            }
        check(choices.isNotEmpty()) { "This matrix has no retryable failed or interrupted cells." }
        val selected =
            requests.choose("Retry Sarga Test Cell", choices) { choice ->
                listOfNotNull(choice.test.id, choice.destination.id, choice.native?.roleId).joinToString(" · ")
            } ?: return
        val subject = IntellijActionSubject(workflow = IntellijWorkflowSelection(testResult = selected))
        val currentActions = requests.actionContext(IntellijActionSelection(subject, target.workspace))
        val retry = currentActions.actions.singleOrNull { it.id == "test.retry" }
        retry?.diagnostic?.let { error(it.description()) }
        val candidate =
            checkNotNull(retry?.candidates?.singleOrNull()) {
                "Sarga no longer offers a retry for the selected test cell."
            }
        contextual("test.retry", candidate)
    }

    private suspend fun selectRetainedMatrix(target: TargetRef): List<TestCaseResult>? {
        val matrices =
            readSavedArtefacts(requests, target, "sarga-test-matrix")
                .filter { it.isAvailable() && it.ref.receiptId != null }
        check(matrices.isNotEmpty()) { "No retained test matrix is available for this target." }
        val choice =
            requests.choose("Saved Sarga Test Matrix", matrices) { "${it.ref.receiptId} · ${it.ref.uri}" }
                ?: return null
        return requests.query(choice.ref, SargaWorkflowServer::retainedTests)
    }

    private suspend fun reviewRetry(
        target: TargetRef,
        choice: TestCaseResult,
    ) {
        check(choice.status in retryable) { "Select a failed or interrupted Sarga test cell." }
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
                choice.test,
                listOf(choice.destination),
                Confirmed(choice, grant),
                SargaWorkflowServer::rerunTest,
                choice,
            )
        }
    }

    private suspend fun reviewRun(
        test: TestCaseRef,
        selection: IntellijReviewedTest,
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
            execute(test, selection.destinations, request, SargaWorkflowServer::runTests)
        }
    }

    private suspend fun execute(
        test: TestCaseRef,
        destinations: List<RunDestination>,
        request: Any,
        send: SargaWorkflowServer.(JsonElement) -> CompletableFuture<JsonObject>,
        retry: TestCaseResult? = null,
    ) {
        val partial = AtomicReference<TestRunResult?>()
        try {
            val result =
                requests.run<TestRunResult>("Run Sarga Test", request, {
                    it.snapshot?.let { value -> partial.set(decode(value)) }
                }, send)
            show(test, destinations, result, retry)
        } catch (problem: Exception) {
            withContext(NonCancellable) {
                val last = partial.get()
                if (last != null && !project.isDisposed) show(test, destinations, last, retry)
            }
            throw problem
        }
    }

    /** Presents the SDK outcome and retains its exact cells for the IDE retry action. */
    suspend fun show(
        test: TestCaseRef,
        destinations: List<RunDestination>,
        result: TestRunResult,
        retry: TestCaseResult?,
    ) = withContext(Dispatchers.EDT) {
        if (project.isDisposed) return@withContext
        val executor = DefaultRunExecutor.getRunExecutorInstance()
        val title = "Sarga Tests · ${test.suite}"
        val profile =
            object : RunProfile {
                override fun getName() = title

                override fun getIcon() = null

                override fun getState(
                    executor: Executor,
                    environment: ExecutionEnvironment,
                ) = null
            }
        val properties = SMTRunnerConsoleProperties(project, profile, "Sarga", executor)
        val console = SMTestRunnerConnectionUtil.createConsole(properties)
        val descriptor = RunContentDescriptor(console, null, console.component, title)
        Disposer.register(descriptor, console)
        RunContentManager.getInstance(project).showRunContent(executor, descriptor)
        val form = console.resultsViewer
        val root = form.testsRootNode
        root.setStarted()
        form.onTestingStarted(root)
        outcomes.compute(test.target) { _, prior ->
            prior.orEmpty().filterNot { cell ->
                if (retry == null) cell.test.id == test.id && cell.test.suite == test.suite else cell == retry
            } + result.cases
        }
        val cells =
            if (result.cases.isNotEmpty()) {
                result.cases.map { it.destination.id to it }
            } else {
                destinations.map { it.id to null }.ifEmpty { listOf("Local Gradle" to null) }
            }
        result.diagnostics.forEach { diagnostic ->
            root.addOutput("${diagnostic.code}: ${diagnostic.message}\n", ProcessOutputTypes.STDERR)
        }
        for ((destination, outcome) in cells) {
            val label = listOfNotNull(test.id, destination, outcome?.native?.roleId).joinToString(" · ")
            val source = test.source?.uri ?: test.native?.source
            val proxy = SMTestProxy(label, false, source?.toString())
            root.addChild(proxy)
            proxy.setStarted()
            form.onTestStarted(proxy)
            report(proxy, outcome)
            when {
                proxy.isDefect -> form.onTestFailed(proxy)
                proxy.isIgnored -> form.onTestIgnored(proxy)
            }
            proxy.setFinished()
            form.onTestFinished(proxy)
        }
        root.setFinished()
        form.onTestingFinished(root)
    }

    private fun report(
        test: SMTestProxy,
        outcome: TestCaseResult?,
    ) {
        val detail = outcome?.diagnostics.orEmpty().joinToString("\n") { "${it.code}: ${it.message}" }
        outcome?.duration?.toMillis()?.let(test::setDuration)
        outcome?.evidence.orEmpty().forEach { test.addOutput("${it.format} · ${it.uri}\n", ProcessOutputTypes.STDOUT) }
        outcome?.native?.assertions.orEmpty().forEach { assertion ->
            val state = if (assertion.passed) "Passed" else "Failed"
            test.addOutput("$state · ${assertion.id} ${assertion.message.orEmpty()}\n", ProcessOutputTypes.STDOUT)
        }
        outcome
            ?.native
            ?.logs
            .orEmpty()
            .forEach { log -> test.addOutput("Log · $log\n", ProcessOutputTypes.STDOUT) }
        when (outcome?.status) {
            "passed" -> {}

            "failed" -> {
                test.setTestFailed(detail.ifBlank { "Sarga reported a failed assertion." }, "", false)
            }

            "error" -> {
                test.setTestFailed(detail.ifBlank { "Sarga reported a test infrastructure failure." }, "", true)
            }

            "cancelled" -> {
                test.setTerminated()
            }

            else -> {
                test.setTestIgnored(
                    outcome?.status ?: "Unreported",
                    detail.ifBlank { "No assertion outcome was reported." },
                )
            }
        }
    }

    companion object {
        private val retryable = setOf("failed", "skipped", "cancelled", "not-run", "unreported", "observed")
        private val actions =
            setOf("test.run", "test.run-case", "test.run-suite", "test.results", "test.compare", "test.retry")

        fun supports(action: String): Boolean = action in actions
    }
}
