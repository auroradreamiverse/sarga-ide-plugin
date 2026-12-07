package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Page
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import com.intellij.openapi.components.service
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.TestDialogManager
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.ui.components.JBTextArea
import com.intellij.util.ui.UIUtil
import java.nio.file.Files
import java.nio.file.Path

internal class IntellijStoryboardProductionTest : IntellijSdkPlatformTestCase() {
    fun testHarbourProductionRequiresReviewAndPublishesTheExactShotPreview() {
        val source = environmentPath("SARGA_LSP_HARBOUR_PROJECT")
        val root = Files.createTempDirectory("sarga-intellij-harbour-production-").toRealPath()
        try {
            copyFixtureInputs(source, root)
            verifyStoryboard(root)
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    private fun verifyStoryboard(root: Path) {
        val snapshot = importedProject(root, "Harbour storyboard")
        val target = snapshot.targets.single { it.ref.target == "main" }.ref
        val file = checkNotNull(VfsUtil.findFile(root, true))
        project.service<IntellijAdapter>().projectChanged(
            ProjectChange(snapshot.workspace.root, snapshot.copy(active = target), false),
        )
        UIUtil.dispatchAllInvocationEvents()
        val listed =
            interact(
                240_000,
            ) { requests.query<Page<StoryboardView>>(BoardList(target, null), SargaWorkflowServer::storyboards) }
        val board =
            interact(
                240_000,
            ) { requests.query<StoryboardView>(listed.items.single().board, SargaWorkflowServer::storyboard) }
        val shot = board.shots.single { it.id == "arrival" }
        val windows = ToolWindowManager.getInstance(project)
        val prior = windows.getToolWindow("Sarga")
        val window = prior ?: windows.registerToolWindow("Sarga") { canCloseContent = true }
        try {
            val before = outputReceipts(target)
            reviewProduction(file, board, shot.title, Messages.NO)
            assertEquals(before, outputReceipts(target))
            assertEquals(board.title, window.contentManager.selectedContent?.displayName)

            val actionRevision = reviewProduction(file, board, "Whole board", Messages.YES)
            val output = (outputReceipts(target) - before).single()
            verifyReceipt(window, board, actionRevision, output)
        } finally {
            if (prior == null) windows.unregisterToolWindow("Sarga")
        }
    }

    private fun reviewProduction(
        file: VirtualFile,
        board: StoryboardView,
        scope: String,
        answer: Int,
    ): String {
        select("Sarga Storyboard") { labels -> labels.single { it == "${board.title} · ${board.revision}" } }
        select("Storyboard Production Scope") { labels -> labels.single { it == scope } }
        select(
            "SDK Storyboard Action",
        ) { labels -> labels.single { it == "harbour-arrival · installed · :harbour-page" } }
        var revision: String? = null
        val previous =
            TestDialogManager.setTestDialog { message ->
                assertTrue(
                    message.lines().containsAll(
                        listOf(
                            board.title,
                            board.revision,
                            scope,
                            "harbour-arrival",
                            "installed",
                            ":harbour-page",
                        ),
                    ),
                )
                val lines = message.lines()
                revision = lines[lines.indexOf("harbour-arrival") + 1]
                answer
            }
        try {
            interact(600_000) { project.service<IntellijCreativeViews>().storyboard(file, run = true) }
            return checkNotNull(revision).also { assertTrue(it.isNotBlank()) }
        } finally {
            TestDialogManager.setTestDialog(previous)
        }
    }

    private fun outputReceipts(target: TargetRef): Set<ArtefactRef> =
        interact { readSavedArtefacts(requests, target, "sarga.rendering.frame-sequence-files") }.map { it.ref }.toSet()

    private fun verifyReceipt(
        window: ToolWindow,
        board: StoryboardView,
        actionRevision: String,
        output: ArtefactRef,
    ) {
        val panel = checkNotNull(window.contentManager.selectedContent)
        assertEquals("Storyboard Outputs", panel.displayName)
        val text = checkNotNull(UIUtil.findComponentOfType(panel.component, JBTextArea::class.java))
        assertFalse(text.isEditable)
        assertTrue(text.text.contains(board.board.identity))
        assertTrue(text.text.contains(output.identity))
        val current = interact(240_000) { requests.query<StoryboardView>(board.board, SargaWorkflowServer::storyboard) }
        val preview = current.savedPreviews.single { it.content.receiptId == output.receiptId }
        assertEquals("current", preview.availability)
        assertEquals(actionRevision, preview.actionRevision)
        assertEquals("installed", preview.profileId)
        assertEquals(output.identity, preview.content.digest)
        assertTrue(Files.exists(Path.of(output.uri)))
    }
}
