package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.AssetView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Page
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineEntry
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineGraph
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineRun
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import com.google.gson.JsonParser
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.TestDialogManager
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.treeStructure.Tree
import com.intellij.util.ui.UIUtil
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.awt.GraphicsEnvironment
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import javax.swing.JButton
import javax.swing.tree.DefaultMutableTreeNode

internal class IntellijContextualCreativeTest : IntellijSdkPlatformTestCase() {
    fun testSavedActingPreviewInspectsValidatesAndConvertsFromTheNativeMenu() {
        assertTrue(GraphicsEnvironment.isHeadless())
        val source = environmentPath("SARGA_INTELLIJ_CREATIVE_EVIDENCE").resolve("acting-preview")
        val directory = Files.createTempDirectory("sarga-intellij-acting-preview-").toRealPath()
        try {
            Files.copy(source.resolve("sarga.build.json"), directory.resolve("sarga.build.json"))
            val saved = Files.copy(source.resolve("preview.yaml"), directory.resolve("preview.yaml"))
            val original = Files.readString(saved)
            val file = checkNotNull(VfsUtil.findFile(saved, true))
            val menu = project.service<IntellijMenuContext>()
            withWindow { window ->
                select("Saved Pipeline Definition") { it.single { choice -> choice == "Inspect Definition" } }
                interact { menu.definition(file) }
                assertEquals(original, text(window, "Sarga Pipeline Definition"))
                select("Saved Pipeline Definition") { it.single { choice -> choice == "Validate Definition" } }
                interact { menu.definition(file) }
                assertTrue(text(window, "Sarga Pipeline Validation").contains("Definition valid."))
                val output = directory.resolve("ActingPreview.sarga")
                val input = TestDialogManager.setTestInputDialog { "$output" }
                val dialog =
                    TestDialogManager.setTestDialog { message ->
                        assertTrue(message.contains(output.toUri().toASCIIString()))
                        assertTrue(message.contains(runSourceDigest(original)))
                        Messages.YES
                    }
                try {
                    select("Saved Pipeline Definition") { it.single { choice -> choice == "Convert Pipeline" } }
                    select("Convert Pipeline") { it.single { choice -> choice == "sarga" } }
                    interact { menu.definition(file) }
                } finally {
                    TestDialogManager.setTestInputDialog(input)
                    TestDialogManager.setTestDialog(dialog)
                }
                assertEquals(original, Files.readString(saved))
                val converted = checkNotNull(VfsUtil.findFile(output, true))
                val digest = interact { IntellijPipelineDefinitions.savedSource(converted) }
                assertTrue(text(window, "Sarga Converted Pipeline").contains(digest.contentDigest))
                select("Saved Pipeline Definition") { it.single { choice -> choice == "Validate Definition" } }
                interact { menu.definition(converted) }
                assertTrue(text(window, "Sarga Pipeline Validation").contains("Definition valid."))
            }
        } finally {
            directory.toFile().deleteRecursively()
        }
    }

    fun testSelectedCourseStageUsesItsExactResolvedGraphAndTypedPorts() {
        val (review, graph) = reviewedCourseStage()
        val selection = checkNotNull(review.workflow?.pipeline)
        val stage = graph.nodes.single { it.id == selection.stageId }
        withWindow { window ->
            val dialog =
                TestDialogManager.setTestDialog { message ->
                    assertTrue(message.contains(selection.pipeline.identity))
                    Messages.YES
                }
            try {
                interact {
                    project.service<IntellijCreativeViews>().contextual(
                        IntellijCreativeAction.PIPELINE_VIEW,
                        review,
                    )
                }
            } finally {
                TestDialogManager.setTestDialog(dialog)
            }
            val description = text(window, stage.label)
            assertTrue(description.contains("Selected stage · ${stage.id}"))
            assertTrue(description.contains(graph.revision))
            val ports = checkNotNull(stage.sdkStage).inputs
            assertEquals(setOf("plan", "project", "asset", "prior"), ports.map { it.id }.toSet())
            ports.forEach { assertTrue(description.contains("Input ${it.id} · ${it.type}")) }
        }
    }

    fun testDecliningTheSelectedPipelineGraphKeepsTheExistingViewAndReceipts() {
        val (review, _) = reviewedCourseStage()
        val selection = checkNotNull(review.workflow?.pipeline)
        val before = interact { readSavedArtefacts(requests, selection.target) }.map { it.ref }.toSet()
        withWindow { window ->
            val selected = window.contentManager.selectedContent
            val reviews = mutableListOf<String>()
            val original =
                TestDialogManager.setTestDialog { message ->
                    reviews.add(message)
                    Messages.NO
                }
            try {
                interact {
                    project.service<IntellijCreativeViews>().contextual(
                        IntellijCreativeAction.PIPELINE_VIEW,
                        review,
                    )
                }
                assertEquals(listOf("Open ${selection.registration?.name} at ${selection.pipeline.identity}?"), reviews)
                assertSame(selected, window.contentManager.selectedContent)
            } finally {
                TestDialogManager.setTestDialog(original)
            }
        }
        assertEquals(before, interact { readSavedArtefacts(requests, selection.target) }.map { it.ref }.toSet())
    }

