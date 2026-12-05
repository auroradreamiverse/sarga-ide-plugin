package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Page
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineEntry
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import com.intellij.openapi.components.service
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.TestDialogManager
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBTextArea
import com.intellij.util.ui.UIUtil
import java.nio.file.Path

internal class IntellijCreativeWorkflowTest : IntellijSdkPlatformTestCase() {
    fun testPipelineGraphShowsTheAuthoredStagesAndDeclinesNativeExecution() =
        lotusTarget(":lotus-ring", "main") { target, file, window ->
            val registration =
                interact {
                    val grant =
                        ActionGrant(
                            target.workspace,
                            "pipeline.discover",
                            true,
                            target.graphFingerprint,
                            "Review Studio Assets",
                        )
                    val query = PipelineQuery(target, ":lotus-m1-studio-assets", null, grant)
                    requests.query<Page<PipelineEntry>>(query, SargaWorkflowServer::pipelines).items.single()
                }
            var reviewedRun = false
            val previous =
                TestDialogManager.setTestDialog { message ->
                    when {
                        message.startsWith("Discover the SDK pipelines") -> {
                            Messages.YES
                        }

                        message.startsWith("Open ${registration.name} at ") -> {
                            Messages.YES
                        }

                        message.startsWith("Run Whole pipeline at ") -> {
                            assertTrue(message.substringAfter(" at ").removeSuffix("?").isNotBlank())
                            reviewedRun = true
                            Messages.NO
                        }

                        else -> {
                            error("Unexpected pipeline review: $message")
                        }
                    }
                }
            val before = interact { readSavedArtefacts(requests, target) }.map { it.ref }.toSet()
            try {
                select("Sarga Pipeline") { labels -> labels.single { it.startsWith(registration.name + " ·") } }
                select("Pipeline Execution Scope") { labels ->
                    assertTrue(labels.size > 1)
                    "Whole pipeline"
                }
                interact(180_000) { project.service<IntellijCreativeViews>().pipeline(file, run = true) }
                assertTrue(reviewedRun)
                val graph = selectedText(window)
                assertTrue("Stage dependencies" in graph.text)
                assertTrue("Typed handoffs" in graph.text)
                assertTrue("Pipeline outputs" in graph.text)
                assertTrue("studio/cup-petal-json.blend" in graph.text)
                assertFalse(graph.isEditable)
                val after = interact { readSavedArtefacts(requests, target) }.map { it.ref }.toSet()
                assertEquals(before, after)
            } finally {
                TestDialogManager.setTestDialog(previous)
            }
        }

    fun testStoryboardOpensTheSavedLotusRingShotInTheEditor() =
        lotusTarget(":lotus-ring-production", "storyboards") { target, file, window ->
            val summary =
                interact {
                    requests.query<Page<StoryboardView>>(BoardList(target, null), SargaWorkflowServer::storyboards)
                }.items.single()
            val board = interact { requests.query<StoryboardView>(summary.board, SargaWorkflowServer::storyboard) }
            val hero = board.shots.single { it.id == "entry-c9a05" }
            select("Sarga Storyboard") { labels -> labels.single { it.startsWith(summary.title + " ·") } }
            select("Preview Storyboard") { labels -> labels.single { it == hero.title } }
            interact { project.service<IntellijCreativeViews>().storyboard(file, run = false) }
            val preview = checkNotNull(window.contentManager.selectedContent)
            assertEquals(hero.title, preview.displayName)
            val image = checkNotNull(UIUtil.findComponentOfType(preview.component, JBLabel::class.java))
            assertTrue(image.icon.iconWidth > 0 && image.icon.iconHeight > 0)
            val media = selectedText(window)
            assertTrue(media.text.contains("product_hero_key.png"))
            assertTrue(media.text.contains(board.board.identity))
            assertFalse(media.isEditable)
        }

    fun testClosingTheStoryboardPreviewPickerKeepsTheAuthoredBoardVisible() =
        lotusTarget(":lotus-ring-production", "storyboards") { target, file, window ->
            val boards =
                interact {
                    requests.query<Page<StoryboardView>>(BoardList(target, null), SargaWorkflowServer::storyboards)
                }
            val board = boards.items.single()
            select("Sarga Storyboard") { labels -> labels.single { it.startsWith(board.title + " ·") } }
            select("Preview Storyboard", exit = DialogWrapper.CANCEL_EXIT_CODE) { labels -> labels.first() }
            interact { project.service<IntellijCreativeViews>().storyboard(file, run = false) }
            assertEquals(board.title, window.contentManager.selectedContent?.displayName)
            val text = selectedText(window)
            assertTrue(text.text.contains(board.revision))
            assertTrue(text.text.contains("product_hero_key.png"))
            assertFalse(text.isEditable)
        }

    private fun lotusTarget(
        module: String,
        name: String,
        exercise: (TargetRef, VirtualFile, ToolWindow) -> Unit,
    ) {
        val root = environmentPath("SARGA_LSP_LOTUS_PROJECT")
        val snapshot = importedProject(root, name)
        val target = snapshot.targets.single { it.ref.module == module && it.ref.target == name }.ref
        val file = checkNotNull(VfsUtil.findFile(root, true))
        activate(snapshot, target)
        val windows = ToolWindowManager.getInstance(project)
        val prior = windows.getToolWindow("Sarga")
        val window = prior ?: windows.registerToolWindow("Sarga") { canCloseContent = true }
        try {
            exercise(target, file, window)
        } finally {
            if (prior == null) windows.unregisterToolWindow("Sarga")
        }
    }

    private fun activate(
        snapshot: ProjectSnapshot,
        target: TargetRef,
    ) {
        project.service<IntellijAdapter>().projectChanged(
            ProjectChange(Path.of(snapshot.workspace.root).toUri(), snapshot.copy(active = target), false),
        )
        UIUtil.dispatchAllInvocationEvents()
    }

    private fun selectedText(window: ToolWindow): JBTextArea {
        val content = checkNotNull(window.contentManager.selectedContent)
        return checkNotNull(UIUtil.findComponentOfType(content.component, JBTextArea::class.java))
    }
}
