package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaFrameOutcome
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaRange
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Page
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineEntry
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineGraph
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RenderResult
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SavedMediaFrame
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import com.google.gson.JsonParser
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

    fun testSelectedCourseStageShowsOnlyReceiptsFromItsGraph() {
        assertTrue(GraphicsEnvironment.isHeadless())
        val evidence = environmentPath("SARGA_INTELLIJ_RESULTS_EVIDENCE")
        val course = reopenRecordedProject(evidence.resolve("course-project.json"))
        val target = course.targets.single { it.ref.target == "course" }.ref
        val expected =
            readEvidence<Page<ArtefactView>>(evidence.resolve("course-stage-results.json"))
                .items
                .single { it.metadata["pipelineRef"] == ":course-artefacts" }
        val stage = checkNotNull(expected.metadata["stageId"])
        val proof = checkNotNull(expected.metadata["workflowGraphRevision"])
        val registration =
            interact {
                val grant = courseGrant(target, "pipeline.discover")
                val query = PipelineQuery(target, ":course-artefacts", null, grant)
                requests.query<Page<PipelineEntry>>(query, SargaWorkflowServer::pipelines).items.single()
            }
        val grant = courseGrant(target, "pipeline.inspect")
        val ref = checkNotNull(registration.ref)
        val pipeline = PipelineRequest(target, ref, null, emptyList(), null, grant, registration)
        val graph = interact { requests.query<PipelineGraph>(pipeline, SargaWorkflowServer::pipelineGraph) }
        assertEquals(proof, graph.revision)
        val selection = pipeline.copy(stageId = stage, graphRevision = graph.revision, grant = null)
        val workflow = IntellijWorkflowSelection(pipeline = IntellijPipelineSelection(selection, graph))
        val subject = IntellijActionSubject(workflow = workflow)
        val context = interact { requests.actionContext(IntellijActionSelection(subject, course.workspace)) }
        val action = "pipeline.results"
        val review =
            context.actions
                .single { it.id == action }
                .candidates
                .single()
        val anchor = IntellijActionAnchor(null, null, course.workspace)
        withResultsWindow { window ->
            interact { SargaWorkflowAction.dispatchContextual(project, anchor, action, context.scope, review) }
            assertEquals("Results for $stage", window.contentManager.selectedContent?.displayName)
            val stageResults = resultNodes(window).map { (it.userObject as IntellijResultRow).artefact }
            val match = stageResults.single { it.ref.receiptId == expected.ref.receiptId }
            assertEquals(expected.ref.identity, match.ref.identity)
            assertEquals(setOf(stage), stageResults.map { it.metadata["stageId"] }.toSet())
            assertEquals(setOf(proof), stageResults.map { it.metadata["workflowGraphRevision"] }.toSet())
            selectReceipt(window, checkNotNull(expected.ref.receiptId))
            assertTrue(selectedText(window).contains(expected.ref.identity))
            val reopened =
                interact {
                    IntellijArtefactProjection(requests, project.service()).reopen(match.ref)
                }
            assertEquals(expected.dependencyReceiptIds, reopened.dependencyReceiptIds)
        }
    }

    fun testArchivedBeaconClientResultsExcludeTheBuildReceipt() {
        assertTrue(GraphicsEnvironment.isHeadless())
        val evidence = environmentPath("SARGA_INTELLIJ_RESULTS_EVIDENCE")
        val beacon = reopenRecordedProject(evidence.resolve("beacon-project.json"))
        val target = beacon.targets.single { it.ref.target == "beacon-package" }.ref
        val recorded = readEvidence<IntellijActionContext>(evidence.resolve("beacon-archived-run-actions.json"))
        val review =
            recorded.actions
                .single { it.id == "run.results" }
                .candidates
                .single()
        val previous = checkNotNull(review.workflow?.run)
        val run = previous.copy(build = previous.build.copy(target = target))
        val entry = IntellijInventoryEntry(run.role, run.destinationId, IntellijInventorySelection.Run(run))
        val node = IntellijInventoryNode(run.role, beacon, target = target, entry = entry)
        withResultsWindow { window ->
            val anchor = IntellijActionAnchor(null, node, beacon.workspace)
            interact { project.service<IntellijMenuContext>().invoke(anchor, "run.results") }
            assertEquals("Sarga Run Results · ${run.role}", window.contentManager.selectedContent?.displayName)
            assertTrue(selectedText(window).contains("SDK operation · ${run.nativeOperationId}"))
            assertTrue(resultNodes(window).isEmpty())
            assertTrue(selectedText(window).contains("no retained outputs or logs for this role"))
            assertFalse(selectedText(window).contains(checkNotNull(run.build.receiptId)))
        }
    }

    private fun reopenRecordedProject(path: Path): ProjectSnapshot {
        val root = readEvidence<ProjectSnapshot>(path).workspace.root
        return interact { requests.read { it.openProject(OpenProject(root)) } }
    }

    private fun courseGrant(
        target: TargetRef,
        action: String,
    ) = ActionGrant(target.workspace, action, true, target.graphFingerprint, "Review Course pipeline")

    private inline fun <reified T> readEvidence(path: Path): T =
        decode(JsonParser.parseString(Files.readString(path)).asJsonObject.get("value"))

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
        val row = resultNodes(window).single { (it.userObject as IntellijResultRow).artefact.ref.receiptId == id }
        tree.selectionPath = TreePath(row.path)
    }

    private fun resultNodes(window: ToolWindow): List<DefaultMutableTreeNode> {
        val panel = checkNotNull(window.contentManager.selectedContent).component
        val tree = checkNotNull(UIUtil.findComponentOfType(panel, Tree::class.java))
        val root = tree.model.root as DefaultMutableTreeNode
        return root
            .depthFirstEnumeration()
            .asSequence()
            .filterIsInstance<DefaultMutableTreeNode>()
            .filter { it.userObject is IntellijResultRow }
            .toList()
    }

    private fun selectedText(window: ToolWindow): String {
        val panel = checkNotNull(window.contentManager.selectedContent).component
        val text = checkNotNull(UIUtil.findComponentOfType(panel, JBTextArea::class.java))
        assertFalse(text.isEditable)
        return text.text
    }
}
