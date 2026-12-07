package aurora.dreamiverse.sarga.ide.adapter.intellij

import com.intellij.execution.RunManager
import com.intellij.execution.RunnerAndConfigurationSettings
import com.intellij.execution.executors.DefaultDebugExecutor
import com.intellij.execution.executors.DefaultRunExecutor
import com.intellij.execution.process.ProcessAdapter
import com.intellij.execution.process.ProcessEvent
import com.intellij.execution.process.ProcessOutputTypes
import com.intellij.execution.runners.ExecutionEnvironmentBuilder
import com.intellij.openapi.options.ConfigurationException
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.Key
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.ui.components.JBTextField
import com.intellij.util.ui.UIUtil
import java.net.URI
import java.util.concurrent.CompletableFuture
import javax.swing.JComboBox
import javax.swing.JLabel

internal class IntellijRunConfigurationReviewTest : BasePlatformTestCase() {
    private val entry =
        IntellijRunEntry(
            URI("file:///course/"),
            ":course",
            "editor",
            ":course-play",
            IntellijEntryFamily.GAME,
            "editor",
            null,
            null,
            debugEligible = true,
        )

    fun testInvalidArgumentsPreserveTheEntireReviewedConfiguration() {
        val configuration = configuration().configuration as SargaRunConfiguration
        configuration.options.bind(entry)
        configuration.options.argumentSupport = "available"
        configuration.options.argumentText = """["-log"]"""
        val before = configuration.options.selection()
        val editor = configuration.configurationEditor
        try {
            editor.resetFrom(configuration)
            field(editor.component, "Sarga target").text = "server"
            val arguments = field(editor.component, "Launch arguments (JSON array)")
            assertTrue(arguments.isEnabled)
            for (bad in listOf("""["-log",17]""", """{"argument":"-log"}""", """["-log",null]""")) {
                arguments.text = bad
                val failure = runCatching { editor.applyTo(configuration) }.exceptionOrNull()
                assertTrue(failure is ConfigurationException)
                assertEquals("Enter Sarga launch arguments as a JSON array of strings.", failure?.message)
                assertEquals(before, configuration.options.selection())
            }
        } finally {
            Disposer.dispose(editor)
        }
    }

    fun testSettingsPreserveArgumentQuotingAndChooseTheExactDebuggerStartup() {
        val configuration = configuration().configuration as SargaRunConfiguration
        configuration.options.bind(entry)
        configuration.options.argumentSupport = "available"
        configuration.options.debuggerStartup = DebugStartup.STOP_BEFORE_START.id
        val editor = configuration.configurationEditor
        try {
            editor.resetFrom(configuration)
            val startup = UIUtil.findComponentsOfType(editor.component, JComboBox::class.java).single()
            val arguments = field(editor.component, "Launch arguments (JSON array)")
            assertEquals(DebugStartup.STOP_BEFORE_START.label, startup.selectedItem)
            startup.selectedItem = DebugStartup.ATTACH_AFTER_START.label
            arguments.text = """   ["--map=Harbour Village","","--log"]   """
            editor.applyTo(configuration)
            val saved = configuration.options.selection()
            assertEquals(listOf("--map=Harbour Village", "", "--log"), parseRunArguments(saved.argumentText))
            assertEquals(DebugStartup.ATTACH_AFTER_START, saved.debugStartup)
            assertEquals(entry, saved.binding)
            startup.selectedItem = "Ask when debugging"
            arguments.text = "   "
            editor.applyTo(configuration)
            assertNull(configuration.options.selection().debugStartup)
            assertEquals("[]", configuration.options.selection().argumentText)
        } finally {
            Disposer.dispose(editor)
        }
    }

