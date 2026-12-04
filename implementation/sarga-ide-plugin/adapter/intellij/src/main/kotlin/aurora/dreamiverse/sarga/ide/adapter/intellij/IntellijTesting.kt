package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RetainedTestMatrix
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestMatrixQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunDestination
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunDestinationQuery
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference

@Service(Service.Level.PROJECT)
internal class IntellijTesting(private val project: Project) {
    private val requests get() = project.service<IntellijRequests>()
    private val projects get() = project.service<IntellijProjectActions>()

    private val outcomes = ConcurrentHashMap<TargetRef, List<TestCaseResult>>()

    suspend fun run(file: VirtualFile?) {
        val target = projects.activeTarget(file) ?: return
        val declared = requests.query<List<TestCaseRef>>(target, SargaWorkflowServer::tests)
        val builds = readSavedArtefacts(requests, target).filter {
            it.isAvailable() && it.ref.receiptId != null && it.ref.uri.path.endsWith(".json") &&
                it.metadata["toolchainId"]?.contains("unreal", ignoreCase = true) == true
        }
        val tests = if (builds.isEmpty()) declared else {
            val selection = requests.choose("Sarga Test Catalogue", listOf("Declared project tests", "Unreal Automation")) { it }
                ?: return
            if (selection == "Unreal Automation") {
                val build = requests.choose("Reviewed Unreal Editor Build", builds) { it.ref.receiptId.orEmpty() } ?: return
                requests.query<List<TestCaseRef>>(build.ref, SargaWorkflowServer::testsForBuild)
            } else declared
        }
        val selected = requests.choose("Sarga Test Case", tests) { "${it.suite} · ${it.id}" } ?: return
        val chosen = if (selected.gradleTask != null) CaseSelection() else selectNative(selected)
        chosen?.let { reviewRun(selected, it) }
    }

    suspend fun retry(file: VirtualFile?) {
        val target = projects.activeTarget(file) ?: return
        val choices = outcomes[target].orEmpty().filter { it.status in setOf("failed", "cancelled", "unexecuted") }
        check(choices.isNotEmpty()) { "Run a Sarga test and select a failed or interrupted cell to retry." }
        requests
            .choose("Retry Sarga Test Cell", choices) { choice ->
                listOfNotNull(choice.test.id, choice.destination.id, choice.native?.roleId).joinToString(" · ")
            }?.let { reviewRetry(target, it) }
    }

    private suspend fun reviewRetry(
        target: TargetRef,
        choice: TestCaseResult,
    ) {
        val prior = choice.native
        val matrix = prior?.matrixReceipt?.let { receipt ->
            requests.query<RetainedTestMatrix>(TestMatrixQuery(receipt, prior.cellId, retryPlan = true),
                SargaWorkflowServer::openTestMatrix)
        }
        if (matrix != null && matrix.retryPlan == null) {
            project.service<IntellijEvidenceViews>().show("Sarga Test Retry", matrix.retryPrerequisites.joinToString("\n") { it.message })
            return
        }
        val reviewed = if (matrix != null && prior != null) {
            choice.copy(native = prior.copy(retainedReview = matrix.retryPlan))
        } else choice
        val detail = listOfNotNull(choice.test.id, choice.destination.id, prior?.roleId, prior?.cellId,
            matrix?.buildDigest ?: choice.build?.identity, matrix?.toolchainId, matrix?.mode).joinToString("\n")
        val grant =
            requests.review(
                target.workspace,
                "testing.run",
                target.graphFingerprint,
                "Retry this Sarga test cell?\n$detail",
            )
        if (grant != null) {
            execute(choice.test, listOf(choice.destination), Confirmed(reviewed, grant), SargaWorkflowServer::rerunTest)
        }
    }

