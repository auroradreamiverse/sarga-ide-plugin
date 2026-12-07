package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Page
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineEntry
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineExport
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineGraph
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineHandoff
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineNode
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineProducer
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineSlot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineSource
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineStageDetails
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.service
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.wm.ToolWindow
import com.intellij.util.ui.UIUtil
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.net.URI
import javax.swing.JButton

internal class IntellijPipelineGraphReviewReplyTest : IntellijNativeReplyTestCase() {
    private val controls get() = project.service<IntellijCreativeViews>()
    private val workspace = WorkspaceRef("course", URI("file:///course/"), 9)
    private val target = TargetRef(workspace, ":course", "course", "sdk", "graph-r9", SourceDialect.KOTLIN)
    private val ref =
        ArtefactRef(workspace.root.resolve("course-artefacts.yaml"), "pipeline", "pipeline-digest", target, null, null)
    private val registration = PipelineEntry(":course", "Course Artefacts", "1", "project", true, ref, "pipeline-r9")
    private val producer =
        PipelineNode("mesh", "Generate Beacon Mesh", emptyMap(), mapOf("product" to "fbx"), null, null)
    private val binding =
        PipelineSlot("source-mesh", "fbx", 2, "file", PipelineProducer("stage", producer.id, "product"))
    private val light =
        PipelineSlot("weather", "kotlin-config", null, "value", PipelineProducer("parameter", "weather", null))
    private val leaf =
        PipelineStageDetails(
            ":course:assemble",
            "unreal.import",
            3,
            "unreal",
            "Unreal Editor",
            5,
            "unreal-mac",
            ":course",
            listOf(binding, light),
            listOf(PipelineSlot("beacon", "unreal.asset", 1, "file", null)),
            PipelineSource("course-artefacts.yaml", 13, 5),
        )
    private val stage =
        PipelineNode(
            "import",
            "Import Beacon",
            emptyMap(),
            emptyMap(),
            workspace.root.resolve("imports/"),
            null,
            mapOf("weather" to "enum"),
            leaf,
        )
    private val graph =
        PipelineGraph(
            ref,
            "graph-r9",
            listOf(producer, stage),
            listOf(PipelineHandoff("mesh", "product", "import", "source-mesh", "fbx@2")),
            dependencies = mapOf("import" to listOf("mesh", "selected-input"), "shell" to listOf("mesh")),
            inputRevision = "inputs-r9",
            exports = listOf(PipelineExport("beacon", PipelineProducer("stage", stage.id, "beacon"), "game/Beacon")),
        )
    private val request =
        PipelineRequest(target, ref, stage.id, emptyList(), "project-tool", null, registration, graph.revision)
    private val unavailable =
        Diagnostic("GRAPH_NOT_READY", "error", "Resolve the current Course graph.", null, null, null)

    fun testResolvedGraphShowsExactTypedHandoffsAndUnresolvedProducerLabels() =
        withEvidenceWindow { window ->
            val reviewed = request.copy(stageId = null, graphRevision = null)
            graphReply(reviewed, graph.copy(diagnostics = listOf(unavailable)))
            assertNull(run(IntellijCreativeAction.PIPELINE_VIEW, reviewed))
            val shown = evidenceText(window, "Course Artefacts")
            val facts =
                listOf(
                    "Resolved graph · graph-r9",
                    "Output product · fbx",
                    "unreal.import@3 · unreal · Unreal Editor · unreal-mac",
                    "course-artefacts.yaml:13:5",
                    "Input source-mesh · fbx@2 · file · stage mesh.product",
                    "Input weather · kotlin-config · value · parameter weather",
                    "Output beacon · unreal.asset@1 · file",
                    "Parameter weather · enum",
                    "Output destination ${stage.destination}",
                    "Generate Beacon Mesh → Import Beacon",
                    "selected-input → Import Beacon",
                    "Generate Beacon Mesh → shell",
                    "Generate Beacon Mesh.product → Import Beacon.source-mesh · fbx@2",
                    "beacon · import.beacon · game/Beacon",
                    "GRAPH_NOT_READY · Resolve the current Course graph.",
                )
            for (fact in facts) assertTrue(fact, shown.contains(fact))
        }