    fun testPipelineStageRequiresItsRegisteredDefinitionAndOwningTarget() {
        val (review, _) = reviewedCourseStage()
        val workflow = checkNotNull(review.workflow)
        val selection = checkNotNull(workflow.pipeline)
        val creative = project.service<IntellijCreativeViews>()
        val cases =
            listOf(
                review.copy(target = selection.target.copy(target = "preview")) to
                    "The pipeline belongs to a different target.",
                review.copy(workflow = workflow.copy(pipeline = selection.copy(registration = null))) to
                    "Select the registered Sarga pipeline.",
                review.copy(
                    workflow =
                        workflow.copy(
                            pipeline =
                                selection.copy(
                                    pipeline = selection.pipeline.copy(identity = "superseded-definition"),
                                ),
                        ),
                ) to "The pipeline registration changed. Open it again.",
                review.copy(workflow = workflow.copy(pipeline = selection.copy(stageId = null))) to
                    "Select a stage in the resolved pipeline graph.",
            )
        val never =
            TestDialogManager.setTestDialog {
                fail("The invalid selection asked for approval.")
                Messages.NO
            }
        try {
            for ((candidate, message) in cases) {
                val failure =
                    interact {
                        runCatching { creative.contextual(IntellijCreativeAction.PIPELINE_STAGE, candidate) }
                    }.exceptionOrNull()
                assertEquals(message, failure?.message)
            }
        } finally {
            TestDialogManager.setTestDialog(never)
        }
    }

    fun testPipelineStageResultsRejectAMissingRecordedGraphRevision() {
        val (review, _) = reviewedCourseStage()
        val selection = checkNotNull(review.workflow?.pipeline).copy(graphRevision = null)
        val failure =
            interact {
                runCatching { project.service<IntellijCreativeViews>().pipelineResults(selection) }
            }.exceptionOrNull()
        assertEquals("Select the stage from its recorded pipeline graph.", failure?.message)
    }

    fun testTargetPipelineDiscoveryShowsTheRegisteredGraphAndItsActions() {
        val (candidate, graph) = reviewedCourseStage()
        val registration = checkNotNull(candidate.workflow?.pipeline?.registration)
        select("Sarga Pipeline") { labels -> labels.single { it.startsWith(registration.name + " ·") } }
        withWindow { window ->
            val reviewed =
                pipelineDialogs({ Messages.YES }) {
                    openPipeline(IntellijCreativeAction.PIPELINE_VIEW, candidate.copy(workflow = null))
                }
            assertEquals(2, reviewed.size)
            assertTrue(reviewed.first().contains("Discover the SDK pipelines"))
            assertTrue(reviewed.last().contains(checkNotNull(registration.ref).identity))
            val summary = text(window, registration.name)
            assertTrue(summary.contains("Resolved graph · ${graph.revision}"))
            assertTrue(summary.contains("Typed handoffs"))
            assertTrue(summary.contains("descriptor.project → blender-import.project"))
            assertEquals(
                setOf("Stage Actions", "View Pipeline Results"),
                pipelineButtons(window).map(JButton::getText).toSet(),
            )
        }
    }

    fun testDeclinedPipelineDiscoveryLeavesTheExistingToolWindowSelection() {
        val (candidate, _) = reviewedCourseStage()
        withWindow { window ->
            val selected = window.contentManager.selectedContent
            val reviewed =
                pipelineDialogs({ Messages.NO }) {
                    openPipeline(IntellijCreativeAction.PIPELINE_VIEW, candidate.copy(workflow = null))
                }
            assertTrue(reviewed.single().startsWith("Discover the SDK pipelines"))
            assertSame(selected, window.contentManager.selectedContent)
        }
    }

    fun testCancellingRegistrationSelectionDoesNotAskToOpenAGraph() {
        val (candidate, _) = reviewedCourseStage()
        select("Sarga Pipeline", exit = DialogWrapper.CANCEL_EXIT_CODE) { labels ->
            labels.single { it.startsWith("course-artefacts ·") }
        }
        withWindow { window ->
            val selected = window.contentManager.selectedContent
            val reviewed =
                pipelineDialogs({ Messages.YES }) {
                    openPipeline(IntellijCreativeAction.PIPELINE_VIEW, candidate.copy(workflow = null))
                }
            assertTrue(reviewed.single().startsWith("Discover the SDK pipelines"))
            assertSame(selected, window.contentManager.selectedContent)
        }
    }

    fun testDecliningTheDiscoveredGraphLeavesTheExistingToolWindowSelection() {
        val (candidate, _) = reviewedCourseStage()
        select("Sarga Pipeline") { labels -> labels.single { it.startsWith("course-artefacts ·") } }
        withWindow { window ->
            val selected = window.contentManager.selectedContent
            val reviewed =
                pipelineDialogs({ message -> if (message.startsWith("Discover")) Messages.YES else Messages.NO }) {
                    openPipeline(IntellijCreativeAction.PIPELINE_VIEW, candidate.copy(workflow = null))
                }
            assertEquals(2, reviewed.size)
            assertTrue(reviewed.last().startsWith("Open course-artefacts at "))
            assertSame(selected, window.contentManager.selectedContent)
        }
    }

    fun testCancellingTheExecutionScopeLeavesTheResolvedGraphAndNoNewReceipts() {
        val (candidate, graph) = reviewedCourseStage()
        val owner = checkNotNull(candidate.target)
        val before = inventory(owner)
        select("Sarga Pipeline") { labels -> labels.single { it.startsWith("course-artefacts ·") } }
        select("Pipeline Execution Scope", exit = DialogWrapper.CANCEL_EXIT_CODE) { labels ->
            assertTrue(labels.containsAll(listOf("Whole pipeline", "blender-import", "descriptor")))
            "blender-import"
        }
        withWindow { window ->
            val reviewed =
                pipelineDialogs({ Messages.YES }) {
                    openPipeline(IntellijCreativeAction.PIPELINE_RUN, candidate.copy(workflow = null))
                }
            assertEquals(2, reviewed.size)
            assertTrue(text(window, "course-artefacts").contains(graph.revision))
        }
        assertEquals(before, inventory(owner))
    }

