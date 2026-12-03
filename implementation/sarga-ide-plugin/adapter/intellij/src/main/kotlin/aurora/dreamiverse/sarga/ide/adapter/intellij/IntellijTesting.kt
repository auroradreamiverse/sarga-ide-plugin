package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunDestination
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunDestinationQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestCaseRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestCaseResult
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestRunRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestRunResult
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
import java.util.concurrent.atomic.AtomicReference

@Service(Service.Level.PROJECT)
internal class IntellijTesting(private val project: Project) {
    private val requests get() = project.service<IntellijRequests>()
    private val projects get() = project.service<IntellijProjectActions>()

    suspend fun run(file: VirtualFile?) {
        val target = projects.activeTarget(file) ?: return
        val tests = requests.query<List<TestCaseRef>>(target, SargaWorkflowServer::tests)
        val selected = requests.choose("Sarga Test Case", tests) { "${it.suite} · ${it.id}" } ?: return
        val destinations = if (selected.gradleTask != null) emptyList() else {
            val available = requests.read { it.destinationOptions(RunDestinationQuery(target, legacyOnly = true)) }
            requests.chooseMultiple("Sarga Test Destinations", available) { "${it.id} · ${it.platform} · ${it.architecture}" }
                .ifEmpty { return }
        }
        val selection = "${selected.suite} · ${selected.id}\n${destinations.joinToString { it.id }}"
        val grant = requests.review(target.workspace, "testing.run", target.graphFingerprint, "Run this Sarga test?\n$selection") ?: return
        val request = TestRunRequest(listOf(selected), null, destinations, grant)
        val partial = AtomicReference<TestRunResult?>()
        try {
            val result = requests.run<TestRunResult>("Run Sarga Test", request, {
                it.snapshot?.let { value -> partial.set(decode(value)) }
            }, SargaWorkflowServer::runTests)
            show(selected, destinations, result)
        } catch (problem: Exception) {
            withContext(NonCancellable) {
                val last = partial.get()
                if (last != null && !project.isDisposed) show(selected, destinations, last)
            }
            throw problem
        }
    }

    private suspend fun show(test: TestCaseRef, destinations: List<RunDestination>, result: TestRunResult) = withContext(Dispatchers.EDT) {
        if (project.isDisposed) return@withContext
        val executor = DefaultRunExecutor.getRunExecutorInstance()
        val title = "Sarga Tests · ${test.suite}"
        val profile = object : RunProfile {
            override fun getName() = title
            override fun getIcon() = null
            override fun getState(executor: Executor, environment: ExecutionEnvironment) = null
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
        val outcomes = if (destinations.isEmpty()) {
            if (result.cases.isEmpty()) listOf("Local Gradle" to null)
            else result.cases.map { it.destination.id to it }
        } else destinations.map { destination ->
            destination.id to result.cases.firstOrNull { it.test.id == test.id && it.destination == destination }
        }
        result.diagnostics.forEach { diagnostic -> root.addOutput("${diagnostic.code}: ${diagnostic.message}\n", ProcessOutputTypes.STDERR) }
        for ((destination, outcome) in outcomes) {
            val proxy = SMTestProxy("${test.id} · $destination", false, test.source?.uri?.toString())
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

    private fun report(test: SMTestProxy, outcome: TestCaseResult?) {
        val detail = outcome?.diagnostics.orEmpty().joinToString("\n") { "${it.code}: ${it.message}" }
        outcome?.duration?.toMillis()?.let(test::setDuration)
        outcome?.evidence.orEmpty().forEach { test.addOutput("${it.format} · ${it.uri}\n", ProcessOutputTypes.STDOUT) }
        when (outcome?.status) {
            "passed" -> Unit
            "failed" -> test.setTestFailed(detail.ifBlank { "Sarga reported a failed assertion." }, "", false)
            "error" -> test.setTestFailed(detail.ifBlank { "Sarga reported a test infrastructure failure." }, "", true)
            "cancelled" -> test.setTerminated()
            else -> test.setTestIgnored(outcome?.status ?: "Unreported", detail.ifBlank { "No assertion outcome was reported." })
        }
    }
}