    fun testPipelineActionRequiresAnOwnedRegistrationMatchingTheExactDefinition() {
        val actions =
            listOf(
                request.copy(registration = null) to "Select the registered Sarga pipeline.",
                request.copy(registration = registration.copy(ref = null)) to
                    "The pipeline registration changed. Open it again.",
                request.copy(registration = registration.copy(ref = ref.copy(identity = "replacement"))) to
                    "The pipeline registration changed. Open it again.",
                request.copy(stageId = null) to "Select a stage in the resolved pipeline graph.",
            )
        for ((choice, expected) in actions) {
            assertEquals(expected, run(IntellijCreativeAction.PIPELINE_STAGE, choice, approve = false))
        }
        assertEquals(
            "The pipeline belongs to a different target.",
            run(
                IntellijCreativeAction.PIPELINE_RUN,
                request.copy(target = target.copy(module = ":tools")),
                approve = false,
            ),
        )
    }

    fun testPipelineInspectionDistinguishesDefinitionReplacementRevisionChangeAndRemovedStage() {
        val variants =
            listOf(
                graph.copy(pipeline = ref.copy(identity = "new-definition")) to
                    "The selected pipeline graph changed. Open the current graph again.",
                graph.copy(revision = "graph-r10") to
                    "The selected pipeline graph changed. Open the current graph again.",
                graph.copy(nodes = emptyList()) to "The selected stage is no longer in the pipeline graph.",
                graph.copy(nodes = listOf(producer)) to "The selected stage is no longer in the pipeline graph.",
            )
        for ((replacement, message) in variants) {
            graphReply(request, replacement)
            assertEquals(message, run(IntellijCreativeAction.PIPELINE_VIEW, request))
        }
    }

    fun testNativeStageRequiresDeclaredInputsAndAnExactSdkStage() =
        withEvidenceWindow { window ->
            val scenarios =
                listOf(
                    graph.copy(resolved = false),
                    graph.copy(inputRevision = null),
                    graph.copy(nodes = listOf(producer, stage.copy(sdkStage = null))),
                    graph.copy(nodes = listOf(producer, stage, stage)),
                )
            for (replacement in scenarios) {
                graphReply(request, replacement)
                assertEquals(
                    "Resolve the exact stage and its declared inputs before running it.",
                    run(IntellijCreativeAction.PIPELINE_STAGE, request),
                )
                assertTrue(window.contentManager.selectedContent?.displayName in setOf(stage.label, registration.name))
            }
        }

    fun testGraphWithNonRunnableRegistrationDoesNotOfferExecutionEvenForAValidStage() =
        withEvidenceWindow { window ->
            val inspectOnly = request.copy(registration = registration.copy(runnable = false))
            graphReply(inspectOnly, graph)
            assertEquals(
                "The selected SDK registration has no runnable pipeline.",
                run(IntellijCreativeAction.PIPELINE_STAGE, inspectOnly),
            )
            assertTrue(evidenceText(window, stage.label).contains("Selected stage · import · Import Beacon"))
        }

    fun testStageInputFiltersEachIndependentProducerGraphFormatAndVersionCondition() =
        withEvidenceWindow {
            val current = input()
            val metadata = current.metadata
            val variants =
                listOf(
                    current.copy(ref = current.ref.copy(receiptId = null)),
                    current.copy(ref = current.ref.copy(format = "obj")),
                    current.copy(metadata = metadata + ("availability" to "stale")),
                    current.copy(metadata = metadata + ("pipelineRef" to ":other")),
                    current.copy(metadata = metadata + ("workflowGraphRevision" to "graph-r8")),
                    current.copy(metadata = metadata + ("stageId" to "post-process")),
                    current.copy(metadata = metadata + ("workflowOutputId" to "thumbnail")),
                    current.copy(metadata = metadata + ("formatVersion" to "1")),
                    current.copy(metadata = metadata - "formatVersion"),
                )
            for (alternative in variants) {
                graphReply(request, graph)
                inventory(listOf(alternative))
                assertEquals(
                    alternative.toString(),
                    "Run mesh to save a matching receipt for source-mesh.",
                    run(IntellijCreativeAction.PIPELINE_STAGE, request),
                )
            }
        }