    fun testDeclinedWholePipelineReviewPreservesExactGraphAndOutputs() {
        val (candidate, graph) = reviewedCourseStage()
        val selection = checkNotNull(candidate.workflow?.pipeline)
        val whole = replacePipeline(candidate, selection.copy(stageId = null, graphRevision = graph.revision))
        val before = inventory(selection.target)
        withWindow { window ->
            val reviewed =
                pipelineDialogs({ message -> if (message.startsWith("Open ")) Messages.YES else Messages.NO }) {
                    openPipeline(IntellijCreativeAction.PIPELINE_RUN, whole)
                }
            assertEquals(2, reviewed.size)
            assertTrue(reviewed.last().startsWith("Run Whole pipeline at ${graph.revision}?"))
            assertTrue(reviewed.last().contains(selection.pipeline.identity))
            assertTrue(text(window, "course-artefacts").contains("Pipeline outputs"))
        }
        assertEquals(before, inventory(selection.target))
    }

    fun testDeclinedDescriptorStageShowsTheExactOperationAndNoNewReceipt() {
        val (candidate, graph) = reviewedCourseStage()
        val selection = checkNotNull(candidate.workflow?.pipeline)
        val descriptor =
            replacePipeline(candidate, selection.copy(stageId = "descriptor", graphRevision = graph.revision))
        val before = inventory(selection.target)
        withWindow { window ->
            val reviewed =
                pipelineDialogs({ message -> if (message.startsWith("Open ")) Messages.YES else Messages.NO }) {
                    openPipeline(IntellijCreativeAction.PIPELINE_STAGE, descriptor)
                }
            assertEquals(2, reviewed.size)
            assertTrue(reviewed.last().startsWith("Run descriptor at ${graph.revision}?"))
            assertTrue(reviewed.last().contains("sarga.unreal.project"))
            assertTrue(text(window, "descriptor").contains("Selected stage · descriptor"))
        }
        assertEquals(before, inventory(selection.target))
    }

    fun testStageResultsButtonUsesTheExactStageAndGraphWithoutAnotherScopePicker() {
        val (candidate, graph) = reviewedCourseStage()
        val selection = checkNotNull(candidate.workflow?.pipeline)
        val stage = checkNotNull(selection.stageId)
        withWindow { window ->
            pipelineDialogs({ Messages.YES }) {
                openPipeline(IntellijCreativeAction.PIPELINE_VIEW, candidate)
            }
            pipelineButtons(window).single { it.text == "View Pipeline Results" }.doClick()
            val notes = awaitPipelineTab(window, "Results for $stage")
            assertTrue(notes.contains("Selected graph · ${graph.revision}"))
            assertTrue(notes.contains(checkNotNull(selection.registration).id))
        }
    }

    fun testCancellingTheStageActionsPickerKeepsTheReviewedGraph() {
        val (candidate, graph) = reviewedCourseStage()
        val stage = checkNotNull(candidate.workflow?.pipeline?.stageId)
        withWindow { window ->
            pipelineDialogs({ Messages.YES }) {
                openPipeline(IntellijCreativeAction.PIPELINE_VIEW, candidate)
            }
            val opened = window.contentManager.selectedContent
            val intercepted = kotlinx.coroutines.CompletableDeferred<Unit>()
            select("Actions for $stage", exit = DialogWrapper.CANCEL_EXIT_CODE) { labels ->
                assertTrue(labels.any { it.startsWith("Run Selected Stage") })
                assertTrue(labels.any { it.startsWith("View Pipeline Results") })
                intercepted.complete(Unit)
                labels.single { it.startsWith("View Pipeline Results") }
            }
            pipelineButtons(window).single { it.text == "Stage Actions" }.doClick()
            interact(8_000) { intercepted.await() }
            assertSame(opened, window.contentManager.selectedContent)
            assertTrue(text(window, stage).contains(graph.revision))
        }
    }

    fun testStageActionMenuDispatchesOnlyTheExactSelectedGraphResults() {
        for (stage in listOf("descriptor", "blender-import", "blender-reimport")) {
            val (choice, graph) = reviewedCourseStage(stageId = stage)
            val selection = checkNotNull(choice.workflow?.pipeline)
            val original = inventory(selection.target)
            withWindow { window ->
                pipelineDialogs({ Messages.YES }) { openPipeline(IntellijCreativeAction.PIPELINE_VIEW, choice) }
                select("Actions for $stage") { labels ->
                    assertTrue(labels.any { it.startsWith("View Pipeline") })
                    labels.single { it == "View Pipeline Results" }
                }
                pipelineButtons(window).single { it.text == "Stage Actions" }.doClick()
                val notes = awaitPipelineTab(window, "Results for $stage")
                assertTrue(notes.contains(graph.revision))
                val eligible = scopedStageReceipts(selection).map { it.ref }.toSet()
                assertEquals(eligible, visibleReceipts(window))
            }
            assertEquals(original, inventory(selection.target))
        }
    }

