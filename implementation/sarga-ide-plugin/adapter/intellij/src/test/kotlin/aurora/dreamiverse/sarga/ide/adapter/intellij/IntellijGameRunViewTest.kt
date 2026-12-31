package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildAction
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CapabilitySet
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineGraph
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineNode
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineRun
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunDestination
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunSession
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RuntimeCapture
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RuntimeCaptureOption
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RuntimeGameRecord
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RuntimeObservation
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.ui.ComboBox
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBTextArea
import com.intellij.util.ui.UIUtil
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.awt.GraphicsEnvironment
import java.net.URI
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

    fun testDebugGameReviewUsesTheSameExactEntryRoleAndDesktopBuild() {
        val choices = GameActions()
        val view = open(choices, null, debug = true)
        val button = UIUtil.findComponentsOfType(view, JButton::class.java).single { it.text == "Debug Game" }
        val fields = UIUtil.findComponentsOfType(view, JBLabel::class.java).map { it.text }
        assertTrue(fields.containsAll(listOf("Entry · :beacon-play", "Role · client")))
        assertTrue(destinationPicker(view).selectedItem.toString().contains("desktop-packaged"))
        assertTrue(button.isEnabled)
        assertEquals(0, choices.submitted.get())
        button.doClick()
        waitFor { choices.submitted.get() == 1 }
    }

    fun testExplainsUnavailablePreferenceAndAllowsACompatibleReplacement() {
        val choices = GameActions()
        val view = open(choices, "retired-profile")
        assertFalse(run(view).isEnabled)
        assertTrue(text(view).contains("retired-profile is unavailable"))
        val picker = destinationPicker(view)
        picker.selectedIndex = (0 until picker.itemCount).single { picker.getItemAt(it).toString().contains("tablet") }
        waitFor { destinationPicker(view).isEnabled && text(view).contains("Register the Android emulator profile.") }
        assertFalse(run(view).isEnabled)
        val current = destinationPicker(view)
        current.selectedIndex =
            (0 until current.itemCount).single { current.getItemAt(it).toString().contains("desktop-packaged") }
        waitFor { run(view).isEnabled }
        assertEquals(0, choices.submitted.get())
    }

    fun testDebugEvidenceKeepsThePausedRoleAndReopensItsCapturedCheckpoint() {
        val receipt = stageReceipts().getValue("band").single().copy(format = "sarga-runtime-trace")
        val run = RunRef("beacon-client", receipt, "desktop-packaged", "client", "41")
        val trace = RuntimeCaptureOption("trace", receipt.format, "checkpoint", "supported", "client-1", emptyList())
        val observation =
            RuntimeObservation(
                run,
                "/Game/BeaconCourse",
                "live",
                1L,
                emptyList(),
                revision = "client-1",
                gameRecords = listOf(RuntimeGameRecord("visual", 1L, "CourseCamera", mapOf("active" to "true"))),
                captureOptions = listOf(trace),
            )
        val evidence =
            IntellijDebugEvidence(
                project.service<IntellijRequests>(),
                IntellijDebugEvidenceActions(
                    read = { selected, saved ->
                        assertEquals(run, selected)
                        if (saved == null) {
                            observation
                        } else {
                            assertEquals(receipt, saved)
                            observation.copy(mode = "recorded", availability = "retained")
                        }
                    },
                    capture = { selected, reviewed, option ->
                        assertEquals(run, selected)
                        assertEquals(observation, reviewed)
                        assertEquals(trace, option)
                        RuntimeCapture(
                            run = run,
                            artefact = receipt,
                            scene = null,
                            frame = null,
                            profile = "desktop",
                            settings = emptyMap(),
                            kind = trace.id,
                            observationSequence = observation.sequence,
                        )
                    },
                    open = { error("A recorded checkpoint reopens inside Debug.") },
                ),
            )
        evidence.accept(IntellijDebuggerUpdate(run, "Paused"))
        UIUtil.findComponentsOfType(evidence, JButton::class.java).single { it.text == "Gameplay" }.doClick()
        waitFor { text(evidence).contains("Paused · live · client") && text(evidence).contains("CourseCamera") }
        UIUtil.findComponentsOfType(evidence, JButton::class.java).single { it.text == "trace" }.doClick()
        waitFor {
            UIUtil.findComponentsOfType(evidence, JButton::class.java).any { it.text == "View Recorded Evidence" }
        }
        UIUtil
            .findComponentsOfType(evidence, JButton::class.java)
            .single { it.text == "View Recorded Evidence" }
            .doClick()
        waitFor { text(evidence).contains("Recorded · recorded · client") }
        evidence.close()
    }

    fun testRunResultsDistinguishTheEmptyInvocationFromItsLog() {
        val first = IntellijRunProgressView(project, interactiveLogs = true)
        val second = IntellijRunProgressView(project, interactiveLogs = true)
        val log = stageReceipts().getValue("band").single().copy(format = "log")
        first.completeOutputs(listOf(log), runId = "beacon-client")
        second.completeOutputs(emptyList(), runId = "beacon-editor")
        UIUtil.findComponentsOfType(first, JButton::class.java).single { it.text == "Run Results" }.doClick()
        val labels = UIUtil.findComponentsOfType(first, JBLabel::class.java).map(JBLabel::getText)
        val other = UIUtil.findComponentsOfType(second, JBLabel::class.java).map(JBLabel::getText)
        assertTrue("Artefacts from this run" in labels)
        assertTrue("No artefacts for this run." in labels)
        assertTrue("Invocation · beacon-client" in labels)
        assertFalse("Invocation · beacon-editor" in labels)
        assertFalse("Invocation · beacon-client" in other)
        UIUtil.findComponentsOfType(first, JButton::class.java).single { it.text == "Logs" }.doClick()
        val logText = UIUtil.findComponentsOfType(first, JBTextArea::class.java).single().text
        assertTrue(logText.contains(log.uri.toString()))
    }

    fun testKeepsSdkGraphDependenciesAndStageReceiptsTogether() {
        val view = IntellijRunProgressView(project, interactiveLogs = true)
        val observe = view.begin(observesPipeline = true)
        val refs = stageReceipts()
        val snapshot = pipelineSnapshot(refs)
        val update =
            SargaProgress(
                "band",
                null,
                emptyList(),
                listOf(Diagnostic("REUSED", "info", "Current Band", null, null, null)),
                wireJson.toJsonTree(snapshot),
                OperationPhase.REUSED,
                "reviewed-lotus-run",
                1L,
            )
        observe(update)
        waitFor { UIUtil.findComponentsOfType(view, JBLabel::class.java).any { it.text == "← band, diamond" } }
        val select = UIUtil.findComponentsOfType(view, JButton::class.java).single { it.text.startsWith("band ·") }
        select.doClick()
        observe(update.copy(stage = "ring", phase = OperationPhase.COMPLETED, sequence = 2L))
        waitFor {
            val buttons = UIUtil.findComponentsOfType(view, JButton::class.java)
            buttons.any { it.text.contains("band-receipt") } && buttons.none { it.text.contains("diamond-receipt") }
        }
        val selected = UIUtil.findComponentsOfType(view, JButton::class.java).single { it.text.startsWith("band ·") }
        assertTrue(selected.isSelected)
        view.close()
    }

    private fun stageReceipts(): Map<String, List<ArtefactRef>> =
        listOf("band", "diamond").associateWith { stage ->
            val uri = URI.create("file:///lotus/output/$stage.blend")
            listOf(
                ArtefactRef(
                    uri,
                    "sarga.blender.workspace-blend",
                    "$stage-digest",
                    null,
                    "lotus-run",
                    null,
                    "$stage-receipt",
                ),
            )
        }

    private fun pipelineSnapshot(refs: Map<String, List<ArtefactRef>>): PipelineRun {
        val reference = ArtefactRef(URI.create("file:///lotus/ring.yaml"), "yaml", "saved-yaml", null, null, null)
        val nodes =
            listOf("band", "diamond", "ring").map { id ->
                PipelineNode(id, id, emptyMap(), emptyMap(), null, null)
            }
        val graph =
            PipelineGraph(
                reference,
                "reviewed-lotus-assembly",
                nodes,
                emptyList(),
                dependencies = mapOf("ring" to listOf("band", "diamond")),
            )
        return PipelineRun(
            graph,
            reference,
            mapOf("band" to OperationPhase.REUSED),
            refs.values.flatten(),
            emptyList(),
            refs,
        )
    }

    private fun open(
        choices: GameActions,
        configured: String?,
        debug: Boolean = false,
    ): JComponent {
        interact {
            openGameRunView(
                project,
                IntellijGameRunSelection(
                    "Beacon Run",
                    IntellijRunSelection.LaunchInputs("client", ":beacon-play"),
                    null,
                    configured,
                    debug,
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