    fun testApprovedInputRequiresOneMatchForTheExactReceiptAndDigest() =
        withEvidenceWindow {
            val current = input()
            val pinned = request.copy(inputBindings = mapOf(binding.id to current.ref))
            val replacements =
                listOf(
                    listOf(current.copy(ref = current.ref.copy(receiptId = "rebound"))),
                    listOf(current.copy(ref = current.ref.copy(identity = "new-digest"))),
                    listOf(
                        current,
                        current.copy(ref = current.ref.copy(uri = workspace.root.resolve("ambiguous.fbx"))),
                    ),
                )
            for (items in replacements) {
                graphReply(pinned, graph)
                inventory(items)
                assertEquals(
                    "The saved input for source-mesh changed. Review the current pipeline.",
                    run(IntellijCreativeAction.PIPELINE_STAGE, pinned),
                )
            }
        }

    fun testCancellingTheExactInputPickerNeverReviewsOrExecutesAnotherStage() =
        withEvidenceWindow {
            graphReply(request, graph)
            val eligible = input()
            val alternative =
                eligible.copy(
                    ref = eligible.ref.copy(identity = "previous-mesh", receiptId = "older-but-current"),
                )
            inventory(listOf(eligible, alternative))
            select("Saved input for source-mesh", DialogWrapper.CANCEL_EXIT_CODE) { labels ->
                assertEquals(
                    listOf(eligible.ref, alternative.ref).map { "${it.format} · ${it.identity} · ${it.uri}" },
                    labels,
                )
                labels.last()
            }
            val reviews = mutableListOf<String>()
            withReview({ note ->
                reviews += note
                Messages.YES
            }) {
                interact { controls.contextual(IntellijCreativeAction.PIPELINE_STAGE, choice(request)) }
            }
            assertEquals(listOf("Open Course Artefacts at ${ref.identity}?"), reviews)
        }

    fun testPipelineExecutionApprovalPinUsesGraphAndProfileWithoutStartingNativeTools() =
        withEvidenceWindow {
            val noStageProfile = stage.copy(sdkStage = leaf.copy(profile = null))
            val scenario =
                listOf(
                    graph to "unreal-mac",
                    graph.copy(
                        nodes = listOf(producer, noStageProfile),
                        profile = "resolved-profile",
                    ) to "resolved-profile",
                    graph.copy(nodes = listOf(producer, noStageProfile), profile = null) to "project-tool",
                )
            for ((reported, profile) in scenario) {
                graphReply(request, reported)
                val eligible = input()
                inventory(listOf(eligible))
                select("Saved input for source-mesh") { it.single() }
                var reviewed: String? = null
                withReview({ note ->
                    if (note.startsWith("Open ")) {
                        Messages.YES
                    } else {
                        reviewed = note
                        Messages.NO
                    }
                }) { interact { controls.contextual(IntellijCreativeAction.PIPELINE_STAGE, choice(request)) } }
                val approval = checkNotNull(reviewed)
                assertTrue(approval.startsWith("Run Import Beacon at graph-r9?"))
                assertTrue(approval.contains("Profile · $profile"))
                assertTrue(approval.contains("source-mesh · ${eligible.ref.receiptId} · ${eligible.ref.identity}"))
            }
        }