    fun testWholeGraphStageMenuCanOpenTheExactStageAndThenReturnToTheGraph() {
        val (choice, graph) = reviewedCourseStage(stageId = "descriptor")
        val selection = checkNotNull(choice.workflow?.pipeline)
        val whole = replacePipeline(choice, selection.copy(stageId = null))
        val registration = checkNotNull(selection.registration)
        withWindow { window ->
            pipelineDialogs({ Messages.YES }) { openPipeline(IntellijCreativeAction.PIPELINE_VIEW, whole) }
            val graphText = text(window, registration.name)
            assertFalse(graphText.contains("Selected stage ·"))
            select("Pipeline Stage") { labels ->
                assertEquals(graph.nodes.map { it.label }, labels)
                labels.single { it == "descriptor" }
            }
            select("Actions for descriptor") { labels -> labels.single { it == "View Pipeline" } }
            val reviewed = kotlinx.coroutines.CompletableDeferred<String>()
            val previous =
                TestDialogManager.setTestDialog { detail ->
                    reviewed.complete(detail)
                    Messages.YES
                }
            try {
                pipelineButtons(window).single { it.text == "Stage Actions" }.doClick()
                val approval = interact { reviewed.await() }
                assertTrue(approval.contains(selection.pipeline.identity))
                val detail = awaitPipelineTab(window, "descriptor")
                assertTrue(detail.contains("Selected stage · descriptor"))
                assertTrue(detail.contains(graph.revision))
            } finally {
                TestDialogManager.setTestDialog(previous)
            }
        }
    }

    fun testCancellingTheGraphStagePickerNeverRequestsAStageAction() {
        val (choice, graph) = reviewedCourseStage(stageId = "descriptor")
        val selection = checkNotNull(choice.workflow?.pipeline)
        val whole = replacePipeline(choice, selection.copy(stageId = null))
        val registration = checkNotNull(selection.registration)
        withWindow { window ->
            pipelineDialogs({ Messages.YES }) { openPipeline(IntellijCreativeAction.PIPELINE_VIEW, whole) }
            val unchanged = window.contentManager.selectedContent
            val visited = kotlinx.coroutines.CompletableDeferred<Unit>()
            select("Pipeline Stage", exit = DialogWrapper.CANCEL_EXIT_CODE) { labels ->
                assertEquals(graph.nodes.map { it.label }, labels)
                visited.complete(Unit)
                labels.first()
            }
            pipelineButtons(window).single { it.text == "Stage Actions" }.doClick()
            interact { visited.await() }
            assertSame(unchanged, window.contentManager.selectedContent)
            assertEquals(registration.name, unchanged?.displayName)
        }
    }

    fun testRunSelectedStageFromItsOwnMenuCanBeDeclinedBeforeExecution() {
        val (choice, graph) = reviewedCourseStage(stageId = "descriptor")
        val selection = checkNotNull(choice.workflow?.pipeline)
        val before = inventory(selection.target)
        withWindow { window ->
            pipelineDialogs({ Messages.YES }) { openPipeline(IntellijCreativeAction.PIPELINE_VIEW, choice) }
            select("Actions for descriptor") { labels -> labels.single { it == "Run Selected Stage" } }
            val reviewed = kotlinx.coroutines.CompletableDeferred<List<String>>()
            val approvals = mutableListOf<String>()
            val previous =
                TestDialogManager.setTestDialog { detail ->
                    approvals += detail
                    when {
                        detail.startsWith("Run ") -> {
                            reviewed.complete(approvals.toList())
                            Messages.NO
                        }

                        detail.startsWith("Open ") -> {
                            Messages.YES
                        }

                        else -> {
                            error("Unexpected stage approval: $detail")
                        }
                    }
                }
            try {
                pipelineButtons(window).single { it.text == "Stage Actions" }.doClick()
                val evidence = interact { reviewed.await() }
                assertTrue(evidence.last().startsWith("Run descriptor at ${graph.revision}?"))
                assertTrue(evidence.last().contains(selection.pipeline.identity))
                assertTrue(text(window, "descriptor").contains("Selected stage · descriptor"))
            } finally {
                TestDialogManager.setTestDialog(previous)
            }
        }
        assertEquals(before, inventory(selection.target))
    }

    private fun scopedStageReceipts(selection: PipelineRequest): List<ArtefactView> {
        val query =
            ArtefactQuery(
                selection.target,
                null,
                null,
                null,
                stageId = selection.stageId,
            )
        return interact { readScopedArtefacts(requests, query) }.filter { view ->
            view.ref.receiptId != null &&
                view.metadata["pipelineRef"] == selection.registration?.id &&
                view.metadata["workflowGraphRevision"] == selection.graphRevision
        }
    }

    fun testSelectedPipelineRejectsAPreviousGraphBeforeOpeningResults() {
        val (candidate, _) = reviewedCourseStage()
        val selection = checkNotNull(candidate.workflow?.pipeline)
        val stale = replacePipeline(candidate, selection.copy(graphRevision = "previous-graph"))
        expectRejectedGraph(stale, "pipeline.graph-changed: The graph differs from the recorded revision.")
    }

    fun testSelectedPipelineRejectsAStageRemovedFromTheCurrentGraph() {
        val (candidate, _) = reviewedCourseStage()
        val selection = checkNotNull(candidate.workflow?.pipeline)
        val removed = replacePipeline(candidate, selection.copy(stageId = "retired-import"))
        expectRejectedGraph(removed, "The selected stage is no longer in the pipeline graph.")
    }

    fun testWholeGraphResultsKeepTheReceiptOfTheSelectedProducer() =
        withFreshCourseInputs { candidate, graph, _ ->
            val selection = checkNotNull(candidate.workflow?.pipeline)
            val whole = replacePipeline(candidate, selection.copy(stageId = null))
            val expected = stageReceipts(selection, graph.revision, "descriptor")
            assertTrue(expected.isNotEmpty())
            withWindow { window ->
                pipelineDialogs({ Messages.YES }) { openPipeline(IntellijCreativeAction.PIPELINE_VIEW, whole) }
                select("Results Scope") { labels ->
                    val scopes = setOf("Whole pipeline", "descriptor", "blender-import", "blender-reimport")
                    assertTrue(labels.containsAll(scopes))
                    "descriptor"
                }
                pipelineButtons(window).single { it.text == "View Pipeline Results" }.doClick()
                val notes = awaitPipelineTab(window, "Results for descriptor")
                assertTrue(notes.contains("Selected graph · ${graph.revision}"))
                assertEquals(expected, visibleReceipts(window))
            }
        }

