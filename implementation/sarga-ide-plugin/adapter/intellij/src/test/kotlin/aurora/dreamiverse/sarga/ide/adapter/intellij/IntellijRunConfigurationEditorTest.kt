package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildAction
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CapabilitySet
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Range
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunDestination
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import com.intellij.execution.RunManager
import com.intellij.execution.executors.DefaultDebugExecutor
import com.intellij.execution.executors.DefaultRunExecutor
import com.intellij.openapi.options.ConfigurationException
import com.intellij.openapi.options.SettingsEditor
import com.intellij.openapi.util.Disposer
import com.intellij.ui.components.JBTextField
import com.intellij.util.ui.UIUtil
import java.net.URI
import javax.swing.JComboBox
import javax.swing.JComponent
import javax.swing.JLabel

internal class IntellijRunConfigurationEditorTest : IntellijSdkPlatformTestCase() {
    private val root = URI("file:///course/")
    private val owner =
        TargetRef(
            WorkspaceRef("course", root, 6),
            ":course",
            "course",
            "sarga-main",
            "course-graph",
            SourceDialect.KOTLIN,
        )
    private val authored = "val play = runCourse()"
    private val source = IntellijRunSourcePin.from(root.resolve("src/main/sarga/Course.sarga"), authored, Range(4, 8))
    private val entry =
        IntellijRunEntry(
            root,
            owner.module,
            owner.target,
            ":course-play",
            IntellijEntryFamily.GAME,
            "editor",
            null,
            source,
            true,
        )
    private val build =
        BuildAction(
            "unreal-package-course",
            "development",
            listOf("editor", "client"),
            "macos",
            "arm64",
            "installed",
            "unreal-editor",
            "course-inputs",
            listOf("package"),
            emptyList(),
            "course-build",
        )
    private val desktop =
        RunDestination(
            "desktop-packaged",
            "macos",
            "desktop",
            "15.0",
            "arm64",
            CapabilitySet(emptySet(), emptyMap(), "registered-desktop"),
            acceptsArguments = true,
        )

    fun testNewNativeConfigurationShowsTheDefaultBuildAndRoleWithAnEmptyEntry() =
        withEditor { configuration, editor, form ->
            editor.resetFrom(configuration)
            assertEquals("client", textField(form, "Runtime role").text)
            assertEquals("compile", textField(form, "Build action").text)
            assertEquals("", textField(form, "Launch entry").text)
            assertEquals("[]", textField(form, "Launch arguments (JSON array)").text)
            assertEquals("Ask when debugging", startup(form).selectedItem)
        }

    fun testReviewedConfigurationDisplaysThePinnedModuleTargetDestinationAndEntry() =
        withEditor { configuration, editor, form ->
            configuration.options.bind(entry, prepared())
            configuration.options.argumentText = """["-log","Beacon Course"]"""
            configuration.options.debuggerStartup = DebugStartup.STOP_BEFORE_START.id
            editor.resetFrom(configuration)
            assertEquals(":course", textField(form, "Gradle module").text)
            assertEquals("course", textField(form, "Sarga target").text)
            assertEquals("desktop-packaged", textField(form, "Run destination").text)
            assertEquals("client", textField(form, "Runtime role").text)
            assertEquals(":course-play", textField(form, "Launch entry").text)
            assertEquals("unreal-package-course", textField(form, "Build action").text)
            assertEquals("""["-log","Beacon Course"]""", textField(form, "Launch arguments (JSON array)").text)
            assertTrue(textField(form, "Launch arguments (JSON array)").isEnabled)
            assertEquals(DebugStartup.STOP_BEFORE_START.label, startup(form).selectedItem)
        }

    fun testEditingNativeConfigurationTrimsScopeTextAndPreservesArgumentWhitespace() =
        withEditor { configuration, editor, form ->
            configuration.options.bind(entry, prepared())
            editor.resetFrom(configuration)
            textField(form, "Gradle module").text = " :course "
            textField(form, "Sarga target").text = " course "
            textField(form, "Run destination").text = " desktop-packaged "
            textField(form, "Runtime role").text = " editor "
            textField(form, "Launch entry").text = " :course-play "
            textField(form, "Build action").text = " unreal-package-course "
            textField(form, "Launch arguments (JSON array)").text = """   ["-map","Beacon Course","  title  "]   """
            editor.applyTo(configuration)
            val actual = configuration.options.selection()
            assertEquals(
                listOf(":course", "course", "desktop-packaged", "editor", ":course-play", "unreal-package-course"),
                listOf(actual.module, actual.target, actual.destination, actual.role, actual.entry, actual.action),
            )
            assertEquals(listOf("-map", "Beacon Course", "  title  "), parseRunArguments(actual.argumentText))
            assertEquals(entry, actual.binding)
        }

    fun testBlankArgumentsForAQualifiedDestinationSaveAsAnEmptyArray() =
        withEditor { configuration, editor, form ->
            configuration.options.bind(entry, prepared())
            configuration.options.argumentText = """["-log"]"""
            editor.resetFrom(configuration)
            textField(form, "Launch arguments (JSON array)").text = "  "
            editor.applyTo(configuration)
            assertEquals("[]", configuration.options.selection().argumentText)
        }

    fun testUnsupportedDestinationDisablesArgumentsAndKeepsTheLastSavedText() =
        withEditor { configuration, editor, form ->
            configuration.options.bind(entry, prepared(desktop.copy(acceptsArguments = false)))
            val stored = """["-log"]"""
            configuration.options.argumentText = stored
            editor.resetFrom(configuration)
            val arguments = textField(form, "Launch arguments (JSON array)")
            assertFalse(arguments.isEnabled)
            arguments.text = "invalid pending edit"
            textField(form, "Runtime role").text = " editor "
            editor.applyTo(configuration)
            assertEquals(stored, configuration.options.argumentText)
            assertEquals("editor", configuration.options.role)
        }