    fun testResolvedStageActionsOpenOnlyTheSelectedStageReceiptsAndExcludeUnrelatedCommands() =
        withEvidenceWindow { window ->
            val initial = request.copy(stageId = null, graphRevision = null)
            graphReply(initial, graph)
            assertNull(run(IntellijCreativeAction.PIPELINE_VIEW, initial))
            select("Pipeline Stage") { labels ->
                assertEquals(listOf(producer.label, stage.label), labels)
                stage.label
            }
            val scope = IntellijActionScope(workspace, null, null, target.module, target)
            val unrelated = IntellijContextualAction("game.run", "Run Game", listOf(choice(request)), null)
            val results =
                IntellijContextualAction("pipeline.results", "Open Stage Results", listOf(choice(request)), null)
            val unavailableCommand =
                IntellijContextualAction(
                    "pipeline.run-stage",
                    "Run Stage",
                    listOf(choice(request).copy(diagnostic = unavailable)),
                    null,
                )
            nativeReply("actionContext", IntellijActionContext(scope, listOf(unavailableCommand, unrelated, results))) {
                val expected = IntellijWorkflowSelection(pipeline = IntellijPipelineSelection(request, graph))
                assertEquals(
                    IntellijActionSelection(IntellijActionSubject(workflow = expected), workspace),
                    decode<IntellijActionSelection>(it),
                )
            }
            select("Actions for ${stage.label}") { labels ->
                assertEquals(listOf("Run Stage · ${unavailable.description()}", "Open Stage Results"), labels)
                labels.last()
            }
            val saved =
                input().let { row ->
                    row.copy(
                        ref = row.ref.copy(uri = workspace.root.resolve("Beacon.uasset"), format = "unreal.asset"),
                        metadata = row.metadata + ("stageId" to stage.id) + ("workflowOutputId" to "beacon"),
                    )
                }
            nativeReply("artefacts", Page(listOf(saved), null, "saved-r9")) {
                assertEquals(ArtefactQuery(target, null, null, null, stageId = stage.id), decode<ArtefactQuery>(it))
            }
            button(window, "Stage Actions").doClick(0)
            awaitResults(window, "Results for ${stage.id}")
            val output = checkNotNull(window.contentManager.selectedContent)
            val tree =
                checkNotNull(
                    UIUtil.findComponentOfType(output.component, com.intellij.ui.treeStructure.Tree::class.java),
                )
            val root = tree.model.root as javax.swing.tree.DefaultMutableTreeNode
            val visible =
                root
                    .depthFirstEnumeration()
                    .toList()
                    .mapNotNull { (it as javax.swing.tree.DefaultMutableTreeNode).userObject as? IntellijResultRow }
                    .map { it.artefact.ref }
            assertEquals(listOf(saved.ref), visible)
        }

    fun testAuthoredAndEmptyGraphsOmitStageActionsButStillPresentPipelineResults() =
        withEvidenceWindow { window ->
            val selection = request.copy(stageId = null, graphRevision = null)
            for ((value, nodesPresent) in listOf(
                graph.copy(resolved = false) to true,
                graph.copy(nodes = emptyList(), handoffs = emptyList(), dependencies = emptyMap()) to false,
                graph.copy(resolved = false, nodes = emptyList(), handoffs = emptyList(), dependencies = emptyMap()) to
                    false,
            )) {
                graphReply(selection, value)
                assertNull(run(IntellijCreativeAction.PIPELINE_VIEW, selection))
                val visible = evidenceText(window, registration.name)
                assertTrue(
                    visible.contains("${if (value.resolved) "Resolved" else "Authored"} graph · ${value.revision}"),
                )
                assertEquals(nodesPresent, visible.contains(stage.label))
                val buttons =
                    UIUtil.findComponentsOfType(
                        checkNotNull(window.contentManager.selectedContent).component,
                        JButton::class.java,
                    )
                assertEquals(listOf("View Pipeline Results"), buttons.map(JButton::getText))
            }
        }

    fun testResolvedGraphCanCancelStageSelectionWithoutRequestingItsActions() =
        withEvidenceWindow { window ->
            showResolvedGraph()
            val dismissed = CompletableDeferred<Unit>()
            select("Pipeline Stage", DialogWrapper.CANCEL_EXIT_CODE) { labels ->
                assertEquals(listOf(producer.label, stage.label), labels)
                dismissed.complete(Unit)
                labels.last()
            }
            button(window, "Stage Actions").doClick(0)
            interact { dismissed.await() }
            assertEquals(registration.name, window.contentManager.selectedContent?.displayName)
        }