    fun testCancellingWholeGraphResultsScopeLeavesThePipelineSelected() {
        val (candidate, graph) = reviewedCourseStage()
        val selection = checkNotNull(candidate.workflow?.pipeline)
        val whole = replacePipeline(candidate, selection.copy(stageId = null))
        withWindow { window ->
            pipelineDialogs({ Messages.YES }) { openPipeline(IntellijCreativeAction.PIPELINE_VIEW, whole) }
            val opened = window.contentManager.selectedContent
            val intercepted = kotlinx.coroutines.CompletableDeferred<Unit>()
            select("Results Scope", exit = DialogWrapper.CANCEL_EXIT_CODE) { labels ->
                assertTrue(labels.contains("Whole pipeline"))
                intercepted.complete(Unit)
                "Whole pipeline"
            }
            pipelineButtons(window).single { it.text == "View Pipeline Results" }.doClick()
            interact(8_000) { intercepted.await() }
            assertSame(opened, window.contentManager.selectedContent)
            assertTrue(text(window, checkNotNull(selection.registration).name).contains(graph.revision))
        }
    }

    fun testWholePipelineResultsWithoutAGraphShowAllRecordedCourseRevisions() {
        val (candidate, _) = reviewedCourseStage()
        val selection = checkNotNull(candidate.workflow?.pipeline)
        val registration = checkNotNull(selection.registration)
        val expected =
            interact { readSavedArtefacts(requests, selection.target) }
                .filter { it.metadata["pipelineRef"] == registration.id && it.ref.receiptId != null }
                .map { it.ref }
                .toSet()
        assertTrue(expected.isNotEmpty())
        withWindow { window ->
            openPipelineResults(selection.copy(stageId = null, graphRevision = null))
            val notes = text(window, "Results for ${registration.name}")
            assertTrue(notes.contains("Showing recorded graph revisions."))
            assertEquals(expected, visibleReceipts(window))
        }
    }

    fun testOldGraphResultsCannotShowReceiptsFromTheCurrentGraph() =
        withFreshCourseInputs { candidate, graph, _ ->
            val selection = checkNotNull(candidate.workflow?.pipeline)
            val stage = "descriptor"
            assertTrue(stageReceipts(selection, graph.revision, stage).isNotEmpty())
            withWindow { window ->
                openPipelineResults(selection.copy(stageId = stage, graphRevision = "older-course-graph"))
                val notes = text(window, "Results for descriptor")
                assertTrue(notes.contains("Selected graph · older-course-graph"))
                assertTrue(notes.contains("Sarga returned no saved receipt lineage for this pipeline selection."))
                assertTrue(visibleReceipts(window).isEmpty())
            }
        }

    fun testPipelineResultsRejectTheWrongRegistrationBeforeListingReceipts() {
        val (candidate, _) = reviewedCourseStage()
        val selection = checkNotNull(candidate.workflow?.pipeline)
        val wrong = selection.copy(pipeline = selection.pipeline.copy(identity = "unreviewed-pipeline"))
        val failure =
            interact {
                runCatching { project.service<IntellijCreativeViews>().pipelineResults(wrong) }
            }.exceptionOrNull()
        assertEquals("Select the registered pipeline definition again.", failure?.message)
    }

    fun testPinnedStageRejectsAChangedSavedInputBeforeReview() =
        withFreshCourseInputs { candidate, _, projectReceipt ->
            val selection = checkNotNull(candidate.workflow?.pipeline)
            val wrong = projectReceipt.copy(identity = "superseded-project-digest")
            val prepared = replacePipeline(candidate, selection.copy(inputBindings = mapOf("project" to wrong)))
            expectRejectedGraph(
                prepared,
                "The saved input for project changed. Review the current pipeline.",
                IntellijCreativeAction.PIPELINE_STAGE,
            )
        }

    fun testPinnedStageRequiresTheOtherProducerEvenWithTheExactProjectDigest() =
        withFreshCourseInputs { candidate, _, projectReceipt ->
            val selection = checkNotNull(candidate.workflow?.pipeline)
            val exact = replacePipeline(candidate, selection.copy(inputBindings = mapOf("project" to projectReceipt)))
            val before = inventory(selection.target)
            expectRejectedGraph(
                exact,
                "Run source to save a matching receipt for asset.",
                IntellijCreativeAction.PIPELINE_STAGE,
            )
            assertEquals(before, inventory(selection.target))
        }

    fun testCancellingSavedInputSelectionStopsBeforeTheStageReview() =
        withFreshCourseInputs { candidate, graph, projectReceipt ->
            val selection = checkNotNull(candidate.workflow?.pipeline)
            select("Saved input for project", exit = DialogWrapper.CANCEL_EXIT_CODE) { labels ->
                labels.single { it.contains(projectReceipt.identity) }
            }
            val before = inventory(selection.target)
            withWindow { window ->
                val reviewed =
                    pipelineDialogs({ Messages.YES }) { openPipeline(IntellijCreativeAction.PIPELINE_STAGE, candidate) }
                assertEquals(1, reviewed.size)
                assertTrue(reviewed.single().startsWith("Open "))
                assertTrue(text(window, "blender-import").contains(graph.revision))
            }
            assertEquals(before, inventory(selection.target))
        }

