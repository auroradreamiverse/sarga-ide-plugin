package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldStarter
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldStarterQuery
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
    fun testStarterReviewUsesTheSdkFilePlanAndShowsEmptyProjectAsAnOption() {
        val sdk = environmentPath("SARGA_SDK_EXECUTABLE")
        val root = Files.createTempDirectory("sarga-intellij-starter-review-").toRealPath()
        try {
            val choices = IntellijScaffoldChoices(requests)
            val snapshot = interact { requests.read { it.openProject(OpenProject(root.toUri())) } }
            val query =
                ScaffoldStarterQuery(snapshot.workspace, root.toUri(), "project", sdk.toString(), snapshot.dialect)
            val starters = interact { requests.read { it.projectStarters(query) } }
            val starter =
                starters.first {
                    it.gameCombinations.isEmpty() && it.prerequisites.isEmpty() && it.toolchain != null
                }
            select("Sarga Starter") { labels ->
                assertTrue(labels.contains("Empty project"))
                labels.single { it.startsWith(starter.id + " ·") }
            }
            val selected = checkNotNull(interact { choices.starter(query) })
            assertEquals(starter, selected.starter)
            val plan = interact { requests.read { it.previewProject(starterRequest(query, starter)) } }
            val detail = choices.detail(plan)
            assertTrue(detail.contains("ring-workshop"))
            assertTrue(detail.contains("build.gradle.kts"))
            assertFalse(Files.exists(Path.of(plan.destination)))

            select("Sarga Starter") { "Empty project" }
            val empty = checkNotNull(interact { choices.starter(query) })
            val offeredEmpty = starters.single { it.id == "empty" && it.wrapperMode == "verified" }
            assertEquals(offeredEmpty, empty.starter)
            assertTrue(offeredEmpty.targetIds.isEmpty())
            assertNull(empty.gameSelection)

            select("Sarga Starter", exit = DialogWrapper.CANCEL_EXIT_CODE) { labels -> labels.first() }
            assertNull(interact { choices.starter(query) })
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    fun testSavedBuildSelectionKeepsTheExactNativeCellAndAllowsCancellation() {
        val (_, target) = imported("SARGA_LSP_DISTANCE_PROJECT", "smoke")
        val build =
            interact { readSavedArtefacts(requests, target, "jvm-class-archive") }
                .first { it.isAvailable() }
                .ref
        val tests = IntellijTestSelection(requests)
        select("Sarga Test Discovery Source") { labels -> labels.single { it.endsWith(build.uri.toString()) } }
        select("Sarga Test Case") { labels ->
            assertTrue(labels.any { it.endsWith(" · incorrect-distance") })
            labels.single { it.endsWith(" · correct-distance") }
        }
        select("Review Sarga Test Cell") { labels -> labels.first() }
        val selection = checkNotNull(interact { tests.select(target) })
        val cell = checkNotNull(selection.choice)
        assertEquals("correct-distance", selection.test.id)
        assertEquals(build, selection.build)
        assertEquals(build.receiptId, cell.build.receiptId)
        assertEquals("supported", cell.availability)
        assertEquals(cell.destinationId, selection.destinations.single().id)
        assertTrue(cell.prerequisites.isEmpty())

        select("Sarga Test Discovery Source", exit = DialogWrapper.CANCEL_EXIT_CODE) { "Project tests" }
        assertNull(interact { tests.select(target) })
    }

    fun testRetryFromAFreshEditorShowsTheFailedCellAndCancelsBeforeExecution() {
        val (snapshot, target) = imported("SARGA_LSP_DISTANCE_PROJECT", "smoke")
        val root = Path.of(snapshot.workspace.root)
        val file = checkNotNull(VfsUtil.findFile(root, true))
        project.service<IntellijAdapter>().projectChanged(
            ProjectChange(snapshot.workspace.root, snapshot.copy(active = target), false),
        )
        UIUtil.dispatchAllInvocationEvents()
        val receipts = interact { readSavedArtefacts(requests, target, "sarga-test-matrix") }
        val retained = checkNotNull(System.getenv("SARGA_LSP_RETAINED_DISTANCE_MATRIX"))
        val current = receipts.single { it.isAvailable() && it.ref.receiptId == retained }
        val failed =
            interact { requests.query<List<TestCaseResult>>(current.ref, SargaWorkflowServer::retainedTests) }
                .single { it.test.id == "incorrect-distance" }
        assertEquals("failed", failed.status)
        assertEquals(retained, failed.native?.matrixReceipt?.receiptId)
        var reviewed = false
        val oldDialog =
            TestDialogManager.setTestDialog { message ->
                assertTrue(message.startsWith("Retry this Sarga test cell?"))
                assertTrue(message.contains("incorrect-distance"))
                assertFalse(message.contains("\ncorrect-distance"))
                reviewed = true
                Messages.NO
            }
        try {
            select("Saved Sarga Test Matrix") { labels -> labels.single { it.startsWith("$retained ·") } }
            select("Retry Sarga Test Cell") { labels ->
                assertEquals(1, labels.size)
                labels.single().also { assertTrue(it.startsWith("incorrect-distance ·")) }
            }
            interact { project.service<IntellijTesting>().retry(file) }
            assertTrue(reviewed)
            val after = interact { readSavedArtefacts(requests, target, "sarga-test-matrix") }
            assertEquals(receipts.map { it.ref.receiptId }.toSet(), after.map { it.ref.receiptId }.toSet())
        } finally {
            TestDialogManager.setTestDialog(oldDialog)
        }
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

    fun testRuntimeInspectionWithNoSessionOffersOnlySavedEvidence() {
        val (_, target) = imported("SARGA_INTELLIJ_COURSE_PROJECT", "course")
        val inspection = IntellijRuntimeInspection(requests, project.service())
        select("Sarga Runtime Inspection", exit = DialogWrapper.CANCEL_EXIT_CODE) { labels ->
            assertEquals(listOf("Saved evidence"), labels)
            labels.single()
        }
        interact { inspection.show(null, target, capture = false) }
        val failure = interact { runCatching { inspection.show(null, target, capture = true) }.exceptionOrNull() }
        assertEquals("Select a managed SDK run to capture runtime evidence.", failure?.message)
    }

    private fun starterRequest(
        query: ScaffoldStarterQuery,
        starter: ScaffoldStarter,
    ): ScaffoldRequest =
        ScaffoldRequest(
            workspace = query.workspace,
            parent = query.parent,
            name = "ring-workshop",
            kind = query.kind,
            sdk = query.sdk,
            dialect = query.dialect,
            starter = null,
            modules = emptyList(),
            capabilities = emptySet(),
            targets = emptyList(),
            wrapper = true,
            selectedStarter = starter,
        )
}