    fun testResolvedStageCanCancelTheAdmittedActionBeforeAnyReadOrExecution() =
        withEvidenceWindow { window ->
            showResolvedGraph()
            select("Pipeline Stage") { it.last() }
            stageContext(
                IntellijContextualAction("pipeline.results", "Open Stage Results", listOf(choice(request)), null),
            )
            val dismissed = CompletableDeferred<Unit>()
            select("Actions for ${stage.label}", DialogWrapper.CANCEL_EXIT_CODE) { labels ->
                dismissed.complete(Unit)
                labels.single()
            }
            button(window, "Stage Actions").doClick(0)
            interact { dismissed.await() }
            assertEquals(registration.name, window.contentManager.selectedContent?.displayName)
        }

    fun testResolvedStageReportsItsCurrentActionAndCandidateDiagnosticsWithoutOpeningResults() =
        withEvidenceWindow { window ->
            val warning = unavailable.copy(code = "STAGE_INPUT_CHANGED", message = "Select the current Beacon mesh.")
            for ((actionIssue, candidateIssue) in listOf(
                unavailable to warning,
                null to warning,
                unavailable to null,
            )) {
                showResolvedGraph()
                select("Pipeline Stage") { it.last() }
                stageContext(
                    IntellijContextualAction(
                        "pipeline.results",
                        "Open Stage Results",
                        listOf(choice(request).copy(diagnostic = candidateIssue)),
                        actionIssue,
                    ),
                )
                val selected = checkNotNull(actionIssue ?: candidateIssue)
                select("Actions for ${stage.label}") { options ->
                    assertEquals("Open Stage Results · ${selected.description()}", options.single())
                    options.single()
                }
                val reported = CompletableDeferred<String>()
                withReview({ note ->
                    reported.complete(note)
                    Messages.OK
                }) {
                    button(window, "Stage Actions").doClick(0)
                    assertEquals(selected.description(), interact { reported.await() })
                }
                assertEquals(registration.name, window.contentManager.selectedContent?.displayName)
            }
        }

    fun testSelectedStageViewOffersOnlyItsOwnStageActionsWithoutASecondStagePicker() =
        withEvidenceWindow { window ->
            graphReply(request, graph)
            assertNull(run(IntellijCreativeAction.PIPELINE_VIEW, request))
            stageContext(
                IntellijContextualAction("pipeline.results", "Open Stage Results", listOf(choice(request)), null),
            )
            val dismissed = CompletableDeferred<String>()
            select("Actions for ${stage.label}", DialogWrapper.CANCEL_EXIT_CODE) { rows ->
                rows.single().also { dismissed.complete(it) }
            }
            button(window, "Stage Actions").doClick(0)
            assertEquals("Open Stage Results", interact { dismissed.await() })
        }

    fun testPipelineResultsReportEachMissingLineageFieldIndependently() =
        withEvidenceWindow { window ->
            val complete =
                input().let { row ->
                    row.copy(metadata = row.metadata + mapOf("stageId" to stage.id, "workflowOutputId" to "beacon"))
                }
            for (missing in listOf(
                setOf("stageId"),
                setOf("workflowOutputId"),
                setOf("workflowGraphRevision"),
                emptySet(),
            )) {
                inventory(listOf(complete.copy(metadata = complete.metadata - missing)))
                interact { controls.pipelineResults(request.copy(stageId = null, graphRevision = null)) }
                val shown = evidenceText(window, "Results for ${registration.name}")
                assertTrue(shown.contains("Showing recorded graph revisions."))
                assertEquals(
                    missing.contains("workflowGraphRevision"),
                    shown.contains("Some pipeline receipts do not report a graph revision."),
                )
                assertEquals(
                    missing.any { it in setOf("stageId", "workflowOutputId") },
                    shown.contains("Some pipeline receipts do not report a producing stage or output ID."),
                )
            }
        }