    fun testUnsupportedArgumentsAreReadOnlyAndTheirProgrammaticEditsAreIgnored() {
        val configuration = configuration().configuration as SargaRunConfiguration
        configuration.options.bind(entry)
        configuration.options.argumentText = """["--previously-reviewed"]"""
        configuration.options.argumentSupport = ""
        val editor = configuration.configurationEditor
        try {
            editor.resetFrom(configuration)
            val arguments = field(editor.component, "Launch arguments (JSON array)")
            assertFalse(arguments.isEnabled)
            arguments.text = "{invalid}"
            editor.applyTo(configuration)
            assertEquals("""["--previously-reviewed"]""", configuration.options.selection().argumentText)
        } finally {
            Disposer.dispose(editor)
        }
    }

    fun testOnlyDebuggableRunBindingsOfferTheNativeDebugExecutor() {
        val configuration = configuration().configuration as SargaRunConfiguration
        val runner = SargaProgramRunner()
        val debug = DefaultDebugExecutor.EXECUTOR_ID
        assertTrue(runner.canRun(DefaultRunExecutor.EXECUTOR_ID, configuration))
        assertFalse(runner.canRun(debug, configuration))

        configuration.options.bind(entry.copy(debugEligible = false))
        assertFalse(runner.canRun(debug, configuration))
        configuration.options.bind(entry)
        assertTrue(runner.canRun(debug, configuration))
        assertFalse(runner.canRun("Coverage", configuration))

        configuration.options.entryBinding = "{invalid}"
        assertFalse(runner.canRun(debug, configuration))
        assertTrue(runner.canRun(DefaultRunExecutor.EXECUTOR_ID, configuration))
    }

    fun testRunConsoleReportsAnInvalidSavedBindingWithoutStartingSarga() {
        val settings = configuration()
        val configuration = settings.configuration as SargaRunConfiguration
        configuration.options.bind(entry)
        configuration.options.target = "dedicated-server"
        val executor = DefaultRunExecutor.getRunExecutorInstance()
        val environment = ExecutionEnvironmentBuilder.create(executor, settings).build()
        val state = configuration.getState(executor, environment)
        val result = checkNotNull(state.execute(executor, SargaProgramRunner()))
        val process = checkNotNull(result.processHandler)
        val console = checkNotNull(result.executionConsole)
        Disposer.register(testRootDisposable, console)
        val exit = CompletableFuture<Int>()
        val stderr = StringBuffer()
        process.addProcessListener(
            object : ProcessAdapter() {
                override fun onTextAvailable(
                    event: ProcessEvent,
                    outputType: Key<*>,
                ) {
                    if (outputType == ProcessOutputTypes.STDERR) stderr.append(event.text)
                }

                override fun processTerminated(event: ProcessEvent) {
                    exit.complete(event.exitCode)
                }
            },
        )
        process.startNotify()
        assertEquals(1, PlatformTestUtil.waitForFuture(exit, 10_000))
        assertTrue(stderr.contains("The saved configuration belongs to a different target or declaration."))
        assertTrue(process.isProcessTerminated)
    }

    fun testOpeningALegacyRunConfigurationWithBlankPinsAndArgumentsShowsUnboundDefaults() {
        val configuration = configuration().configuration as SargaRunConfiguration
        val options = configuration.options
        options.entryBinding = " "
        options.reviewedRevisions = " "
        options.argumentText = " "
        val saved = options.selection()
        assertNull(saved.binding)
        assertNull(saved.revisions)
        assertEquals("[]", saved.argumentText)
        val editor = configuration.configurationEditor
        try {
            editor.resetFrom(configuration)
            assertEquals("[]", field(editor.component, "Launch arguments (JSON array)").text)
            assertFalse(field(editor.component, "Launch arguments (JSON array)").isEnabled)
            assertFalse(SargaProgramRunner().canRun(DefaultDebugExecutor.EXECUTOR_ID, configuration))
        } finally {
            Disposer.dispose(editor)
        }
    }

    private fun configuration(): RunnerAndConfigurationSettings =
        RunManager.getInstance(project).createConfiguration("Course Desktop", SargaRunConfigurationType::class.java)

    private fun field(
        form: javax.swing.JComponent,
        name: String,
    ): JBTextField =
        UIUtil
            .findComponentsOfType(form, JLabel::class.java)
            .single { it.text.trimEnd(':') == name }
            .labelFor as JBTextField
}
