package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaFrameOutcome
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaRange
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RenderResult
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SavedMediaFrame
import com.intellij.openapi.components.service
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.treeStructure.Tree
import com.intellij.util.ui.UIUtil
import org.junit.Assume.assumeTrue
import java.awt.GraphicsEnvironment
import java.nio.file.Files
import java.nio.file.Path
import javax.swing.ImageIcon
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.TreePath

internal class IntellijScopedResultsTest : IntellijSdkPlatformTestCase() {
    fun testProjectAndTargetResultsReopenTheExactSavedBlenderReceipt() =
        withSavedFrame { studio, receipt ->
            val target = checkNotNull(receipt.ref.target)
            val id = checkNotNull(receipt.ref.receiptId)
            val results = project.service<IntellijScopedResults>()
            withResultsWindow { window ->
                val root = IntellijInventoryNode(studio.workspace.id, studio)
                val anchor = IntellijActionAnchor(null, root, studio.workspace)
                interact { project.service<IntellijMenuContext>().invoke(anchor, "results.project") }
                assertEquals("Sarga Project Results", window.contentManager.selectedContent?.displayName)
                selectReceipt(window, id)
                assertTrue(selectedText(window).contains(receipt.ref.identity))
                interact { results.workspace(studio.workspace, target) }
                assertEquals(
                    "Results for ${target.module} · ${target.target}",
                    window.contentManager.selectedContent?.displayName,
                )
                selectReceipt(window, id)
                assertTrue(selectedText(window).contains("Receipt · $id"))

                val frame = SavedMediaFrame("main", "sarga.blender.render-tool", 0, "main")
                val evidence = IntellijEvidenceSelection(result = receipt.ref, frame = frame)
                val selection = IntellijActionSelection(IntellijActionSubject(evidence = evidence), target.workspace)
                val context = interact { requests.actionContext(selection) }
                val review =
                    context.actions
                        .single { it.id == "results.preview" }
                        .candidates
                        .single()
                assertEquals(frame, review.evidence?.media?.savedFrame)
                interact { results.contextual("results.preview", context.scope, review) }
                assertEquals("Sarga Media", window.contentManager.selectedContent?.displayName)
                val panel = checkNotNull(window.contentManager.selectedContent).component
                val rendered = checkNotNull(UIUtil.findComponentOfType(panel, JBLabel::class.java))
                val path = Path.of((rendered.icon as ImageIcon).description)
                assertTrue(path.startsWith(Path.of(receipt.ref.uri)) && Files.isRegularFile(path))
                assertTrue(selectedText(window).contains(receipt.ref.identity))
            }
        }

    fun testCancelledBlenderRenderKeepsEarlierPublishedReceiptAndReportedOutcome() =
        withSavedFrame { _, receipt ->
            val target = checkNotNull(receipt.ref.target)
            val input = MediaRequest(target, receipt.ref, "beauty", 0, 1, null, null)
            val evidence = IntellijRenderEvidence()
            val first =
                RenderResult(
                    input,
                    listOf(receipt.ref),
                    emptyList(),
                    emptyList(),
                    listOf(MediaFrameOutcome(MediaRange("frames", 0, 1), "produced", receipt.ref, emptyList())),
                )
            evidence.progress(
                SargaProgress(
                    "render-frame",
                    50,
                    first.outputs,
                    emptyList(),
                    wireJson.toJsonTree(first),
                    OperationPhase.RUNNING,
                ),
            )
            evidence.progress(
                SargaProgress("cancelled", null, emptyList(), emptyList(), null, OperationPhase.CANCELLED),
            )
            evidence.finish(OperationPhase.CANCELLED)
            val retained = evidence.snapshot(receipt.ref)
            assertEquals(listOf(receipt.ref), retained.receipts.map { it.ref })
            assertTrue(retained.summary.contains("Frame outcomes  0–0 · produced"))
            assertTrue(retained.summary.contains("Operation status  cancelled"))
            assertTrue(retained.summary.contains(receipt.ref.identity))
        }

    private fun withSavedFrame(verify: (ProjectSnapshot, ArtefactView) -> Unit) {
        assertTrue(GraphicsEnvironment.isHeadless())
        val root = environmentPath("SARGA_BLENDER_RENDER_PROJECT")
        val expected = System.getenv("SARGA_BLENDER_RENDER_OUTPUT_RECEIPT")
        assumeTrue("Set the exact Blender frame receipt from the installed SDK.", expected != null)
        val studio = interact { requests.read { it.openProject(OpenProject(root.toUri())) } }
        val target = studio.targets.single { it.ref.target == "main" }.ref
        val receipts =
            interact {
                readScopedArtefacts(requests, ArtefactQuery(target, "sarga.blender.rendered-frame-files", null, null))
            }
        val receipt = receipts.single { it.ref.receiptId == expected }
        assertTrue(receipt.isAvailable())
        verify(studio, receipt)
    }

    private fun withResultsWindow(check: (ToolWindow) -> Unit) {
        val windows = ToolWindowManager.getInstance(project)
        val existing = windows.getToolWindow("Sarga")
        val window = existing ?: windows.registerToolWindow("Sarga") { canCloseContent = true }
        try {
            check(window)
        } finally {
            if (existing == null) windows.unregisterToolWindow("Sarga")
        }
    }

    private fun selectReceipt(
        window: ToolWindow,
        id: String,
    ) {
        val panel = checkNotNull(window.contentManager.selectedContent).component
        val tree = checkNotNull(UIUtil.findComponentOfType(panel, Tree::class.java))
        val root = tree.model.root as DefaultMutableTreeNode
        val row =
            root.depthFirstEnumeration().asSequence().filterIsInstance<DefaultMutableTreeNode>().single {
                (it.userObject as? IntellijResultRow)?.artefact?.ref?.receiptId == id
            }
        tree.selectionPath = TreePath(row.path)
    }

    private fun selectedText(window: ToolWindow): String {
        val panel = checkNotNull(window.contentManager.selectedContent).component
        val text = checkNotNull(UIUtil.findComponentOfType(panel, JBTextArea::class.java))
        assertFalse(text.isEditable)
        return text.text
    }
}
