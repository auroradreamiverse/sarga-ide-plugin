package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactProjectionQuery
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
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineReceiptLineage
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RenderResult
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SavedMediaFrame
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import com.google.gson.JsonParser
import com.intellij.execution.impl.ConsoleViewImpl
import com.intellij.execution.ui.RunContentDescriptor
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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assume.assumeTrue
import java.awt.GraphicsEnvironment
import java.net.URI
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

    fun testSavedJvmArchiveCanShowItsPublicApiWithoutChangingTheReportedReceipt() {
        val root = environmentPath("SARGA_LSP_DISTANCE_PROJECT")
        val projectSnapshot = interact { requests.read { it.openProject(OpenProject(root.toUri())) } }
        val target = projectSnapshot.targets.single { it.ref.target == "smoke" }.ref
        val archive = interact { readSavedArtefacts(requests, target, "jvm-class-archive") }.first { it.isAvailable() }
        val selection = ArtefactProjectionQuery(archive.ref, "jvmApi")
        val projected = interact { requests.query<ArtefactView>(selection, SargaWorkflowServer::projectArtefact) }
        assertEquals(archive.ref, projected.ref)
        val api = checkNotNull(projected.projection)
        assertEquals("jvmApi", api.kind)
        assertTrue(api.items.isNotEmpty())
        withResultsWindow { window ->
            select("Inspect Saved SDK Receipt") { it.single { command -> command == "Public JVM API" } }
            if (api.nextCursor != null) {
                select("SDK Projection", exit = DialogWrapper.CANCEL_EXIT_CODE) { labels -> labels.first() }
            }
            val scope = IntellijActionScope(projectSnapshot.workspace, null, null, null, target)
            interact { scoped.contextual("results.inspect", scope, resultCandidate(archive.ref)) }
            assertEquals("Public JVM API", window.contentManager.selectedContent?.displayName)
            assertEquals(wireJson.toJson(api), selectedText(window))
        }
    }

    fun testSavedAssetNativeInventoryReopensTheExactReceiptWithItsProviderData() =
        withSavedCourseImport { studio, receipt ->
            val typed = ArtefactProjectionQuery(receipt.ref, "nativeInventory")
            val result = interact { requests.query<ArtefactView>(typed, SargaWorkflowServer::projectArtefact) }
            val inventory = checkNotNull(result.projection)
            assertEquals(receipt.ref, result.ref)
            assertEquals(typed.kind, inventory.kind)
            val ref = receipt.ref
            withResultsWindow { window ->
                select("Inspect Saved SDK Receipt") { labels -> labels.single { it == "Native inventory" } }
                val inventoryRefs = interact { readSavedArtefacts(requests, checkNotNull(ref.target)) }.map { it.ref }
                if (inventory.nextCursor != null ||
                    inventory.items.any { item ->
                        inventoryRefs.any { child ->
                            child.receiptId != null && child.receiptId != ref.receiptId &&
                                child.receiptId == item.relatedReceiptId &&
                                (item.digest == null || item.digest == child.identity)
                        }
                    }
                ) {
                    select("SDK Projection", exit = DialogWrapper.CANCEL_EXIT_CODE) { labels -> labels.first() }
                }
                val scope = IntellijActionScope(studio.workspace, null, null, null, ref.target)
                interact { scoped.contextual("results.inspect", scope, resultCandidate(ref)) }
                assertEquals("Native inventory", window.contentManager.selectedContent?.displayName)
                assertEquals(wireJson.toJson(inventory), selectedText(window))
            }
        }

    fun testSavedResultNativeOpenShowsTheExactFrameInItsApprovalAndCanBeDeclined() =
        withSavedFrame { studio, receipt ->
            val owner = checkNotNull(receipt.ref.target)
            val frame = SavedMediaFrame("main", "sarga.blender.render-tool", 0, "main")
            val subject =
                IntellijActionSubject(evidence = IntellijEvidenceSelection(result = receipt.ref, frame = frame))
            val context = interact { requests.actionContext(IntellijActionSelection(subject, studio.workspace)) }
            val action = context.actions.single { it.id == "results.open-native" && it.diagnostic == null }
            val choice = action.candidates.single { it.evidence?.nativeMedia?.frame == frame && it.diagnostic == null }
            val tool = checkNotNull(choice.evidence?.nativeTool)
            val prompts = mutableListOf<String>()
            val previous =
                TestDialogManager.setTestDialog { detail ->
                    prompts += detail
                    Messages.NO
                }
            try {
                interact { scoped.contextual(action.id, context.scope, choice) }
            } finally {
                TestDialogManager.setTestDialog(previous)
            }
            val prompt = prompts.single()
            assertTrue(prompt.contains(receipt.ref.uri.toString()))
            assertTrue(prompt.contains("frame ordinal 0 from main"))
            assertTrue(prompt.contains(tool.id))
            assertEquals(
                owner,
                choice.evidence
                    ?.nativeMedia
                    ?.source
                    ?.target,
            )
        }

    fun testResultNativeOpenRejectsAChangedToolRevisionForTheSelectedFrame() =
        withSavedFrame { studio, receipt ->
            val frame = SavedMediaFrame("main", "sarga.blender.render-tool", 0, "main")
            val subject =
                IntellijActionSubject(evidence = IntellijEvidenceSelection(result = receipt.ref, frame = frame))
            val context = interact { requests.actionContext(IntellijActionSelection(subject, studio.workspace)) }
            val action = context.actions.single { it.id == "results.open-native" && it.diagnostic == null }
            val choice = action.candidates.single { it.evidence?.nativeMedia?.frame == frame && it.diagnostic == null }
            val evidence = checkNotNull(choice.evidence)
            val superseded =
                choice.copy(
                    evidence =
                        evidence.copy(
                            nativeTool = checkNotNull(evidence.nativeTool).copy(revision = "superseded"),
                        ),
                )
            val error =
                interact { runCatching { scoped.contextual(action.id, context.scope, superseded) }.exceptionOrNull() }
            assertEquals("The reviewed native media selection changed. Open the saved result again.", error?.message)
        }

    fun testRoleResultsKeepTheExactOperationDiagnosticWhenItsTargetHasGoneAway() =
        withSavedCourseImport { _, receipt ->
            val operation = checkNotNull(receipt.ref.nativeOperationId)
            val oldTarget = checkNotNull(receipt.ref.target).copy(target = "retired-course")
            val role =
                RunRef(
                    "retained-course-run",
                    receipt.ref.copy(target = oldTarget),
                    "desktop-packaged",
                    "client",
                    "1343",
                    nativeOperationId = operation,
                )
            val evidence =
                IntellijContextRunResults(
                    operation,
                    OperationPhase.FAILED,
                    emptyList(),
                    emptyList(),
                    emptyList(),
                    false,
                )
            withRoleResults(role, evidence) { window ->
                val detail = selectedText(window)
                assertTrue(detail.contains("SDK operation · $operation"))
                assertTrue(detail.contains("retired-course") || detail.contains("target", ignoreCase = true))
                assertTrue(displayedRefs(window).isEmpty())
            }
        }

    fun testRoleResultsDeduplicateReceiptsAndKeepOnlyTheExactOwner() =
        withSavedCourseImport { _, receipt ->
            val owner = checkNotNull(receipt.ref.target)
            val role = RunRef("retained-course-run", receipt.ref, "desktop-packaged", "client", "1343")
            val staleOwner = receipt.ref.copy(target = owner.copy(target = "retired-target"), receiptId = "foreign")
            val unrecorded = receipt.ref.copy(receiptId = null, identity = "unrecorded")
            withRoleResults(
                role,
                IntellijContextRunResults(
                    null,
                    OperationPhase.COMPLETED,
                    listOf(receipt.ref, staleOwner, unrecorded),
                    listOf(receipt.ref),
                    emptyList(),
                    false,
                ),
            ) { window ->
                assertEquals(setOf(receipt.ref), displayedRefs(window).toSet())
                assertTrue(selectedText(window).contains("Status · completed"))
                assertFalse(selectedText(window).contains("foreign"))
            }
        }

    fun testRoleResultsDoNotQueryAnOperationReportedForADifferentRun() =
        withSavedCourseImport { _, receipt ->
            val role =
                RunRef(
                    "retained-course-run",
                    receipt.ref,
                    "desktop-packaged",
                    "client",
                    "1343",
                    nativeOperationId = "current",
                )
            val evidence =
                IntellijContextRunResults("different", null, emptyList(), emptyList(), emptyList(), false)
            withRoleResults(role, evidence) { window ->
                val detail = selectedText(window)
                assertTrue(detail.contains("Sarga did not report a separate native operation for this role."))
                assertTrue(detail.contains("Sarga returned no retained outputs or logs for this role."))
                assertFalse(detail.contains("SDK operation · different"))
                assertTrue(displayedRefs(window).isEmpty())
            }
        }

    fun testRoleResultsDescribeSharedLogsWhileListingEachLiveUriOnlyOnce() =
        withSavedCourseImport { _, receipt ->
            val role = RunRef("retained-course-run", receipt.ref, "desktop-packaged", "client", "1343")
            val log = URI("file:///retained/Shared-course.log")
            val evidence =
                IntellijContextRunResults(
                    null,
                    OperationPhase.RUNNING,
                    emptyList(),
                    emptyList(),
                    listOf(log, log),
                    true,
                )
            withRoleResults(role, evidence) { window ->
                val detail = selectedText(window)
                assertTrue(detail.contains("Sarga reported shared logs without a link to this role."))
                assertEquals(1, detail.lineSequence().count { it == "Live log · $log" })
                assertTrue(detail.contains("Status · running"))
                assertFalse(detail.contains("no retained outputs or logs for this role"))
            }
        }

    fun testRoleResultsReopenOnlyReceiptsFromTheRecordedOperation() =
        withSavedCourseImport { _, receipt ->
            val operation = checkNotNull(receipt.ref.nativeOperationId)
            val role =
                RunRef(
                    "retained-course-run",
                    receipt.ref,
                    "desktop-packaged",
                    "client",
                    "1343",
                    nativeOperationId = operation,
                )
            val owner = checkNotNull(receipt.ref.target)
            val query = ArtefactQuery(owner, null, null, null, operationId = operation)
            val expected =
                interact { readScopedArtefacts(requests, query) }
                    .filter { it.ref.nativeOperationId == operation && it.metadata["roleId"] in setOf(null, "client") }
                    .map(ArtefactView::ref)
                    .toSet()
            assertTrue(expected.isNotEmpty())
            val evidence =
                IntellijContextRunResults(
                    operation,
                    OperationPhase.COMPLETED,
                    emptyList(),
                    emptyList(),
                    emptyList(),
                    false,
                )
            withRoleResults(role, evidence) { window ->
                assertEquals(expected, displayedRefs(window).toSet())
                assertTrue(selectedText(window).contains("SDK operation · $operation"))
            }
        }

    fun testTheRunLogButtonOpensOnlyTheRecordedRoleLocations() =
        withSavedCourseImport { _, receipt ->
            val owner = checkNotNull(receipt.ref.target)
            val role = RunRef("retained-course-run", receipt.ref, "desktop-packaged", "client", "1343")
            val local = owner.workspace.root.resolve("reports/Beacon.log")
            val remote = URI("sarga://reports/course/structured-events")
            val evidence =
                IntellijContextRunResults(
                    null,
                    OperationPhase.COMPLETED,
                    emptyList(),
                    emptyList(),
                    listOf(local, remote, local),
                    false,
                )
            val consoles = mutableListOf<RunContentDescriptor>()
            captureRunConsoles { consoles += it }
            withRoleResults(role, evidence) { window ->
                assertTrue(consoles.isEmpty())
                resultButton(window, "View Run Logs").doClick(0)
                awaitResult("the role's run logs console") { consoles.size == 1 }
                val captured = consoles.single()
                assertEquals("Sarga run logs · client", captured.displayName)
                val view = captured.executionConsole as ConsoleViewImpl
                view.flushDeferredText()
                val output = checkNotNull(view.editor).document.text
                assertEquals(
                    setOf(local.toString(), remote.toString()),
                    output.lines().filter(String::isNotBlank).toSet(),
                )
                assertEquals(1, output.lines().count { it == local.toString() })
                assertFalse(output.contains(receipt.ref.uri.toString()))
            }
        }

    fun testArchivedBeaconRunLogsDoNotReuseCandidateEvidenceWhenTheSdkHasNoRoleLogs() {
        val evidence = environmentPath("SARGA_INTELLIJ_RESULTS_EVIDENCE")
        val snapshot = reopenRecordedProject(evidence.resolve("beacon-project.json"))
        val target = snapshot.targets.single { it.ref.target == "beacon-package" }.ref
        val archived = readEvidence<IntellijActionContext>(evidence.resolve("beacon-archived-run-actions.json"))
        val previous =
            checkNotNull(
                archived.actions
                    .single { it.id == "run.results" }
                    .candidates
                    .single()
                    .workflow,
            )
        val run = checkNotNull(previous.run)
        val rebound = run.copy(build = run.build.copy(target = target))
        val unboundLogs = listOf(URI("file:///other-run/former-client.log"), URI("sarga://report/unrelated"))
        val input = previous.copy(run = rebound, artefacts = listOf(rebound.build), logUris = unboundLogs)
        val consoles = mutableListOf<RunContentDescriptor>()
        captureRunConsoles { consoles += it }
        interact { IntellijRuntimeInspection(requests, project.service()).showLogs(input) }
        val descriptor = consoles.single()
        assertTrue(descriptor.displayName.contains(rebound.role))
        val output = descriptor.executionConsole as ConsoleViewImpl
        output.flushDeferredText()
        val text = checkNotNull(output.editor).document.text
        assertTrue(text.contains("Sarga reported no current logs for the selected run role."))
        assertTrue(unboundLogs.none { text.contains(it.toString()) })
        assertFalse(text.contains(rebound.build.uri.toString()))
    }

    fun testReopeningProducingSourceCannotSilentlyUseAnUnrelatedWorkspace() =
        withSavedCourseImport { studio, receipt ->
            val previous =
                com.intellij.openapi.fileEditor.FileEditorManager
                    .getInstance(project)
                    .openFiles
                    .toSet()
            val ref = receipt.ref.copy(target = checkNotNull(receipt.ref.target).copy(target = "retired-course"))
            val scope = IntellijActionScope(studio.workspace, null, null, null, ref.target)
            val failure =
                interact {
                    runCatching {
                        scoped.contextual(
                            "results.source",
                            scope,
                            resultCandidate(ref),
                        )
                    }.exceptionOrNull()
                }
            assertNotNull(failure)
            assertEquals(
                previous,
                com.intellij.openapi.fileEditor.FileEditorManager
                    .getInstance(project)
                    .openFiles
                    .toSet(),
            )
        }

    private fun withRoleResults(
        role: RunRef,
        evidence: IntellijContextRunResults,
        verify: (ToolWindow) -> Unit,
    ) {
        withResultsWindow { window ->
            val runtime = IntellijRuntimeInspection(requests, project.service())
            interact { runtime.showResults(role, evidence, scoped) }
            assertEquals("Sarga Run Results · ${role.role}", window.contentManager.selectedContent?.displayName)
            verify(window)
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

    fun testOpenResultButtonPreservesTheExactImportReceiptWhenProjectionIsDeclined() =
        withSavedCourseImport { studio, receipt ->
            withResultsWindow { window ->
                interact { scoped.workspace(studio.workspace, checkNotNull(receipt.ref.target)) }
                selectReceipt(window, checkNotNull(receipt.ref.receiptId))
                val reached = CompletableDeferred<Unit>()
                select("Inspect Saved SDK Receipt", exit = DialogWrapper.CANCEL_EXIT_CODE) { labels ->
                    reached.complete(Unit)
                    labels.single { it == "Native inventory" }
                }
                resultButton(window, "Open Result").doClick(0)
                interact(15_000) { reached.await() }
                assertTrue(selectedText(window).contains(receipt.ref.identity))
                assertTrue(selectedText(window).contains("Receipt · ${receipt.ref.receiptId}"))
            }
        }

    fun testOpenedTargetResultsPreserveTheSelectedLeafWhenItsActionPickerIsDismissed() =
        withSavedCourseImport { studio, receipt ->
            withResultsWindow { window ->
                interact { scoped.workspace(studio.workspace, checkNotNull(receipt.ref.target)) }
                selectReceipt(window, checkNotNull(receipt.ref.receiptId))
                val previous = window.contentManager.selectedContent
                val reached = CompletableDeferred<Unit>()
                select("Sarga Result Actions", exit = DialogWrapper.CANCEL_EXIT_CODE) { labels ->
                    reached.complete(Unit)
                    labels.single { it == "View Producing Stage" }
                }
                resultButton(window, "Result Actions…").doClick(0)
                interact(15_000) { reached.await() }
                assertSame(previous, window.contentManager.selectedContent)
                assertTrue(selectedText(window).contains(receipt.ref.identity))
            }
        }

    fun testInspectionOffersRelatedOutputsOnlyWhenTheSdkReturnedPackageMembers() =
        withSavedCourseImport { _, receipt ->
            val owner = checkNotNull(receipt.ref.target)
            val packageView = interact { requests.query<ArtefactView>(receipt.ref, SargaWorkflowServer::artefact) }
            val scope = IntellijActionScope(owner.workspace, null, null, owner.module, owner)
            val expected = packageView.entries
            withResultsWindow { window ->
                select("Inspect Saved SDK Receipt", exit = DialogWrapper.CANCEL_EXIT_CODE) { labels ->
                    if (expected.isEmpty()) {
                        assertFalse(labels.contains("Open related package output"))
                    } else {
                        assertTrue(labels.contains("Open related package output"))
                    }
                    labels.single { it == "Native inventory" }
                }
                interact { scoped.contextual("results.inspect", scope, resultCandidate(receipt.ref)) }
                assertTrue(selectedText(window).contains(receipt.ref.identity))
                for (entry in expected) assertTrue(selectedText(window).contains(entry.identity))
            }
        }

    fun testSelectionChangedBeforeRevealCannotOpenTheStoredResultLocation() =
        withSavedCourseImport { studio, receipt ->
            val changed = resultCandidate(receipt.ref.copy(identity = "superseded-import-receipt"))
            val scope = IntellijActionScope(studio.workspace, null, null, null, receipt.ref.target)
            withResultsWindow { window ->
                val before = window.contentManager.selectedContent
                val failure =
                    interact { runCatching { scoped.contextual("results.reveal", scope, changed) }.exceptionOrNull() }
                assertNotNull(failure)
                assertSame(before, window.contentManager.selectedContent)
            }
        }

    fun testExplicitFrameResultCannotFallBackToAFrameWhenItsSourceRevisionChanges() =
        withSavedFrame { studio, receipt ->
            val owner = checkNotNull(receipt.ref.target)
            val media =
                MediaRequest(
                    owner,
                    receipt.ref.copy(identity = "superseded-frame-bundle"),
                    null,
                    null,
                    null,
                    null,
                    null,
                ).copy(savedFrame = SavedMediaFrame("main", "sarga.blender.render-tool", 0, "main"))
            val base = resultCandidate(receipt.ref)
            val selected = base.copy(evidence = checkNotNull(base.evidence).copy(media = media))
            val scope = IntellijActionScope(studio.workspace, null, null, null, owner)
            withResultsWindow { window ->
                val before = window.contentManager.selectedContent
                val failure =
                    interact { runCatching { scoped.contextual("results.preview", scope, selected) }.exceptionOrNull() }
                assertNotNull(failure)
                assertSame(before, window.contentManager.selectedContent)
            }
        }

    fun testRenderAndPreviewActionsRequireTheSdkReviewedMediaSelection() =
        withSavedFrame { studio, receipt ->
            val scope = IntellijActionScope(studio.workspace, null, null, null, receipt.ref.target)
            val candidate = resultCandidate(receipt.ref)
            withResultsWindow { window ->
                val before = window.contentManager.selectedContent
                for (id in listOf("results.preview", "results.render")) {
                    val failure = interact { runCatching { scoped.contextual(id, scope, candidate) }.exceptionOrNull() }
                    assertNotNull(id, failure)
                    assertSame(id, before, window.contentManager.selectedContent)
                }
            }
        }

    fun testResultsDeliveryCannotInferAProviderFromTheSelectedFileFormat() =
        withSavedCourseImport { studio, receipt ->
            val scope = IntellijActionScope(studio.workspace, null, null, null, receipt.ref.target)
            val failure =
                interact {
                    runCatching {
                        scoped.contextual(
                            "results.delivery",
                            scope,
                            resultCandidate(receipt.ref),
                        )
                    }.exceptionOrNull()
                }
            assertEquals("Select the exact package and delivery destination.", failure?.message)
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

    fun testPreviewCapabilitiesReopensTheExactBlenderFrameBundle() =
        withSavedFrame { studio, receipt ->
            val typed = ArtefactProjectionQuery(receipt.ref, "previewCapabilities")
            val result = interact { requests.query<ArtefactView>(typed, SargaWorkflowServer::projectArtefact) }
            assertEquals(receipt.ref, result.ref)
            val projected = checkNotNull(result.projection)
            assertEquals(typed.kind, projected.kind)
            val target = checkNotNull(receipt.ref.target)
            val options = interact { readSavedArtefacts(requests, target) }.map { it.ref }
            withResultsWindow { window ->
                select("Inspect Saved SDK Receipt") { labels -> labels.single { it == "Preview capabilities" } }
                if (projected.nextCursor != null ||
                    projected.items.any { item ->
                        options.any { ref ->
                            ref.receiptId != null && ref.receiptId != receipt.ref.receiptId &&
                                ref.receiptId == item.relatedReceiptId &&
                                (item.digest == null || item.digest == ref.identity)
                        }
                    }
                ) {
                    select("SDK Projection", exit = DialogWrapper.CANCEL_EXIT_CODE) { labels -> labels.first() }
                }
                val scope = IntellijActionScope(studio.workspace, null, null, null, target)
                interact { scoped.contextual("results.inspect", scope, resultCandidate(receipt.ref)) }
                assertEquals("Preview capabilities", window.contentManager.selectedContent?.displayName)
                assertEquals(wireJson.toJson(projected), selectedText(window))
            }
        }

    fun testPipelineLineageCanOpenItsExactPreviouslyPublishedChildReceipt() =
        withSavedCourseImport { _, receipt ->
            val id = checkNotNull(receipt.ref.receiptId)
            val lineage = PipelineReceiptLineage("blender-import", "content", receipt.ref, receipt.dependencyReceiptIds)
            val full = interact { requests.query<ArtefactView>(receipt.ref, SargaWorkflowServer::artefact) }
            withResultsWindow { window ->
                select("Open Pipeline Stage Receipt") { labels ->
                    assertEquals(1, labels.size)
                    labels.single().also { label ->
                        assertTrue(label.contains(id))
                        assertTrue(label.contains(receipt.ref.identity))
                    }
                }
                interact {
                    IntellijArtefactProjection(
                        requests,
                        project.service(),
                    ).openPipelineReceipt(listOf(lineage))
                }
                assertEquals("content", window.contentManager.selectedContent?.displayName)
                assertEquals(IntellijEvidenceViews.describeReceipt(full), selectedText(window))
            }
        }

    fun testDecliningThePipelineChildReceiptKeepsTheOriginalResultsSelected() =
        withSavedCourseImport { _, receipt ->
            val lineage = PipelineReceiptLineage("blender-import", "content", receipt.ref, receipt.dependencyReceiptIds)
            withResultsWindow { window ->
                interact { scoped.present("Retained Course assets", listOf(receipt)) }
                val original = checkNotNull(window.contentManager.selectedContent)
                select("Open Pipeline Stage Receipt", exit = DialogWrapper.CANCEL_EXIT_CODE) { it.single() }
                interact {
                    IntellijArtefactProjection(
                        requests,
                        project.service(),
                    ).openPipelineReceipt(listOf(lineage))
                }
                assertSame(original, window.contentManager.selectedContent)
                assertEquals(listOf(receipt.ref), displayedRefs(window))
            }
        }

    fun testResultOpenFromTheReviewedContextUsesTheExactUnrealAsset() =
        withSavedCourseImport { studio, receipt ->
            val detailed = interact { requests.query<ArtefactView>(receipt.ref, SargaWorkflowServer::artefact) }
            withResultsWindow { window ->
                if (receipt.ref.receiptId != null) {
                    select("Inspect Saved SDK Receipt", exit = DialogWrapper.CANCEL_EXIT_CODE) { it.first() }
                }
                val scope = IntellijActionScope(studio.workspace, null, null, null, receipt.ref.target)
                interact { scoped.contextual("results.open", scope, resultCandidate(receipt.ref)) }
                assertEquals(IntellijEvidenceViews.describeReceipt(detailed), selectedText(window))
            }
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
