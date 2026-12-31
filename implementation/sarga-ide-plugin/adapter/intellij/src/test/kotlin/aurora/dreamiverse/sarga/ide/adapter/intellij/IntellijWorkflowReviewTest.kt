package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestCaseResult
import com.intellij.openapi.components.service
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.TestDialogManager
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.ui.components.JBTextArea
import com.intellij.util.ui.UIUtil
import java.nio.file.Files
import java.nio.file.Path

internal class IntellijWorkflowReviewTest : IntellijSdkPlatformTestCase() {
    fun testSavedBuildSelectionKeepsTheExactNativeCellAndAllowsCancellation() {
        val (_, target) = imported("SARGA_LSP_DISTANCE_PROJECT", "smoke")
        val build =
            interact { readSavedArtefacts(requests, target, "jvm-class-archive") }
                .first { it.isAvailable() }
                .ref
        val tests = IntellijTestSelection(requests)
        select("Sarga Test Discovery Source") { labels -> labels.single { it.endsWith(build.uri.toString()) } }
        select("Review Sarga Test Cell") { labels -> labels.first() }
        val selection =
            checkNotNull(
                interact {
                    val (retained, catalogue) = checkNotNull(tests.discover(target))
                    assertTrue(catalogue.any { it.id == "incorrect-distance" })
                    tests.prepare(catalogue.single { it.id == "correct-distance" }, retained)
                },
            )
        val cell = checkNotNull(selection.choice)
        assertEquals("correct-distance", selection.test.id)
        assertEquals(build, selection.build)
        assertEquals(build.receiptId, cell.build.receiptId)
        assertEquals("supported", cell.availability)
        assertEquals(cell.destinationId, selection.destinations.single().id)
        assertTrue(cell.prerequisites.isEmpty())

        select("Sarga Test Discovery Source", exit = DialogWrapper.CANCEL_EXIT_CODE) { "Project tests" }
        assertNull(interact { tests.discover(target) })
    }

    fun testSavedJvmArchiveCanBeReopenedAsReadOnlyPublicApiEvidence() {
        val (_, target) = imported("SARGA_LSP_DISTANCE_PROJECT", "smoke")
        val inventory = interact { readSavedArtefacts(requests, target) }.map { it.ref }
        val receipt = inventory.last { it.format == "jvm-class-archive" }
        val saved = interact { requests.query<ArtefactView>(receipt, SargaWorkflowServer::artefact) }
        val windows = ToolWindowManager.getInstance(project)
        val previous = windows.getToolWindow("Sarga")
        val window = previous ?: windows.registerToolWindow("Sarga") { canCloseContent = true }
        try {
            val projection = IntellijArtefactProjection(requests, project.service())
            select("Inspect Saved SDK Receipt") { labels ->
                assertTrue(labels.contains("Preview capabilities"))
                "Public JVM API"
            }
            interact { projection.open(saved, inventory) }
            val tab = checkNotNull(window.contentManager.selectedContent)
            assertEquals("Public JVM API", tab.displayName)
            val text = checkNotNull(UIUtil.findComponentOfType(tab.component, JBTextArea::class.java))
            assertFalse(text.isEditable)
            assertTrue(text.text.contains("jvmApi"))
        } finally {
            if (previous == null) windows.unregisterToolWindow("Sarga")
        }
    }
}
