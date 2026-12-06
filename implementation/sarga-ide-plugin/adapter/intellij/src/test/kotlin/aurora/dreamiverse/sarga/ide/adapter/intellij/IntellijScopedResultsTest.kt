package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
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
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.service
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.TestDialogManager
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.treeStructure.Tree
import com.intellij.util.ui.UIUtil
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assume.assumeTrue
import java.awt.GraphicsEnvironment
import java.nio.file.Files
import java.nio.file.Path
import javax.swing.ImageIcon
import javax.swing.JButton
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

    fun testSavedImportOpensOnlyResultsForItsProducingStageAndGraph() =
        withSavedCourseImport { studio, receipt ->
            val id = checkNotNull(receipt.ref.receiptId)
            val output = interact { requests.query<ArtefactView>(receipt.ref, SargaWorkflowServer::artefact) }
            val stage = output.metadata["stageId"] ?: checkNotNull(output.ref.buildEvidence?.stageId)
            val pipeline = output.metadata["pipelineRef"]
            val graph = output.metadata["workflowGraphRevision"]
            val results = project.service<IntellijScopedResults>()
            withResultsWindow { window ->
                interact { results.workspace(studio.workspace, receipt.ref.target) }
                selectReceipt(window, id)
                chooseResultAction(window, "View Producing Stage", "Results for $stage")
                val stageResults = resultNodes(window).map { (it.userObject as IntellijResultRow).artefact }
                assertTrue(stageResults.any { it.ref == receipt.ref })
                assertTrue(stageResults.all { (it.metadata["stageId"] ?: it.ref.buildEvidence?.stageId) == stage })
                if (pipeline != null) assertTrue(stageResults.all { it.metadata["pipelineRef"] == pipeline })
                if (graph != null) assertTrue(stageResults.all { it.metadata["workflowGraphRevision"] == graph })
            }
        }

    fun testRelatedInputsReopenTheExactDependenciesUsingTheProjectInventory() =
        withSavedCourseImport { studio, receipt ->
            val results = project.service<IntellijScopedResults>()
            val dependencies = expectedDependencies(studio, receipt)
            withResultsWindow { window ->
                interact { results.present("Retained Course import", listOf(receipt)) }
                chooseResultAction(window, "Open Related Input", "Inputs for ${receipt.ref.receiptId}")
                assertEquals(dependencies.toSet(), displayedRefs(window).toSet())
                assertFalse(receipt.ref in displayedRefs(window))
            }
        }

    fun testRelatedInputsKeepTheExactReceiptWhenTheResultsAlreadyContainItsDependencies() =
        withSavedCourseImport { studio, receipt ->
            val results = project.service<IntellijScopedResults>()
            val dependencies = expectedDependencies(studio, receipt)
            val rows = interact { results.projectReceipts(studio.workspace) }.items
            withResultsWindow { window ->
                interact { results.present("Saved Course results", rows) }
                selectReceipt(window, checkNotNull(receipt.ref.receiptId))
                chooseResultAction(window, "Open Related Input", "Inputs for ${receipt.ref.receiptId}")
                assertEquals(dependencies.toSet(), displayedRefs(window).toSet())
                assertFalse(receipt.ref in displayedRefs(window))
            }
        }

    fun testCompareDoesNotOfferTheSelectedReceiptOrAnInputOfAnotherFormat() =
        withSavedFrame { studio, receipt ->
            val results = project.service<IntellijScopedResults>()
            val dependencies = expectedDependencies(studio, receipt)
            val rows = interact { results.projectReceipts(studio.workspace) }.items
            val different = rows.first { it.ref in dependencies && it.ref.format != receipt.ref.format }
            withResultsWindow { window ->
                interact { results.present("Compare Blender evidence", listOf(receipt, different)) }
                selectReceipt(window, checkNotNull(receipt.ref.receiptId))
                val selected = window.contentManager.selectedContent
                val notices = mutableListOf<String>()
                val original =
                    TestDialogManager.setTestDialog { message ->
                        notices.add(message)
                        Messages.OK
                    }
                try {
                    resultButton(window, "Compare…").doClick(0)
                    awaitResult("the empty comparison prompt") { notices.isNotEmpty() }
                    assertEquals(listOf("Sarga returned no eligible selections."), notices)
                    assertSame(selected, window.contentManager.selectedContent)
                } finally {
                    TestDialogManager.setTestDialog(original)
                }
            }
        }

    fun testCurrentCourseStageExcludesAReceiptFromAnOlderGraph() {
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
        assertFalse("The recorded fixture must represent a different graph", proof == graph.revision)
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
            assertFalse(stageResults.any { it.ref.receiptId == expected.ref.receiptId })
            assertTrue(stageResults.all { it.metadata["stageId"] == stage })
            assertTrue(stageResults.all { it.metadata["workflowGraphRevision"] == graph.revision })
            assertTrue(selectedText(window).contains("Selected graph · ${graph.revision}"))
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

    fun testGameResultsUsesTheExactCandidateTargetAndRetainsItsSavedImport() =
        withSavedCourseImport { studio, receipt ->
            val owner = checkNotNull(receipt.ref.target)
            val action = resultCandidate(receipt.ref)
            val scope = IntellijActionScope(null, null, null, null, null)
            withResultsWindow { window ->
                interact { scoped.contextual("game.results", scope, action) }
                assertEquals(
                    "Results for ${owner.module} · ${owner.target}",
                    window.contentManager.selectedContent?.displayName,
                )
                val inventory = displayedRefs(window)
                assertTrue(inventory.contains(receipt.ref))
                assertTrue(inventory.all { it.target == owner })
                assertEquals(studio.workspace, owner.workspace)
            }
        }

    fun testResultsRequiresAnOpenProjectBeforeDiscoveringWorkspaceReceipts() {
        val scope = IntellijActionScope(null, null, null, null, null)
        val issue = interact { runCatching { scoped.contextual("results.project", scope, null) }.exceptionOrNull() }
        assertEquals("Select the current Sarga project.", issue?.message)
    }

    fun testResultsInspectRequiresAnExactSelectedReceipt() {
        val scope = IntellijActionScope(null, null, null, null, null)
        val issue = interact { runCatching { scoped.contextual("results.inspect", scope, null) }.exceptionOrNull() }
        assertEquals("Select the exact Sarga result.", issue?.message)
    }

    fun testAnUnavailableSavedResultSurfacesTheSdkReasonBeforeOpeningAnyView() =
        withSavedCourseImport { studio, receipt ->
            val reason =
                Diagnostic(
                    "RESULT_RECEIPT_SUPERSEDED",
                    "error",
                    "Discover the current asset receipt.",
                    null,
                    null,
                    null,
                )
            val action = resultCandidate(receipt.ref).copy(diagnostic = reason)
            val scope = IntellijActionScope(studio.workspace, null, null, null, null)
            val issue =
                interact { runCatching { scoped.contextual("results.inspect", scope, action) }.exceptionOrNull() }
            assertEquals(reason.description(), issue?.message)
        }

    fun testInspectRetainedImportShowsExactReceiptAndLineageWhenProjectionIsDeclined() =
        withSavedCourseImport { studio, receipt ->
            val id = checkNotNull(receipt.ref.receiptId)
            val actual = interact { requests.query<ArtefactView>(receipt.ref, SargaWorkflowServer::artefact) }
            val scope = IntellijActionScope(studio.workspace, null, null, null, null)
            select("Inspect Saved SDK Receipt", exit = DialogWrapper.CANCEL_EXIT_CODE) { labels ->
                assertTrue(labels.contains("Native inventory"))
                labels.single { it == "Preview capabilities" }
            }
            withResultsWindow { window ->
                interact { scoped.contextual("results.inspect", scope, resultCandidate(receipt.ref)) }
                assertEquals(
                    actual.metadata["nativeKind"] ?: "Saved Artefact",
                    window.contentManager.selectedContent?.displayName,
                )
                val details = selectedText(window)
                assertTrue(details.contains("Receipt · $id"))
                assertTrue(details.contains(receipt.ref.identity))
                for (dependency in IntellijEvidenceViews.inputReceipts(actual)) {
                    assertTrue(details.contains("Input receipt · $dependency"))
                }
            }
        }

    fun testStaleImportDigestCannotOpenAnotherVersionOfTheSameReceipt() =
        withSavedCourseImport { studio, receipt ->
            val scope = IntellijActionScope(studio.workspace, null, null, null, null)
            val changed = resultCandidate(receipt.ref.copy(identity = "0".repeat(64)))
            withResultsWindow { window ->
                interact { project.service<IntellijEvidenceViews>().show("Previous Receipt", "Keep current selection") }
                val previous = window.contentManager.selectedContent
                val failure =
                    interact { runCatching { scoped.contextual("results.inspect", scope, changed) }.exceptionOrNull() }
                assertNotNull("A changed digest must fail before showing result evidence.", failure)
                assertSame(previous, window.contentManager.selectedContent)
            }
        }

    fun testNativeResultActionRequiresTheSdkReviewedMediaReceiptBeforeToolDiscovery() =
        withSavedFrame { studio, receipt ->
            val scope = IntellijActionScope(studio.workspace, null, null, null, null)
            val candidate = resultCandidate(receipt.ref)
            val failure =
                interact {
                    runCatching { scoped.contextual("results.open-native", scope, candidate) }.exceptionOrNull()
                }
            assertEquals("Select the verified native media receipt.", failure?.message)
        }

    fun testInspectingATestMatrixFromResultsKeepsItsExactFailedCellAndIdentity() {
        val root = environmentPath("SARGA_LSP_DISTANCE_PROJECT")
        val id = checkNotNull(System.getenv("SARGA_LSP_RETAINED_DISTANCE_MATRIX"))
        val snapshot = interact { requests.read { it.openProject(OpenProject(root.toUri())) } }
        val target = snapshot.targets.single { it.ref.target == "smoke" }.ref
        val matrix =
            interact { readSavedArtefacts(requests, target, "sarga-test-matrix") }
                .single { it.ref.receiptId == id && it.isAvailable() }
                .ref
        val scope = IntellijActionScope(snapshot.workspace, null, null, null, null)
        withResultsWindow { window ->
            interact { scoped.contextual("results.inspect", scope, resultCandidate(matrix)) }
            assertEquals("Sarga Test Matrix", window.contentManager.selectedContent?.displayName)
            val details = selectedText(window)
            assertTrue(details.contains("Matrix · $id · ${matrix.identity}"))
            assertTrue(details.contains("incorrect-distance"))
            assertTrue(details.contains("failed"))
        }
    }

    private val scoped get() = project.service<IntellijScopedResults>()

    private fun resultCandidate(ref: ArtefactRef): IntellijActionCandidate =
        IntellijActionCandidate(
            "Saved result",
            ref.target,
            null,
            null,
            null,
            null,
            null,
            false,
            null,
            null,
            IntellijEvidenceChoice(ref, null, null, null, null, null, null, null, null, null),
            null,
            null,
        )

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

    private fun withSavedCourseImport(verify: (ProjectSnapshot, ArtefactView) -> Unit) {
        val fixture = environmentPath("SARGA_INTELLIJ_NATIVE_RECIPE_EVIDENCE")
        val record = JsonParser.parseString(Files.readString(fixture)).asJsonObject
        val root = Path.of(record.get("workspace").asString)
        val receiptId = record.getAsJsonObject("prior").get("receiptId").asString
        val studio = interact { requests.read { it.openProject(OpenProject(root.toUri())) } }
        val target = studio.targets.single { it.ref.target == "course" }.ref
        val receipt = interact { readSavedArtefacts(requests, target) }.single { it.ref.receiptId == receiptId }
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

    private fun expectedDependencies(
        studio: ProjectSnapshot,
        receipt: ArtefactView,
    ): List<ArtefactRef> {
        val complete = interact { requests.query<ArtefactView>(receipt.ref, SargaWorkflowServer::artefact) }
        val ids = IntellijEvidenceViews.inputReceipts(complete).toSet()
        assertTrue("The retained result must have input receipts.", ids.isNotEmpty())
        val rows = interact { project.service<IntellijScopedResults>().projectReceipts(studio.workspace) }.items
        val dependencies = rows.map(ArtefactView::ref).filter { it.receiptId in ids }
        assertEquals(ids, dependencies.mapNotNull { it.receiptId }.toSet())
        return dependencies
    }

    private fun displayedRefs(window: ToolWindow): List<ArtefactRef> =
        resultNodes(window).map { (it.userObject as IntellijResultRow).artefact.ref }

    private fun chooseResultAction(
        window: ToolWindow,
        label: String,
        tab: String,
    ) {
        select("Sarga Result Actions") { labels -> labels.single { it == label } }
        resultButton(window, "Result Actions…").doClick(0)
        awaitResult("the $tab tool window tab") { window.contentManager.selectedContent?.displayName == tab }
    }

    private fun resultButton(
        window: ToolWindow,
        label: String,
    ): JButton =
        UIUtil
            .findComponentsOfType(checkNotNull(window.contentManager.selectedContent).component, JButton::class.java)
            .single { it.text == label }

    private fun awaitResult(
        label: String,
        condition: () -> Boolean,
    ) {
        val shown =
            interact(15_000) {
                withTimeoutOrNull(12_000) {
                    while (!withContext(Dispatchers.EDT) { condition() }) delay(20)
                    true
                }
            }
        assertTrue("Expected $label.", shown == true)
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