    fun testCurrentAssetDependenciesReportBothExactInputReceiptsAndDerivedVariants() {
        val (candidate, _) = reviewedCourseStage()
        val target = checkNotNull(candidate.target)
        val prior =
            interact { readSavedArtefacts(requests, target) }.single {
                it.metadata["stageId"] ==
                    "blender-import"
            }
        val view = interact { requests.query<AssetView>(prior.ref, SargaWorkflowServer::asset) }
        val provenance = checkNotNull(view.provenance)
        assertEquals(2, provenance.dependencies.size)
        assertTrue(provenance.derivedVariants.isNotEmpty())
        withWindow { window ->
            openPipeline(IntellijCreativeAction.ASSET_DEPENDENCIES, assetCandidate(candidate, prior.ref))
            val description = text(window, "Sarga Asset Dependencies")
            assertTrue(description.contains(prior.ref.identity))
            for (input in provenance.dependencies) {
                assertTrue(description.contains("Input · ${input.receiptId} · ${input.availability} · ${input.digest}"))
            }
            for (derived in provenance.derivedVariants) {
                assertTrue(
                    description.contains(
                        "Derived output · ${derived.receiptId} · ${derived.availability} · ${derived.digest}",
                    ),
                )
            }
        }
    }

    fun testAssetPreviewWithoutALocalMemberStillShowsTheExactSavedAsset() {
        val (candidate, _) = reviewedCourseStage()
        val target = checkNotNull(candidate.target)
        val prior =
            interact { readSavedArtefacts(requests, target) }.single {
                it.metadata["stageId"] ==
                    "blender-import"
            }
        val view = interact { requests.query<AssetView>(prior.ref, SargaWorkflowServer::asset) }
        assertTrue(view.previews.none { it.uri.scheme == "file" && it.uri.authority == null })
        withWindow { window ->
            val previous = FileEditorManager.getInstance(project).openFiles.toList()
            openPipeline(IntellijCreativeAction.ASSET_PREVIEW, assetCandidate(candidate, prior.ref))
            assertTrue(text(window, "Sarga Asset Preview").contains(prior.ref.identity))
            assertEquals(previous, FileEditorManager.getInstance(project).openFiles.toList())
        }
    }

    fun testDecliningNativeAssetHandoffReviewsTheExactReceiptAndDigest() {
        val (candidate, _) = reviewedCourseStage()
        val target = checkNotNull(candidate.target)
        val prior =
            interact { readSavedArtefacts(requests, target) }.single {
                it.metadata["stageId"] ==
                    "blender-import"
            }
        withWindow { window ->
            val selected = window.contentManager.selectedContent
            val reviewed =
                pipelineDialogs({ Messages.NO }) {
                    openPipeline(IntellijCreativeAction.ASSET_NATIVE, assetCandidate(candidate, prior.ref))
                }
            val prompt = reviewed.single()
            assertTrue(prompt.startsWith("Open ${prior.ref.uri} in its configured native tool?"))
            assertTrue(prompt.contains("${prior.ref.receiptId} · ${prior.ref.identity}"))
            assertSame(selected, window.contentManager.selectedContent)
        }
    }

    fun testCreativeActionPreservesProviderDiagnosticsBeforeSelection() {
        val (candidate, _) = reviewedCourseStage()
        val issue = Diagnostic("STALE_PIPELINE", "error", "Select the current graph.", null, null, null)
        val failure =
            runCatching {
                openPipeline(IntellijCreativeAction.PIPELINE_STAGE, candidate.copy(workflow = null, diagnostic = issue))
            }.exceptionOrNull()
        assertTrue(failure?.message.orEmpty().contains(issue.code))
        assertTrue(failure?.message.orEmpty().contains(issue.message))
    }

    fun testAStageActionWithoutAResolvedSelectionDoesNotOfferAPipelinePicker() {
        val (candidate, _) = reviewedCourseStage()
        val reviewed =
            pipelineDialogs({ error("A stage action cannot browse for a replacement pipeline.") }) {
                assertEquals(
                    "Select a stage in the resolved pipeline graph.",
                    creativeFailure(IntellijCreativeAction.PIPELINE_STAGE, candidate.copy(workflow = null))?.message,
                )
            }
        assertTrue(reviewed.isEmpty())
    }

    fun testAssetActionsRequireAnExactSavedReceipt() {
        val (candidate, _) = reviewedCourseStage()
        val failure = creativeFailure(IntellijCreativeAction.ASSET_DEPENDENCIES, candidate.copy(evidence = null))
        assertEquals("Select an exact saved Sarga asset.", failure?.message)
    }

    fun testCancellingAssetSearchLeavesTheCurrentViewUnchanged() {
        val (candidate, _) = reviewedCourseStage()
        val previousInput =
            TestDialogManager.setTestInputDialog { prompt ->
                assertEquals("Asset name or path", prompt)
                null
            }
        try {
            withWindow { window ->
                val selected = window.contentManager.selectedContent
                openPipeline(IntellijCreativeAction.ASSET_BROWSE, candidate)
                assertSame(selected, window.contentManager.selectedContent)
            }
        } finally {
            TestDialogManager.setTestInputDialog(previousInput)
        }
    }

    private fun assetCandidate(
        candidate: IntellijActionCandidate,
        receipt: ArtefactRef,
    ): IntellijActionCandidate =
        candidate.copy(
            evidence = IntellijEvidenceChoice(receipt, null, null, null, null, null, null, null, null, null),
            workflow = null,
        )