    private suspend fun reviewRun(
        test: TestCaseRef,
        selection: CaseSelection,
    ) {
        val target = test.target
        val detail =
            listOfNotNull(
                "${test.suite} · ${test.id}",
                selection.build?.identity,
                selection.mode,
                selection.roles.joinToString(),
                selection.destinations.joinToString { it.id },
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
                    listOf(selection.reviewedCase ?: test),
                    selection.build,
                    selection.destinations,
                    grant,
                    selection.mode,
                    selection.roles,
                    selection.choiceIds,
                )
            execute(test, selection.destinations, request, SargaWorkflowServer::runTests)
        }
    }

    private suspend fun selectNative(test: TestCaseRef): CaseSelection? {
        val native = checkNotNull(test.native) { "The selected case has no SDK test catalogue entry." }
        val build = selectBuild(test.target, native.eligibleBuildIds) ?: return null
        if (native.cellChoices != null) {
            val cases = requests.query<List<TestCaseRef>>(build, SargaWorkflowServer::testsForBuild)
            val reviewed = cases.singleOrNull { it.suite == test.suite && it.id == test.id } ?: return null
            val offered = reviewed.native ?: return null
            val choices = offered.cellChoices.orEmpty().filter { it.availability == "supported" && it.prerequisites.isEmpty() }
            val choice = choices.singleOrNull() ?: requests.choose("Qualified Test Cell", choices) {
                "${it.toolchainId} · ${it.destinationId} · ${it.roles.joinToString()} · ${it.evidenceMode} · ${it.platform}/${it.abi}"
            } ?: return null
            val destination = offered.destinations.singleOrNull { it.id == choice.destinationId } ?: return null
            return CaseSelection(build, listOf(destination), choice.evidenceMode, choice.roles, reviewed, listOf(choice.choiceId))
        }
        val mode =
            native.modes.singleOrNull() ?: requests.choose("Test Evidence Mode", native.modes) { it } ?: return null
        val available =
            native.destinations.ifEmpty {
                requests.read { it.destinationOptions(RunDestinationQuery(test.target)) }
                    .filter { it.id in native.destinationIds }
            }
        val destinations = selectDestinations(available)
        val roles =
            if (test.roles.size ==
                1
            ) {
                test.roles
            } else {
                requests.chooseMultiple("Sarga Test Roles", test.roles) { it }
            }
        return if (destinations.isEmpty() || roles.isEmpty()) {
            null
        } else {
            CaseSelection(build, destinations, mode, roles)
        }
    }

    private suspend fun selectDestinations(available: List<RunDestination>): List<RunDestination> =
        if (available.size == 1) {
            available
        } else {
            requests.chooseMultiple(
                "Sarga Test Destinations",
                available,
            ) { "${it.id} · ${it.platform} · ${it.architecture}" }
        }

    private suspend fun selectBuild(target: TargetRef, eligible: List<String>): ArtefactRef? {
        val current =
            readSavedArtefacts(requests, target, "jvm-class-archive".takeIf { eligible.isEmpty() })
                .filter { it.isAvailable() && it.ref.receiptId != null && (eligible.isEmpty() || it.ref.receiptId in eligible) }
                .map { it.ref }
        check(current.isNotEmpty()) { "Compile the selected Sarga test target to publish a test build receipt." }
        return requests.choose("Sarga Test Build", current) { "${it.receiptId} · ${it.identity}" }
    }

    private suspend fun execute(
        test: TestCaseRef,
        destinations: List<RunDestination>,
        request: Any,
        send: SargaWorkflowServer.(JsonElement) -> CompletableFuture<JsonObject>,
    ) {
        val partial = AtomicReference<TestRunResult?>()
        try {
            val result =
                requests.run<TestRunResult>("Run Sarga Test", request, {
                    it.snapshot?.let { value -> partial.set(decode(value)) }
                }, send)
            show(test, destinations, result)
        } catch (problem: Exception) {
            withContext(NonCancellable) {
                val last = partial.get()
                if (last != null && !project.isDisposed) show(test, destinations, last)
            }
            throw problem
        }
    }

    private data class CaseSelection(
        val build: ArtefactRef? = null,
        val destinations: List<RunDestination> = emptyList(),
        val mode: String? = null,
        val roles: List<String> = emptyList(),
        val reviewedCase: TestCaseRef? = null,
        val choiceIds: List<String> = emptyList(),
    )

    private suspend fun show(
        test: TestCaseRef,
        destinations: List<RunDestination>,
        result: TestRunResult,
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
            (prior.orEmpty().filterNot { it.test.id == test.id && it.test.suite == test.suite } + result.cases)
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
}