    fun testInvalidArgumentsLeaveAllSavedRunOptionsUntouched() =
        withEditor { configuration, editor, form ->
            configuration.options.bind(entry, prepared())
            configuration.options.argumentText = """["-log"]"""
            val unchanged = configuration.options.selection()
            editor.resetFrom(configuration)
            textField(form, "Runtime role").text = "unreviewed role"
            val field = textField(form, "Launch arguments (JSON array)")
            for (bad in listOf("""["-log",17]""", """{"argument":"-log"}""", """[null]""")) {
                field.text = bad
                val failure = runCatching { editor.applyTo(configuration) }.exceptionOrNull()
                assertTrue(failure is ConfigurationException)
                assertEquals("Enter Sarga launch arguments as a JSON array of strings.", failure?.message)
                assertEquals(unchanged, configuration.options.selection())
            }
        }

    fun testDebuggerStartupSelectionsAreStoredIndividuallyAndCanReturnToInteractiveReview() =
        withEditor { configuration, editor, form ->
            configuration.options.bind(entry, prepared())
            editor.resetFrom(configuration)
            for (mode in DebugStartup.entries) {
                startup(form).selectedItem = mode.label
                editor.applyTo(configuration)
                assertEquals(mode, configuration.options.selection().debugStartup)
                editor.resetFrom(configuration)
                assertEquals(mode.label, startup(form).selectedItem)
            }
            startup(form).selectedItem = "Ask when debugging"
            editor.applyTo(configuration)
            assertNull(configuration.options.selection().debugStartup)
        }

    fun testUnknownStartupFromAnOlderConfigurationReopensInInteractiveMode() =
        withEditor { configuration, editor, form ->
            configuration.options.debuggerStartup = "older-debug-mode"
            editor.resetFrom(configuration)
            assertEquals("Ask when debugging", startup(form).selectedItem)
            editor.applyTo(configuration)
            assertNull(configuration.options.debuggerStartup)
        }

    fun testReviewedBindingRetainsItsActionDestinationRoleAndRevisionTogether() =
        withEditor { configuration, _, _ ->
            val reviewed = prepared()
            configuration.options.bind(entry, reviewed)
            val selected = configuration.options.selection()
            assertEquals(reviewed.action.id, selected.action)
            assertEquals(reviewed.destination.id, selected.destination)
            assertEquals(reviewed.inputs.role, selected.role)
            assertEquals(entry, selected.binding)
            assertEquals(IntellijEntryRevision.from(reviewed, source), selected.revisions)
        }

    fun testSourceBindingWithoutAReviewedDestinationKeepsTheExactPinAndInteractiveSettings() =
        withEditor { configuration, editor, form ->
            configuration.options.bind(entry)
            assertEquals(entry, configuration.options.selection().binding)
            assertNull(configuration.options.selection().revisions)
            editor.resetFrom(configuration)
            assertEquals("", textField(form, "Run destination").text)
            assertFalse(textField(form, "Launch arguments (JSON array)").isEnabled)
            assertEquals(":course-play", textField(form, "Launch entry").text)
        }

    fun testProgramRunnerAllowsDebugOnlyForASdkBindingThatAdvertisesIt() =
        withEditor { configuration, _, _ ->
            val runner = SargaProgramRunner()
            assertTrue(runner.canRun(DefaultRunExecutor.EXECUTOR_ID, configuration))
            assertFalse(runner.canRun(DefaultDebugExecutor.EXECUTOR_ID, configuration))
            configuration.options.bind(entry.copy(debugEligible = false))
            assertFalse(runner.canRun(DefaultDebugExecutor.EXECUTOR_ID, configuration))
            configuration.options.bind(entry)
            assertTrue(runner.canRun(DefaultDebugExecutor.EXECUTOR_ID, configuration))
            assertFalse(runner.canRun("Coverage", configuration))
        }

    fun testMalformedLegacyBindingCannotEnableTheDebugger() =
        withEditor { configuration, _, _ ->
            configuration.options.entryBinding = "{"
            val runner = SargaProgramRunner()
            assertFalse(runner.canRun(DefaultDebugExecutor.EXECUTOR_ID, configuration))
            assertTrue(runner.canRun(DefaultRunExecutor.EXECUTOR_ID, configuration))
        }

    private fun prepared(destination: RunDestination = desktop): IntellijPreparedEntry =
        IntellijPreparedEntry(owner, build, destination, IntellijRunSelection.LaunchInputs("client", entry.entry))

    private fun withEditor(
        exercise: (SargaRunConfiguration, SettingsEditor<SargaRunConfiguration>, JComponent) -> Unit,
    ) {
        val settings =
            RunManager
                .getInstance(project)
                .createConfiguration("Course Desktop", SargaRunConfigurationType::class.java)
        val configuration = settings.configuration as SargaRunConfiguration
        val editor = configuration.configurationEditor
        try {
            exercise(configuration, editor, editor.component)
        } finally {
            Disposer.dispose(editor)
        }
    }

    private fun textField(
        form: JComponent,
        label: String,
    ): JBTextField =
        UIUtil
            .findComponentsOfType(form, JLabel::class.java)
            .single { it.text.trimEnd(':') == label }
            .labelFor as JBTextField

    private fun startup(form: JComponent): JComboBox<*> =
        UIUtil.findComponentsOfType(form, JComboBox::class.java).single()
}
