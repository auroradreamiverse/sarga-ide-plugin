package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildAction
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CapabilitySet
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunDestination
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunSession
import com.intellij.openapi.application.EDT
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.ui.ComboBox
import com.intellij.ui.components.JBTextArea
import com.intellij.util.ui.UIUtil
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.awt.GraphicsEnvironment
import java.util.concurrent.atomic.AtomicInteger
import javax.swing.JButton
import javax.swing.JComponent

internal class IntellijGameRunViewTest : IntellijSdkPlatformTestCase() {
    fun testSelectsPackagedDesktopAndKeepsTheReviewedEntryBoundToItsBuild() {
        assertTrue(GraphicsEnvironment.isHeadless())
        val choices = GameActions()
        val view = open(choices, null)
        val picker = destinationPicker(view)
        assertTrue(picker.selectedItem.toString().contains("desktop-packaged"))
        assertTrue(run(view).isEnabled)
        run(view).doClick()
        interact {
            withTimeout(5_000) {
                while (choices.submitted.get() == 0) delay(20)
            }
        }
        assertEquals(1, choices.submitted.get())
    }

    fun testExplainsUnavailablePreferenceAndAllowsACompatibleReplacement() {
        val choices = GameActions()
        val view = open(choices, "retired-profile")
        assertFalse(run(view).isEnabled)
        assertTrue(text(view).contains("retired-profile is unavailable"))
        val picker = destinationPicker(view)
        picker.selectedIndex = (0 until picker.itemCount).single { picker.getItemAt(it).toString().contains("tablet") }
        waitFor { text(view).contains("Register the Android emulator profile.") }
        assertFalse(run(view).isEnabled)
        picker.selectedIndex =
            (0 until picker.itemCount).single { picker.getItemAt(it).toString().contains("desktop-packaged") }
        waitFor { run(view).isEnabled }
        assertEquals(0, choices.submitted.get())
    }

    private fun open(
        choices: GameActions,
        configured: String?,
    ): JComponent {
        interact {
            openGameRunView(
                project,
                IntellijGameRunSelection(
                    "Beacon Run",
                    IntellijRunSelection.LaunchInputs("client", ":beacon-play"),
                    null,
                    configured,
                ),
                choices,
            )
        }
        val editor = FileEditorManager.getInstance(project)
        return editor.selectedFiles
            .filterIsInstance<SargaEditorFile>()
            .single()
            .view
    }

    private fun destinationPicker(view: JComponent): ComboBox<*> =
        UIUtil.findComponentsOfType(view, ComboBox::class.java).first()

    private fun run(view: JComponent): JButton =
        UIUtil.findComponentsOfType(view, JButton::class.java).single { it.text == "Run Game" }

    private fun text(view: JComponent): String =
        UIUtil.findComponentsOfType(view, JBTextArea::class.java).joinToString("\n") { it.text }

    private fun waitFor(condition: () -> Boolean) {
        interact {
            withTimeout(5_000) {
                while (!withContext(Dispatchers.EDT) { condition() }) delay(20)
            }
        }
    }

    private class GameActions : IntellijGameRunActions {
        val submitted = AtomicInteger()
        private val desktop = RunDestination("desktop-packaged", "macos", "desktop", "5.8.4", "arm64", capabilities)
        private val tablet =
            RunDestination(
                "android-tablet",
                "android",
                "emulator",
                "5.8.4",
                "arm64",
                capabilities,
                prerequisites =
                    listOf(
                        Diagnostic(
                            "ANDROID_PROFILE",
                            "error",
                            "Register the Android emulator profile.",
                            null,
                            null,
                            null,
                        ),
                    ),
            )
        private val packageAction =
            BuildAction(
                "unreal-package-beacon",
                "development",
                listOf("client"),
                "macos",
                "arm64",
                "desktop",
                "unreal",
                "beacon-project-revision",
                listOf("cook", "package"),
                emptyList(),
                "approved-desktop-build",
            )

        override suspend fun destinations() = listOf(tablet, desktop)

        override suspend fun builds(destination: RunDestination): List<BuildAction> {
            assertEquals(desktop, destination)
            return listOf(packageAction)
        }

        override suspend fun start(
            destination: RunDestination,
            build: BuildAction?,
            arguments: List<String>,
            observe: (SargaProgress) -> Unit,
        ): RunSession? {
            assertEquals(desktop, destination)
            assertEquals(packageAction, build)
            assertEmpty(arguments)
            submitted.incrementAndGet()
            return null
        }

        override suspend fun cancel(operation: String) = error("No operation starts without approval.")

        override suspend fun stop(run: RunRef) = error("No game process has started.")

        override suspend fun rerun(
            run: RunRef,
            observe: (SargaProgress) -> Unit,
        ): RunSession? = error("There is no saved run to retry.")

        private companion object {
            val capabilities = CapabilitySet(setOf("run.plan"), emptyMap(), "game-run-review")
        }
    }
}