    fun testResolvedStageInspectionReopensTheExactGraphAndStageThroughTheNativeAction() =
        withEvidenceWindow { window ->
            showResolvedGraph()
            select("Pipeline Stage") { labels ->
                assertEquals(listOf(producer.label, stage.label), labels)
                labels.last()
            }
            stageContext(
                IntellijContextualAction("pipeline.view", "Inspect Selected Stage", listOf(choice(request)), null),
            )
            select("Actions for ${stage.label}") { labels -> labels.single() }
            graphReply(request, graph)
            withReview({ note ->
                assertEquals("Open ${registration.name} at ${ref.identity}?", note)
                Messages.YES
            }) {
                button(window, "Stage Actions").doClick(0)
                awaitResults(window, stage.label)
                val details = evidenceText(window, stage.label)
                assertTrue(details.contains("Selected stage · ${stage.id} · ${stage.label}"))
                assertTrue(details.contains("Resolved graph · ${graph.revision}"))
            }
        }

    fun testWholeGraphResultsActionCanCancelWithoutOpeningAnyRecordedReceipts() =
        withEvidenceWindow { window ->
            showResolvedGraph()
            val dismissed = CompletableDeferred<Unit>()
            select("Results Scope", DialogWrapper.CANCEL_EXIT_CODE) { labels ->
                assertEquals(listOf("Whole pipeline", producer.label, stage.label), labels)
                dismissed.complete(Unit)
                labels.last()
            }
            button(window, "View Pipeline Results").doClick(0)
            interact { dismissed.await() }
            assertEquals(registration.name, window.contentManager.selectedContent?.displayName)
        }

    fun testStageResultsButtonUsesItsSelectedGraphWithoutASecondStageSelection() =
        withEvidenceWindow { window ->
            graphReply(request, graph)
            assertNull(run(IntellijCreativeAction.PIPELINE_VIEW, request))
            val output =
                input().let { row ->
                    row.copy(metadata = row.metadata + mapOf("stageId" to stage.id, "workflowOutputId" to "beacon"))
                }
            nativeReply("artefacts", Page(listOf(output), null, "saved-r9")) {
                assertEquals(ArtefactQuery(target, null, null, null, stageId = stage.id), decode<ArtefactQuery>(it))
            }
            button(window, "View Pipeline Results").doClick(0)
            awaitResults(window, "Results for ${stage.id}")
            val report = evidenceText(window, "Results for ${stage.id}")
            assertTrue(report.contains("Selected graph · ${graph.revision}"))
            val tree =
                checkNotNull(
                    UIUtil.findComponentOfType(
                        checkNotNull(window.contentManager.selectedContent).component,
                        com.intellij.ui.treeStructure.Tree::class.java,
                    ),
                )
            val root = tree.model.root as javax.swing.tree.DefaultMutableTreeNode
            val rows =
                root.depthFirstEnumeration().toList().mapNotNull {
                    ((it as javax.swing.tree.DefaultMutableTreeNode).userObject as? IntellijResultRow)?.artefact?.ref
                }
            assertEquals(listOf(output.ref), rows)
        }

    fun testGraphRegistrationCannotBeOpenedUnderADifferentPreparedTarget() {
        val wrongOwner = target.copy(target = "review")
        for (intent in listOf(
            IntellijCreativeAction.PIPELINE_VIEW,
            IntellijCreativeAction.PIPELINE_RUN,
            IntellijCreativeAction.PIPELINE_STAGE,
        )) {
            val chosen = choice(request).copy(target = wrongOwner)
            val note = interact { runCatching { controls.contextual(intent, chosen) }.exceptionOrNull()?.message }
            assertEquals("The pipeline belongs to a different target.", note)
        }
    }

    private fun showResolvedGraph() {
        val selection = request.copy(stageId = null, graphRevision = null)
        graphReply(selection, graph)
        assertNull(run(IntellijCreativeAction.PIPELINE_VIEW, selection))
    }

    private fun stageContext(action: IntellijContextualAction) {
        val scope = IntellijActionScope(workspace, null, null, target.module, target)
        nativeReply("actionContext", IntellijActionContext(scope, listOf(action))) { payload ->
            val workflow = IntellijWorkflowSelection(pipeline = IntellijPipelineSelection(request, graph))
            assertEquals(
                IntellijActionSelection(IntellijActionSubject(workflow = workflow), workspace),
                decode<IntellijActionSelection>(payload),
            )
        }
    }

