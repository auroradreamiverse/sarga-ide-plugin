package aurora.dreamiverse.sarga.ide.adapter.intellij

import com.intellij.execution.DefaultExecutionResult
import com.intellij.execution.Executor
import com.intellij.execution.configurations.ConfigurationFactory
import com.intellij.execution.configurations.ConfigurationTypeBase
import com.intellij.execution.configurations.RunConfigurationBase
import com.intellij.execution.configurations.RunConfigurationOptions
import com.intellij.execution.configurations.RunProfile
import com.intellij.execution.configurations.RunProfileState
import com.intellij.execution.configurations.RunnerSettings
import com.intellij.execution.executors.DefaultRunExecutor
import com.intellij.execution.executors.DefaultDebugExecutor
import com.intellij.execution.filters.TextConsoleBuilderFactory
import com.intellij.execution.process.ProcessAdapter
import com.intellij.execution.process.ProcessEvent
import com.intellij.execution.process.ProcessHandler
import com.intellij.execution.process.ProcessOutputTypes
import com.intellij.execution.runners.DefaultProgramRunner
import com.intellij.execution.runners.ExecutionEnvironment
import com.intellij.execution.runners.ProgramRunner
import com.intellij.execution.ui.RunContentDescriptor
import com.intellij.icons.AllIcons
import com.intellij.openapi.components.service
import com.intellij.openapi.options.SettingsEditor
import com.intellij.openapi.project.Project
import com.intellij.ui.components.JBTextField
import com.intellij.util.ui.FormBuilder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import java.io.OutputStream
import javax.swing.JComboBox

internal class SargaRunConfigurationType : ConfigurationTypeBase(
    "SargaRunConfiguration", "Sarga", "Build and run a Sarga target", AllIcons.Actions.Execute,
) {
    init {
        addFactory(object : ConfigurationFactory(this) {
            override fun getId() = "Sarga Build and Run"

            override fun createTemplateConfiguration(project: Project) = SargaRunConfiguration(project, this)

            override fun getOptionsClass() = SargaRunOptions::class.java
        })
    }
}

internal class SargaRunConfiguration(project: Project, factory: ConfigurationFactory) :
    RunConfigurationBase<SargaRunOptions>(project, factory, "Sarga Build and Run") {
    public override fun getOptions() = super.getOptions() as SargaRunOptions

    override fun getConfigurationEditor(): SettingsEditor<SargaRunConfiguration> = SargaRunSettingsEditor()

    override fun getState(executor: Executor, environment: ExecutionEnvironment): RunProfileState =
        SargaRunState(this)
}

internal class SargaRunOptions : RunConfigurationOptions() {
    var module by string()
    var target by string()
    var destination by string()
    var role by string("client")
    var entry by string()
    var buildAction by string("compile")
    var entryBinding by string()
    var reviewedRevisions by string()
    var argumentText by string("[]")
    var argumentSupport by string()
    var debuggerStartup by string()

    internal fun selection() =
        ConfiguredRun(
            module.orEmpty(),
            target.orEmpty(),
            destination.orEmpty(),
            role ?: "client",
            buildAction ?: "compile",
            entry.orEmpty(),
            entryBinding?.takeIf(String::isNotBlank)?.let(::decodeRunEntry),
            reviewedRevisions?.takeIf(String::isNotBlank)?.let(::decodeEntryRevision),
            argumentText.orEmpty().ifBlank { "[]" },
            debuggerStartup?.let(DebugStartup::forId),
        )

    fun bind(entry: IntellijRunEntry, prepared: IntellijPreparedEntry? = null) {
        module = entry.module
        target = entry.target
        this.entry = entry.entry
        role = prepared?.inputs?.role ?: entry.role.orEmpty()
        buildAction = prepared?.action?.id ?: entry.build?.id.orEmpty()
        entryBinding = wireJson.toJson(entry)
        if (prepared != null) {
            destination = prepared.destination.id
            argumentSupport = if (prepared.destination.acceptsArguments) "available" else ""
            reviewedRevisions = wireJson.toJson(IntellijEntryRevision.from(prepared, entry.source))
        }
    }

    private fun decodeRunEntry(value: String): IntellijRunEntry = decode(com.google.gson.JsonParser.parseString(value))

    private fun decodeEntryRevision(value: String): IntellijEntryRevision = decode(com.google.gson.JsonParser.parseString(value))
}

internal data class ConfiguredRun(
    val module: String,
    val target: String,
    val destination: String,
    val role: String,
    val action: String,
    val entry: String = "",
    val binding: IntellijRunEntry? = null,
    val revisions: IntellijEntryRevision? = null,
    val argumentText: String = "[]",
    val debugStartup: DebugStartup? = null,
)

