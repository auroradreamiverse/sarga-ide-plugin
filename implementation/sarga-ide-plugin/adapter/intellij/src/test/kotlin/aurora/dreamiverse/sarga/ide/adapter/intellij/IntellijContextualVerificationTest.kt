package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ComparisonView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectSnapshot
import com.google.gson.JsonParser
import com.intellij.execution.impl.ConsoleViewImpl
import com.intellij.execution.ui.RunContentDescriptor
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.service
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.ui.components.JBTextArea
import com.intellij.util.ui.UIUtil
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.awt.Component
import java.awt.Container
import java.awt.GraphicsEnvironment
import java.nio.file.Files
import java.nio.file.Path
import javax.swing.JButton

internal class IntellijContextualVerificationTest : IntellijSdkPlatformTestCase() {
    fun testSavedDistanceMatrixComparisonUsesTheSelectedReceiptPair() {
        assertTrue(GraphicsEnvironment.isHeadless())
        val evidence = environmentPath("SARGA_INTELLIJ_VERIFICATION_EVIDENCE")
        val archived = readEvidence<ProjectSnapshot>(evidence.resolve("distance-project.json"))
        val expected = readEvidence<ComparisonView>(evidence.resolve("distance-matrix-comparison.json"))
        val snapshot = interact { requests.read { it.openProject(OpenProject(archived.workspace.root)) } }
        val target = snapshot.targets.single { it.ref.target == "smoke" }.ref
        val receipts = interact { readSavedArtefacts(requests, target, "sarga-test-matrix") }
        val left = receipts.single { it.ref.receiptId == expected.before.receiptId }
        val right = receipts.single { it.ref.receiptId == expected.after.receiptId }
        assertEquals(expected.before.identity, left.ref.identity)
        assertEquals(expected.after.identity, right.ref.identity)
        withWindow { window ->
            val node =
                IntellijInventoryNode(
                    left.ref.format,
                    snapshot,
                    target = target,
                    entry =
                        IntellijInventoryEntry(
                            left.ref.format,
                            left.ref.receiptId,
                            IntellijInventorySelection.Result(left.ref),
                        ),
                )
            val anchor = IntellijActionAnchor(null, node, snapshot.workspace)
            interact { project.service<IntellijMenuContext>().invoke(anchor, "results.inspect") }
            val matrix = checkNotNull(window.contentManager.selectedContent)
            assertEquals("Sarga Test Matrix", matrix.displayName)
            val text = checkNotNull(UIUtil.findComponentOfType(matrix.component, JBTextArea::class.java))
            assertTrue(text.text.contains(left.ref.identity))
            select(
                "Compare Sarga Test Results",
            ) { labels -> labels.single { it.startsWith(right.ref.receiptId.orEmpty()) } }
            val action = checkNotNull(findButton(matrix.component, "Compare Saved Matrices"))
            action.doClick()
            val result =
                interact(15_000) {
                    withTimeout(12_000) {
                        var current = currentComparison(window)
                        while (current == null) {
                            delay(25)
                            current = currentComparison(window)
                        }
                        current
                    }
                }
            assertTrue(result.contains("Before · ${left.ref.receiptId}"))
            assertTrue(result.contains("After · ${right.ref.receiptId}"))
        }
    }

    fun testArchivedBeaconRunLogsStayBoundToTheSelectedClient() {
        assertTrue(GraphicsEnvironment.isHeadless())
        val path = environmentPath("SARGA_INTELLIJ_RESULTS_EVIDENCE")
        val archived = readEvidence<ProjectSnapshot>(path.resolve("beacon-project.json"))
        val historical = readEvidence<IntellijActionContext>(path.resolve("beacon-archived-run-actions.json"))
        val snapshot = interact { requests.read { it.openProject(OpenProject(archived.workspace.root)) } }
        val target = snapshot.targets.single { it.ref.target == "beacon-package" }.ref
        val selected =
            historical.actions
                .single { it.id == "run.results" }
                .candidates
                .single()
        val previous = checkNotNull(selected.workflow?.run)
        val run = previous.copy(build = previous.build.copy(target = target))
        val subject = IntellijActionSubject(workflow = IntellijWorkflowSelection(run = run))
        val context = interact { requests.actionContext(IntellijActionSelection(subject, snapshot.workspace)) }
        val workflow =
            checkNotNull(
                context.actions
                    .single { it.id == "run.results" }
                    .candidates
                    .single()
                    .workflow,
            )
        val consoles = mutableListOf<RunContentDescriptor>()
        captureRunConsoles { consoles.add(it) }
        val runtime = IntellijRuntimeInspection(requests, project.service())
        interact { runtime.showLogs(workflow) }
        val console = consoles.single()
        assertEquals("Sarga logs · ${run.role} · ${run.destinationId}", console.displayName)
        val output = console.executionConsole as ConsoleViewImpl
        output.flushDeferredText()
        val text =
            output.editor
                ?.document
                ?.text
                .orEmpty()
        assertTrue(text.contains("Sarga reported no current logs for the selected run role."))
        assertFalse(text.contains(run.build.uri.toString()))
    }

    private suspend fun currentComparison(window: ToolWindow): String? =
        withContext(Dispatchers.EDT) {
            val result = window.contentManager.selectedContent?.takeIf { it.displayName == "Sarga Test Comparison" }
            result?.let { UIUtil.findComponentOfType(it.component, JBTextArea::class.java)?.text }
        }

    private fun findButton(
        component: Component,
        label: String,
    ): JButton? {
        if (component is JButton && component.text == label) return component
        return (component as? Container)?.components?.firstNotNullOfOrNull { findButton(it, label) }
    }

    private fun withWindow(use: (ToolWindow) -> Unit) {
        val windows = ToolWindowManager.getInstance(project)
        val previous = windows.getToolWindow("Sarga")
        val window = previous ?: windows.registerToolWindow("Sarga") { canCloseContent = true }
        try {
            use(window)
        } finally {
            if (previous == null) windows.unregisterToolWindow("Sarga")
        }
    }

    private inline fun <reified T> readEvidence(path: Path): T =
        decode(JsonParser.parseString(Files.readString(path)).asJsonObject.get("value"))
}