    private fun expectRejectedGraph(
        candidate: IntellijActionCandidate,
        message: String,
        action: IntellijCreativeAction = IntellijCreativeAction.PIPELINE_VIEW,
    ) {
        withWindow { window ->
            val original = window.contentManager.selectedContent
            val reviews =
                pipelineDialogs({ Messages.YES }) {
                    assertEquals(message, creativeFailure(action, candidate)?.message)
                }
            assertTrue(reviews.single().startsWith("Open "))
            if (action ==
                IntellijCreativeAction.PIPELINE_VIEW
            ) {
                assertSame(original, window.contentManager.selectedContent)
            }
        }
    }

    private fun creativeFailure(
        action: IntellijCreativeAction,
        choice: IntellijActionCandidate,
    ): Throwable? =
        interact {
            runCatching {
                project.service<IntellijCreativeViews>().contextual(
                    action,
                    choice,
                )
            }
        }.exceptionOrNull()

    private fun withFreshCourseInputs(use: (IntellijActionCandidate, PipelineGraph, ArtefactRef) -> Unit) {
        val root = Files.createTempDirectory("sarga-intellij-course-receipt-").toRealPath()
        val source = Path.of(archivedCourseRoot())
        try {
            copyFixtureInputs(source, root)
            source.resolve("build/plans").toFile().copyRecursively(root.resolve("build/plans").toFile())
            val (choice, graph) = reviewedCourseStage(root.toUri(), "blender-import")
            val selection = checkNotNull(choice.workflow?.pipeline)
            val target = selection.target
            val result =
                interact {
                    val reviewed = selection.copy(stageId = "descriptor", grant = grant(target, "pipeline.stage"))
                    requests.run<PipelineRun>(
                        "Prepare Course descriptor",
                        reviewed,
                        send = SargaWorkflowServer::runPipeline,
                    )
                }
            val receipt =
                result.receiptLineage
                    .single { it.stageId == "descriptor" && it.outputId == "project" }
                    .receipt
            assertTrue("Published descriptor is missing at ${receipt.uri}", Files.exists(Path.of(receipt.uri)))
            use(choice, graph, receipt)
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    private fun stageReceipts(
        selection: PipelineRequest,
        graph: String,
        stage: String,
    ): Set<ArtefactRef> =
        interact { readSavedArtefacts(requests, selection.target) }
            .filter { it.metadata["stageId"] == stage && it.metadata["workflowGraphRevision"] == graph }
            .map { it.ref }
            .toSet()

    private fun openPipelineResults(selection: PipelineRequest) {
        interact { project.service<IntellijCreativeViews>().pipelineResults(selection) }
    }

    private fun visibleReceipts(window: ToolWindow): Set<ArtefactRef> {
        val tree =
            checkNotNull(
                UIUtil.findComponentOfType(
                    checkNotNull(window.contentManager.selectedContent).component,
                    Tree::class.java,
                ),
            )
        val root = tree.model.root as DefaultMutableTreeNode
        return root
            .depthFirstEnumeration()
            .toList()
            .mapNotNull {
                ((it as DefaultMutableTreeNode).userObject as? IntellijResultRow)?.artefact?.ref
            }.toSet()
    }

    private fun openPipeline(
        action: IntellijCreativeAction,
        choice: IntellijActionCandidate,
    ) {
        interact { project.service<IntellijCreativeViews>().contextual(action, choice) }
    }

    private fun replacePipeline(
        candidate: IntellijActionCandidate,
        selection: PipelineRequest,
    ): IntellijActionCandidate = candidate.copy(workflow = checkNotNull(candidate.workflow).copy(pipeline = selection))

    private fun inventory(target: TargetRef): Set<ArtefactRef> =
        interact { readSavedArtefacts(requests, target) }.map { it.ref }.toSet()

    private fun pipelineButtons(window: ToolWindow): Collection<JButton> =
        UIUtil.findComponentsOfType(checkNotNull(window.contentManager.selectedContent).component, JButton::class.java)

    private fun awaitPipelineTab(
        window: ToolWindow,
        label: String,
    ): String =
        interact(15_000) {
            withTimeout(12_000) {
                while (withContext(
                        Dispatchers.EDT,
                    ) { window.contentManager.selectedContent?.displayName != label }
                ) {
                    delay(25)
                }
                withContext(Dispatchers.EDT) { text(window, label) }
            }
        }

    private fun pipelineDialogs(
        answer: (String) -> Int,
        execute: () -> Unit,
    ): List<String> {
        val messages = mutableListOf<String>()
        val previous =
            TestDialogManager.setTestDialog { message ->
                messages += message
                answer(message)
            }
        try {
            execute()
        } finally {
            TestDialogManager.setTestDialog(previous)
        }
        return messages
    }

    private fun archivedCourseRoot(): URI {
        val evidence = environmentPath("SARGA_INTELLIJ_CREATIVE_EVIDENCE")
        return archivedProject(evidence.resolve("current/course-project.json")).workspace.root
    }

    private fun reviewedCourseStage(
        root: URI = archivedCourseRoot(),
        stageId: String = "blender-reimport",
    ): Pair<IntellijActionCandidate, PipelineGraph> {
        assertTrue(GraphicsEnvironment.isHeadless())
        val snapshot = interact { requests.read { it.openProject(OpenProject(root)) } }
        val target = snapshot.targets.single { it.ref.target == "course" }.ref
        val registration =
            interact {
                val query = PipelineQuery(target, ":course-artefacts", null, grant(target, "pipeline.discover"))
                requests.query<Page<PipelineEntry>>(query, SargaWorkflowServer::pipelines).items.single()
            }
        val selection =
            PipelineRequest(
                target,
                checkNotNull(registration.ref),
                null,
                emptyList(),
                null,
                grant(target, "pipeline.inspect"),
                registration,
            )
        val graph = interact { requests.query<PipelineGraph>(selection, SargaWorkflowServer::pipelineGraph) }
        val stage = graph.nodes.single { it.id == stageId }
        val exact = selection.copy(stageId = stage.id, graphRevision = graph.revision, grant = null)
        val subject =
            IntellijActionSubject(
                workflow = IntellijWorkflowSelection(pipeline = IntellijPipelineSelection(exact, graph)),
            )
        val context = interact { requests.actionContext(IntellijActionSelection(subject, target.workspace)) }
        val review =
            context.actions
                .single { it.id == "pipeline.view" }
                .candidates
                .single()
        return review to graph
    }

    fun testOlderUnrealReceiptReportsWhyReimportIsUnavailable() {
        val (anchor, prior) = knownUnrealReceipt("SARGA_INTELLIJ_STALE_NATIVE_RECIPE_EVIDENCE")
        val target = checkNotNull(prior.target)
        val outputBefore = interact { readSavedArtefacts(requests, target) }.map { it.ref.receiptId }.toSet()
        val selection = interact { checkNotNull(anchor.request(requests)) }
        val context = interact { requests.actionContext(selection) }
        assertFalse(context.actions.any { it.id == "asset.reimport" })
        withWindow { window ->
            interact { project.service<IntellijMenuContext>().invoke(anchor, "asset.inspect") }
            val description = text(window, "Sarga Asset")
            assertTrue(description.contains("ASSET_RECIPE_STALE"))
            assertTrue(description.contains("The asset receipt belongs to a previous resolved graph."))
            assertTrue(description.contains(prior.identity))
        }
        assertEquals(outputBefore, interact { readSavedArtefacts(requests, target) }.map { it.ref.receiptId }.toSet())
    }

    fun testContextualUnrealReimportReviewsTheExactPriorReceipt() {
        assertTrue(GraphicsEnvironment.isHeadless())
        val (anchor, prior) = knownUnrealReceipt("SARGA_INTELLIJ_NATIVE_RECIPE_EVIDENCE")
        val target = checkNotNull(prior.target)
        val outputBefore = interact { readSavedArtefacts(requests, target) }.map { it.ref.receiptId }.toSet()
        val priorId = checkNotNull(prior.receiptId)
        val action = "asset.reimport"
        val menu = project.service<IntellijMenuContext>()
        val context = interact { requests.actionContext(checkNotNull(anchor.request(requests))) }
        val reimport =
            checkNotNull(context.actions.singleOrNull { it.id == action }) {
                "Unreal receipt $priorId action IDs: ${context.actions.map { it.id }}"
            }
        val choices = reimport.candidates.filter { it.diagnostic == null }
        assertEquals("Unreal reimport selection: ${reimport.diagnostic}; ${reimport.candidates}", 1, choices.size)
        val offered = choices.single()
        val recipe = checkNotNull(offered.evidence?.assetRecipe)
        val native = checkNotNull(recipe.native)
        assertEquals(priorId, native.prior?.receiptId)
        var asked = false
        val dialog =
            TestDialogManager.setTestDialog { message ->
                assertTrue(message.contains("Prior asset · $priorId · ${prior.identity}"))
                assertTrue(message.contains("Destination · ${native.packagePath}"))
                assertTrue(message.contains("Settings schema · ${native.settingsSchema}"))
                assertTrue(message.contains("${recipe.id} · ${recipe.revision}"))
                asked = true
                Messages.NO
            }
        try {
            interact { menu.invoke(anchor, action) }
        } finally {
            TestDialogManager.setTestDialog(dialog)
        }
        assertTrue(asked)
        val outputAfter = interact { readSavedArtefacts(requests, target) }.map { it.ref.receiptId }.toSet()
        assertEquals(outputBefore, outputAfter)
    }

    private fun knownUnrealReceipt(fixture: String): Pair<IntellijActionAnchor, ArtefactRef> {
        val evidence = environmentPath(fixture)
        val record = JsonParser.parseString(Files.readString(evidence)).asJsonObject
        val root = Path.of(record.get("workspace").asString)
        val snapshot = interact { requests.read { it.openProject(OpenProject(root.toUri())) } }
        val target = snapshot.targets.single { it.ref.target == "course" }.ref
        val priorId = record.getAsJsonObject("prior").get("receiptId").asString
        val receipts = interact { readSavedArtefacts(requests, target) }
        val outputBefore = receipts.map { it.ref.receiptId }.toSet()
        val prior =
            checkNotNull(receipts.singleOrNull { it.ref.receiptId == priorId }?.ref) {
                "Expected prior reimport receipt $priorId in $root. Found $outputBefore."
            }
        val entry = IntellijInventoryEntry(prior.format, priorId, IntellijInventorySelection.Asset(prior))
        val node = IntellijInventoryNode(prior.format, snapshot, target = target, entry = entry)
        return IntellijActionAnchor(null, node, target.workspace) to prior
    }

    private fun archivedProject(path: Path): ProjectSnapshot =
        decode(JsonParser.parseString(Files.readString(path)).asJsonObject.get("value"))

    private fun grant(
        target: TargetRef,
        action: String,
    ) = ActionGrant(target.workspace, action, true, target.graphFingerprint, "Review Course pipeline")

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

    private fun text(
        window: ToolWindow,
        heading: String,
    ): String {
        val selected = checkNotNull(window.contentManager.selectedContent)
        assertEquals(heading, selected.displayName)
        val details = checkNotNull(UIUtil.findComponentOfType(selected.component, JBTextArea::class.java))
        assertFalse(details.isEditable)
        return details.text
    }
}