internal class SargaRunSettingsEditor : SettingsEditor<SargaRunConfiguration>() {
    private val module = JBTextField()
    private val target = JBTextField()
    private val destination = JBTextField()
    private val role = JBTextField()
    private val entry = JBTextField()
    private val action = JBTextField()
    private val arguments = JBTextField()
    private val startup = JComboBox(arrayOf("Ask when debugging") + DebugStartup.entries.map(DebugStartup::label))

    override fun createEditor() =
        FormBuilder
            .createFormBuilder()
            .addLabeledComponent("Gradle module", module)
            .addLabeledComponent("Sarga target", target)
            .addLabeledComponent("Run destination", destination)
            .addLabeledComponent("Runtime role", role)
            .addLabeledComponent("Launch entry", entry)
            .addLabeledComponent("Build action", action)
            .addLabeledComponent("Launch arguments (JSON array)", arguments)
            .addLabeledComponent("Debugger startup", startup)
            .panel

    override fun resetEditorFrom(configuration: SargaRunConfiguration) {
        val options = configuration.options
        module.text = options.module.orEmpty()
        target.text = options.target.orEmpty()
        destination.text = options.destination.orEmpty()
        role.text = options.role.orEmpty()
        entry.text = options.entry.orEmpty()
        action.text = options.buildAction.orEmpty()
        arguments.text = options.argumentText.orEmpty().ifBlank { "[]" }
        arguments.isEnabled = options.argumentSupport == "available"
        startup.selectedItem = DebugStartup.forId(options.debuggerStartup)?.label ?: "Ask when debugging"
    }

    override fun applyEditorTo(configuration: SargaRunConfiguration) {
        val options = configuration.options
        val edited = arguments.text.trim().ifBlank { "[]" }
        if (arguments.isEnabled && parseRunArguments(edited) == null) {
            throw com.intellij.openapi.options.ConfigurationException("Enter Sarga launch arguments as a JSON array of strings.")
        }
        options.module = module.text.trim()
        options.target = target.text.trim()
        options.destination = destination.text.trim()
        options.role = role.text.trim()
        options.entry = entry.text.trim()
        options.buildAction = action.text.trim()
        if (arguments.isEnabled) options.argumentText = edited
        options.debuggerStartup = DebugStartup.entries.firstOrNull { it.label == startup.selectedItem }?.id
    }
}

internal class SargaProgramRunner : DefaultProgramRunner() {
    override fun getRunnerId() = "SargaProgramRunner"

    override fun canRun(executorId: String, profile: RunProfile) =
        profile is SargaRunConfiguration && (
            executorId == DefaultRunExecutor.EXECUTOR_ID ||
                executorId == DefaultDebugExecutor.EXECUTOR_ID &&
                runCatching { profile.options.selection().binding?.debugEligible == true }.getOrDefault(false)
        )

    override fun doExecute(state: RunProfileState, environment: ExecutionEnvironment): RunContentDescriptor? {
        if (environment.executor.id != DefaultDebugExecutor.EXECUTOR_ID) return super.doExecute(state, environment)
        val configuration = environment.runProfile as SargaRunConfiguration
        val project = environment.project
        project.service<IntellijRequests>().action {
            project.service<IntellijNativeEntries>().execute(configuration, debug = true, console = null)
        }
        return null
    }
}

private class SargaRunState(private val configuration: SargaRunConfiguration) : RunProfileState {
    override fun execute(executor: Executor, runner: ProgramRunner<*>): DefaultExecutionResult {
        val project = configuration.project
        val console = TextConsoleBuilderFactory.getInstance().createBuilder(project).console
        val process = SargaOperationProcess()
        console.attachToProcess(process)
        process.addProcessListener(object : ProcessAdapter() {
            override fun startNotified(event: ProcessEvent) {
                val requests = project.service<IntellijRequests>()
                val job = requests.launchOperation {
                    val completed = project.service<IntellijNativeEntries>().execute(configuration, debug = false, console)
                    process.finished(if (completed) 0 else 130)
                }
                process.retain(job)
            }
        })
        return DefaultExecutionResult(console, process)
    }
}

private class SargaOperationProcess : ProcessHandler() {
    @Volatile private var job: Job? = null

    fun retain(operation: Job) {
        job = operation
        if (isProcessTerminating || isProcessTerminated) operation.cancel()
        operation.invokeOnCompletion { failure ->
            when (failure) {
                null -> Unit
                is CancellationException -> finished(130)
                else -> {
                    notifyTextAvailable("${failure.message ?: "Sarga operation failed."}\n", ProcessOutputTypes.STDERR)
                    finished(1)
                }
            }
        }
    }

    fun finished(exit: Int) = notifyProcessTerminated(exit)

    override fun destroyProcessImpl() {
        job?.cancel()
    }

    override fun detachProcessImpl() = destroyProcessImpl()

    override fun detachIsDefault() = false

    override fun getProcessInput(): OutputStream? = null
}