    fun testStageResultsActionCannotUseAnUnboundCandidateAfterTheExactStageWasSelected() =
        withEvidenceWindow { window ->
            graphReply(request, graph)
            assertNull(run(IntellijCreativeAction.PIPELINE_VIEW, request))
            val candidate = choice(request).copy(workflow = null)
            nativeReply(
                "actionContext",
                IntellijActionContext(
                    IntellijActionScope(workspace, null, null, target.module, target),
                    listOf(IntellijContextualAction("pipeline.results", "Open Stage Results", listOf(candidate), null)),
                ),
            ) {
                val subject = IntellijWorkflowSelection(pipeline = IntellijPipelineSelection(request, graph))
                assertEquals(
                    IntellijActionSelection(IntellijActionSubject(workflow = subject), workspace),
                    decode<IntellijActionSelection>(it),
                )
            }
            select("Actions for ${stage.label}") { labels -> labels.single() }
            val rejected = CompletableDeferred<String>()
            withReview({ message ->
                rejected.complete(message)
                Messages.OK
            }) {
                button(window, "Stage Actions").doClick(0)
                val note = interact { withTimeout(8_000) { rejected.await() } }
                assertEquals("Required value was null.", note)
            }
            assertEquals(stage.label, window.contentManager.selectedContent?.displayName)
        }

    private fun button(
        window: ToolWindow,
        label: String,
    ): JButton =
        UIUtil
            .findComponentsOfType(checkNotNull(window.contentManager.selectedContent).component, JButton::class.java)
            .single { it.text == label }

    private fun awaitResults(
        window: ToolWindow,
        title: String,
    ) {
        interact(10_000) {
            withTimeout(8_000) {
                while (withContext(Dispatchers.EDT) { window.contentManager.selectedContent?.displayName } !=
                    title
                ) {
                    delay(15)
                }
            }
        }
    }

    private fun graphReply(
        expected: PipelineRequest,
        reply: PipelineGraph,
    ) {
        nativeReply("pipelineGraph", reply) {
            val sent = decode<PipelineRequest>(it)
            assertEquals(expected.copy(grant = sent.grant), sent)
            assertEquals("pipeline.inspect", sent.grant?.action)
        }
    }

    private fun inventory(items: List<ArtefactView>) {
        nativeReply("artefacts", Page(items, null, "saved-r9")) {
            assertEquals(ArtefactQuery(target, null, null, null), decode<ArtefactQuery>(it))
        }
    }

    private fun input(): ArtefactView {
        val receipt =
            ArtefactRef(
                workspace.root.resolve("blender/beacon.fbx"),
                "fbx",
                "beacon-digest",
                target,
                null,
                null,
                "baked-beacon",
            )
        return ArtefactView(
            receipt,
            mapOf(
                "availability" to "current",
                "pipelineRef" to registration.id,
                "workflowGraphRevision" to graph.revision,
                "stageId" to producer.id,
                "workflowOutputId" to "product",
                "formatVersion" to "2",
            ),
            emptyList(),
            emptyList(),
            null,
            false,
            emptyList(),
        )
    }

    private fun choice(scope: PipelineRequest): IntellijActionCandidate =
        IntellijActionCandidate(
            "Course pipeline",
            target,
            null,
            null,
            null,
            null,
            null,
            false,
            null,
            null,
            null,
            IntellijWorkflowChoice(
                scope,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                emptyList(),
                emptyList(),
                null,
                null,
                null,
                null,
            ),
            null,
        )

    private fun run(
        action: IntellijCreativeAction,
        choice: PipelineRequest,
        approve: Boolean = true,
    ): String? =
        withReview({ note ->
            assertTrue(note, note.startsWith("Open "))
            if (approve) Messages.YES else Messages.NO
        }) { interact { runCatching { controls.contextual(action, choice(choice)) }.exceptionOrNull()?.message } }
}
