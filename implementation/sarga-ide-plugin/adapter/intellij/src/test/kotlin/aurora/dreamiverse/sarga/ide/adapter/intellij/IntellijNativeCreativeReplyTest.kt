package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactProjection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactProjectionItem
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactProjectionQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.AssetQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.AssetView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CapabilitySet
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Page
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineEntry
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineExport
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineGraph
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineHandoff
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineNode
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineProducer
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineReceiptLineage
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineRun
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineSlot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineSource
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineStageDetails
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardAction
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardActionQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardActionReview
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardProductionRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardShot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetModel
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import com.intellij.openapi.components.service
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.TestDialogManager
import com.intellij.openapi.wm.ToolWindow
import com.intellij.ui.treeStructure.Tree
import com.intellij.util.ui.UIUtil
import java.net.URI
import java.util.concurrent.CompletableFuture
import javax.swing.tree.DefaultMutableTreeNode

internal class IntellijNativeCreativeReplyTest : IntellijNativeReplyTestCase() {
    private val boards by lazy { IntellijStoryboards(project) }
    private val creative get() = project.service<IntellijCreativeViews>()
    private val projection get() = IntellijArtefactProjection(requests, project.service())
    private val workspace = WorkspaceRef("course", URI("file:///retained-course/"), 9)
    private val target = TargetRef(workspace, ":course", "course", "installed", "course-graph-r9", SourceDialect.KOTLIN)
    private val boardRef = ref("arrival", "sarga.storyboard")
    private val board =
        StoryboardView(boardRef, "Arrival", "arrival-r9", listOf(shot("entrance"), shot("departure")), emptyList())
    private val nativeAction =
        StoryboardAction(
            "render-animatic",
            "action-r3",
            board.revision,
            "entrance",
            "unreal-editor",
            ":course",
            emptyList(),
            StoryboardActionReview(
                "plan",
                "plan-r3",
                listOf("entrance"),
                listOf("arrival.entrance"),
                "ArrivalSequence",
            ),
        )
    private val pipeline = ref("course-asset-pipeline", "sarga.pipeline")
    private val registration =
        PipelineEntry(":course-assets", "Course Assets", "1", "project", true, pipeline, "registration-r9")
    private val input = ref("course-project", "sarga.unreal.project")
    private val output = ref("course-asset", "sarga.unreal.content")
    private val expectedInputs =
        mapOf(
            "availability" to "current",
            "pipelineRef" to registration.id,
            "workflowGraphRevision" to "pipeline-r9",
            "stageId" to "project",
            "workflowOutputId" to "descriptor",
            "formatVersion" to "1",
        )
    private val graph =
        PipelineGraph(
            pipeline,
            "pipeline-r9",
            listOf(
                PipelineNode(
                    "project",
                    "Describe Course",
                    mapOf("plan" to "sarga.plan"),
                    mapOf("descriptor" to input.format),
                    null,
                    null,
                ),
                PipelineNode(
                    "import",
                    "Import Beacon",
                    emptyMap(),
                    emptyMap(),
                    workspace.root.resolve("Content/Props"),
                    null,
                    parameterTypes = mapOf("package" to "string"),
                    sdkStage =
                        PipelineStageDetails(
                            ":import",
                            "sarga.unreal.asset-import",
                            1,
                            "native",
                            "unreal-editor",
                            null,
                            "desktop-editor",
                            ":course",
                            listOf(
                                PipelineSlot(
                                    "project",
                                    input.format,
                                    1,
                                    "single",
                                    PipelineProducer("stage", "project", "descriptor"),
                                ),
                            ),
                            listOf(PipelineSlot("asset", output.format, null, "single", null)),
                            PipelineSource("Pipeline.sarga", 19, 3),
                        ),
                ),
            ),
            listOf(PipelineHandoff("project", "descriptor", "import", "project", input.format)),
            dependencies = mapOf("import" to listOf("project")),
            inputRevision = "inputs-r9",
            exports = listOf(PipelineExport("content", PipelineProducer("stage", "import", "asset"), "Content/Props")),
        )

    fun testApprovedShotProductionShowsThePartialPreviewAndExactFinalReceipt() =
        withEvidenceWindow { window ->
            val partial = ref("arrival-animatic-preview", "unreal.storyboard.media")
            val final = ref("arrival-animatic", "unreal.storyboard.media")
            val warning = issue("FRAME_REUSED", "Previously rendered range was reused.").copy(severity = "warning")
            selectProduction(board, nativeAction)
            nativeExchange("produceBoard") { payload ->
                val request = decode<WorkflowInput<StoryboardProductionRequest>>(payload)
                assertEquals(boardRef, request.input.board)
                assertEquals(nativeAction, request.input.action)
                assertEquals("storyboard.run", request.input.grant.action)
                assertTrue(
                    requests.progress(
                        request.progressToken,
                        SargaProgress(
                            "preview",
                            50,
                            listOf(partial),
                            listOf(warning),
                            null,
                            OperationPhase.RUNNING,
                            "render-preview",
                        ),
                    ),
                )
                CompletableFuture.completedFuture(reply(listOf(final, partial)))
            }
            withReview({ message ->
                assertTrue(
                    message.lines().containsAll(
                        listOf(
                            "Arrival",
                            board.revision,
                            "Entrance",
                            "Sequence ArrivalSequence",
                            "Entry · arrival.entrance",
                        ),
                    ),
                )
                Messages.YES
            }) { interact { boards.chooseProduction(board, "entrance") } }
            assertEquals(setOf(partial, final), resultRefs(window).toSet())
            val summary = evidenceText(window, "Storyboard Outputs")
            assertTrue(summary.contains("FRAME_REUSED"))
            assertTrue(summary.contains("Entry  entrance"))
        }

    fun testCancelledProductionKeepsPublishedOutputsInTheSameShotAndExcludesTheCompanionShot() =
        withEvidenceWindow { window ->
            val retained = ref("arrival-partial", "unreal.storyboard.media")
            val cancelled = issue("PRODUCTION_INTERRUPTED", "The requested animatic was cancelled.")
            nativeReply("storyboard", board)
            nativeReply("storyboardActions", listOf(nativeAction)) { payload ->
                assertEquals("entrance", decode<StoryboardActionQuery>(payload).shotId)
            }
            nativeExchange("produceBoard") { payload ->
                val request = decode<WorkflowInput<StoryboardProductionRequest>>(payload)
                assertTrue(
                    requests.progress(
                        request.progressToken,
                        SargaProgress(
                            "preview",
                            25,
                            listOf(retained),
                            listOf(cancelled),
                            null,
                            OperationPhase.CANCELLED,
                            "preview",
                        ),
                    ),
                )
                CompletableFuture.completedFuture(reply(null, listOf(cancelled), OperationPhase.CANCELLED))
            }
            val problem =
                withReview({ Messages.YES }) {
                    interact {
                        runCatching {
                            boards.reviewProduction(
                                boardChoice("entrance", nativeAction),
                            )
                        }.exceptionOrNull()
                    }
                }
            assertEquals("Sarga operation cancelled.", problem?.message)
            assertEquals(listOf(retained), resultRefs(window))
            assertTrue(evidenceText(window, "Storyboard Outputs").contains(cancelled.message))

            nativeReply("storyboard", board)
            nativeReply("storyboard", board)
            interact { boards.open(boardRef, "entrance", board.revision) }
            val selected = selectedStoryboard(window)
            interact { selected.actions.getValue("View Results")() }
            assertEquals(listOf(retained), resultRefs(window))

            nativeReply("storyboard", board)
            nativeReply("storyboard", board)
            interact { boards.open(boardRef, "departure", board.revision) }
            val other = selectedStoryboard(window)
            interact { other.actions.getValue("View Results")() }
            assertEmpty(resultRefs(window))
            assertTrue(evidenceText(window, "Storyboard Results").contains("Entry · departure"))
        }

    fun testWholeBoardApprovalUsesTheSdkSequenceWithoutAddingAnEntry() =
        withEvidenceWindow { window ->
            val selected = nativeAction.copy(shotId = null, review = null)
            val finished = ref("arrival-whole-board", "unreal.storyboard.media")
            selectProduction(board, selected)
            nativeReply("produceBoard", listOf(finished)) { payload ->
                val request = decode<WorkflowInput<StoryboardProductionRequest>>(payload).input
                assertNull(request.action.shotId)
                assertNull(request.action.review)
                assertEquals(boardRef, request.board)
            }
            withReview({ message ->
                assertTrue(message.lines().contains("Whole board"))
                assertFalse(message.contains("Entry ·"))
                Messages.YES
            }) { interact { boards.chooseProduction(board, null) } }
            assertEquals(listOf(finished), resultRefs(window))
            assertTrue(evidenceText(window, "Storyboard Outputs").contains("Entry  Whole board"))
        }

    fun testFailedProductionWithoutPublishedEvidenceLeavesTheBoardOpen() =
        withEvidenceWindow { window ->
            val problem = issue("PRODUCTION_REJECTED", "The native plan is no longer available.")
            nativeReply("storyboard", board)
            interact { boards.open(boardRef) }
            val original = window.contentManager.selectedContent
            selectProduction(board, nativeAction)
            nativeReject("produceBoard", problem)
            val failed =
                withReview({ Messages.YES }) {
                    interact { runCatching { boards.chooseProduction(board, "entrance") }.exceptionOrNull() }
                }
            assertEquals(problem.description(), failed?.message)
            assertSame(original, window.contentManager.selectedContent)
        }

    fun testProductionFailureRetainsTheProviderDiagnosticWhenNoOutputWasPublished() =
        withEvidenceWindow { window ->
            val problem = issue("FRAME_INPUT_GONE", "The reviewed camera frames are no longer available.")
            selectProduction(board, nativeAction)
            nativeExchange("produceBoard") { payload ->
                val token = decode<WorkflowInput<StoryboardProductionRequest>>(payload).progressToken
                assertTrue(
                    requests.progress(
                        token,
                        SargaProgress(
                            "animatic",
                            null,
                            emptyList(),
                            listOf(problem),
                            null,
                            OperationPhase.FAILED,
                            "render",
                        ),
                    ),
                )
                CompletableFuture.completedFuture(reply(null, listOf(problem), OperationPhase.FAILED))
            }
            val failure =
                withReview({ Messages.YES }) {
                    interact { runCatching { boards.chooseProduction(board, "entrance") }.exceptionOrNull() }
                }
            assertEquals(problem.description(), failure?.message)
            assertEmpty(resultRefs(window))
            assertTrue(evidenceText(window, "Storyboard Outputs").contains(problem.message))
        }

    fun testStoryboardsGalleryKeepsTheReadOnlyProjectScopeAcrossPages() =
        withEvidenceWindow { window ->
            val second = board.copy(board = ref("alternate", "sarga.storyboard"), title = "Alternate Arrival")
            val diagnostic = issue("TARGET_UNAVAILABLE", "The desktop storyboard collection is unavailable.")
            nativeReply(
                "projectStoryboards",
                IntellijProjectViewPage(
                    listOf(board),
                    "second",
                    "gallery-r9",
                    listOf(IntellijProjectTargetDiagnostic(target, listOf(diagnostic))),
                ),
            ) { body ->
                val query = decode<IntellijProjectViewQuery>(body)
                assertEquals(workspace, query.workspace)
                assertEquals(target, query.target)
                assertNull(query.cursor)
            }
            nativeReply(
                "projectStoryboards",
                IntellijProjectViewPage(
                    listOf(board, second),
                    null,
                    "gallery-r9",
                    listOf(IntellijProjectTargetDiagnostic(target, listOf(diagnostic))),
                ),
            ) { body ->
                val query = decode<IntellijProjectViewQuery>(body)
                assertEquals("second", query.cursor)
                assertEquals(target, query.target)
            }
            interact { boards.gallery(workspace, target) }
            val outline = root(window)
            val rootItem = outline.userObject as IntellijStoryboardItem
            val names = rootItem.children.map { it.label }
            assertEquals(listOf("Arrival · :course · course", "Alternate Arrival · :course · course"), names)
            assertEquals(1, rootItem.details.lines().count { it.contains(diagnostic.description()) })
        }

    fun testChangingTheGalleryRevisionDoesNotMixTwoStoryboardsPages() =
        withEvidenceWindow { window ->
            nativeReply("projectStoryboards", IntellijProjectViewPage(listOf(board), "next", "before", emptyList()))
            nativeReply("projectStoryboards", IntellijProjectViewPage(listOf(board), null, "after", emptyList()))
            val failure = interact { runCatching { boards.gallery(workspace) }.exceptionOrNull() }
            assertEquals("The storyboard catalogue changed. Open the gallery again.", failure?.message)
            assertNull(window.contentManager.selectedContent)
        }

    fun testARepeatedGalleryCursorStopsBeforeRenderingAnIncompleteCatalogue() =
        withEvidenceWindow { window ->
            val page = IntellijProjectViewPage(listOf(board), "repeat", "gallery-r9", emptyList())
            nativeReply("projectStoryboards", page)
            nativeReply("projectStoryboards", page)
            val failure = interact { runCatching { boards.gallery(workspace) }.exceptionOrNull() }
            assertEquals("Sarga repeated a storyboard catalogue page.", failure?.message)
            assertNull(window.contentManager.selectedContent)
        }

    fun testStoryboardProductionRejectsAReplyForAnOlderReviewedRevision() =
        withEvidenceWindow { window ->
            nativeReply("storyboard", board.copy(revision = "arrival-r10"))
            val failure =
                withReview({ error("A stale board unexpectedly requested approval: $it") }) {
                    interact {
                        runCatching {
                            boards.reviewProduction(
                                boardChoice("entrance", nativeAction),
                            )
                        }.exceptionOrNull()
                    }
                }
            assertEquals("The storyboard or selected shot changed. Open the current storyboard.", failure?.message)
            assertNull(window.contentManager.selectedContent)
        }

    fun testStageReviewSubmitsOnlyMatchingNativeInputAndOpensItsOutputLineage() =
        withEvidenceWindow { window ->
            queueStageGraph()
            val backwards =
                row(
                    input.copy(receiptId = "old-descriptor"),
                    expectedInputs + ("workflowGraphRevision" to "pipeline-r8"),
                )
            val alternate =
                row(
                    input.copy(receiptId = "wrong-slot"),
                    expectedInputs + ("workflowOutputId" to "manifest"),
                )
            val version = row(input.copy(receiptId = "wrong-version"), expectedInputs + ("formatVersion" to "2"))
            val historic =
                row(
                    input.copy(receiptId = "no-longer-current"),
                    expectedInputs + ("availability" to "superseded"),
                )
            nativeReply(
                "artefacts",
                Page(listOf(backwards, alternate, version, historic, row(input, expectedInputs)), null, "receipts"),
            ) {
                assertEquals(target, decode<ArtefactQuery>(it).target)
            }
            select("Saved input for project") { options ->
                options.single().also { assertTrue(it.contains(input.identity) && it.contains(input.uri.toString())) }
            }
            val lineage = PipelineReceiptLineage("import", "asset", output, listOf(checkNotNull(input.receiptId)))
            val evidence =
                PipelineRun(
                    graph,
                    pipeline,
                    mapOf("import" to OperationPhase.COMPLETED),
                    listOf(output),
                    emptyList(),
                    mapOf("import" to listOf(output)),
                    listOf(lineage),
                )
            nativeExchange("runPipeline") { body ->
                val request = decode<WorkflowInput<PipelineRequest>>(body)
                assertEquals("import", request.input.stageId)
                assertEquals(graph.revision, request.input.graphRevision)
                assertEquals(mapOf("project" to input), request.input.inputBindings)
                assertEquals("pipeline.stage", request.input.grant?.action)
                assertTrue(
                    requests.progress(
                        request.progressToken,
                        SargaProgress(
                            "import",
                            90,
                            listOf(output),
                            emptyList(),
                            wireJson.toJsonTree(evidence),
                            OperationPhase.RUNNING,
                            "import-op",
                        ),
                    ),
                )
                CompletableFuture.completedFuture(reply(evidence))
            }
            select("Open Pipeline Stage Receipt") { options ->
                options.single().also { assertTrue(it.contains(checkNotNull(output.receiptId))) }
            }
            val view = row(output, mapOf("availability" to "current"))
            nativeReply("artefact", view) { body -> assertEquals(output, decode<ArtefactRef>(body)) }
            withReview({ message ->
                if (message.startsWith("Run ")) {
                    assertTrue(message.contains("project · ${input.receiptId} · ${input.identity}"))
                    assertTrue(message.contains("Pipeline.sarga:19:3"))
                    assertTrue(message.contains("Output asset · ${output.format}"))
                }
                Messages.YES
            }) {
                interact {
                    creative.contextual(
                        IntellijCreativeAction.PIPELINE_STAGE,
                        pipelineChoice(stage = "import"),
                    )
                }
            }
            assertEquals(IntellijEvidenceViews.describeReceipt(view), evidenceText(window, "asset"))
            assertTrue(window.contentManager.contents.any { it.displayName == "Pipeline Evidence" })
        }

    fun testPipelineCancellationShowsTheLastPublishedStageAndKeepsItsResultReadOnly() =
        withEvidenceWindow { window ->
            queueStageGraph()
            val partial =
                PipelineRun(graph, pipeline, mapOf("project" to OperationPhase.REUSED), listOf(input), emptyList())
            nativeExchange("runPipeline") { body ->
                val request = decode<WorkflowInput<PipelineRequest>>(body)
                assertNull(request.input.stageId)
                assertEquals("pipeline.run", request.input.grant?.action)
                assertTrue(
                    requests.progress(
                        request.progressToken,
                        SargaProgress(
                            "descriptor",
                            40,
                            listOf(input),
                            emptyList(),
                            wireJson.toJsonTree(partial),
                            OperationPhase.RUNNING,
                            "descriptor-op",
                        ),
                    ),
                )
                CompletableFuture.completedFuture(
                    reply(null, listOf(issue("PIPELINE_CANCELLED", "Pipeline cancelled.")), OperationPhase.CANCELLED),
                )
            }
            val failure =
                withReview({ Messages.YES }) {
                    interact {
                        runCatching {
                            creative.contextual(
                                IntellijCreativeAction.PIPELINE_RUN,
                                pipelineChoice(),
                            )
                        }.exceptionOrNull()
                    }
                }
            assertEquals("Sarga operation cancelled.", failure?.message)
            val details = evidenceText(window, "Pipeline Evidence")
            assertTrue(details.contains("project  REUSED"))
            assertTrue(details.contains(input.identity))
        }

    fun testAStageCannotReuseThePinnedInputWhenItsSavedDigestWasReplaced() =
        withEvidenceWindow { window ->
            queueStageGraph()
            nativeReply(
                "artefacts",
                Page(listOf(row(input.copy(identity = "replacement"), expectedInputs)), null, "receipts"),
            )
            val failure =
                withReview({ prompt ->
                    assertTrue(prompt.startsWith("Open Course Assets at"))
                    Messages.YES
                }) {
                    interact {
                        runCatching {
                            creative.contextual(
                                IntellijCreativeAction.PIPELINE_STAGE,
                                pipelineChoice("import", inputs = mapOf("project" to input)),
                            )
                        }.exceptionOrNull()
                    }
                }
            assertEquals("The saved input for project changed. Review the current pipeline.", failure?.message)
            assertEquals("Import Beacon", window.contentManager.selectedContent?.displayName)
        }

    fun testStageWithoutItsExactProducerOutputAsksToBuildThatProducerFirst() =
        withEvidenceWindow { window ->
            queueStageGraph()
            nativeReply(
                "artefacts",
                Page(listOf(row(input, expectedInputs + ("stageId" to "unrelated"))), null, "receipts"),
            )
            val failure =
                withReview({ prompt ->
                    assertTrue(prompt.startsWith("Open Course Assets at"))
                    Messages.YES
                }) {
                    interact {
                        runCatching {
                            creative.contextual(IntellijCreativeAction.PIPELINE_STAGE, pipelineChoice("import"))
                        }.exceptionOrNull()
                    }
                }
            assertEquals("Run project to save a matching receipt for project.", failure?.message)
            assertTrue(evidenceText(window, "Import Beacon").contains("Pipeline outputs"))
        }

    fun testUnresolvedPipelineCannotStartAPinnedStage() =
        withEvidenceWindow { window ->
            queueStageGraph(graph.copy(resolved = false, inputRevision = null))
            val failure =
                withReview({ prompt ->
                    assertTrue(prompt.startsWith("Open Course Assets at"))
                    Messages.YES
                }) {
                    interact {
                        runCatching {
                            creative.contextual(IntellijCreativeAction.PIPELINE_STAGE, pipelineChoice("import"))
                        }.exceptionOrNull()
                    }
                }
            assertEquals("Resolve the exact stage and its declared inputs before running it.", failure?.message)
            assertTrue(evidenceText(window, "Import Beacon").startsWith("Authored graph"))
        }

    fun testApprovedPipelineDefinitionCannotOpenAChangedGraphRevision() =
        withEvidenceWindow { window ->
            queueStageGraph(graph.copy(revision = "pipeline-r10"))
            val failure =
                withReview({ Messages.YES }) {
                    interact {
                        runCatching {
                            creative.contextual(IntellijCreativeAction.PIPELINE_VIEW, pipelineChoice("import"))
                        }.exceptionOrNull()
                    }
                }
            assertEquals("The selected pipeline graph changed. Open the current graph again.", failure?.message)
            assertNull(window.contentManager.selectedContent)
        }

    fun testReceiptProjectionFollowsItsPageThenOpensOnlyTheDigestMatchingChild() =
        withEvidenceWindow { window ->
            val ref = row(output)
            val published = row(input, mapOf("availability" to "current"))
            val wrong = input.copy(identity = "replaced")
            val stale = input.copy(receiptId = "retired-input")
            inspectProjection()
            val first = projectionPage(listOf(projectionItem("first", stale)), "next")
            val second =
                projectionPage(listOf(projectionItem("mesh", input), projectionItem("same-receipt", output)), null)
            nativeReply("projectArtefact", ref.copy(projection = first)) { body ->
                assertEquals(ArtefactProjectionQuery(output, "nativeInventory"), decode<ArtefactProjectionQuery>(body))
            }
            select("SDK Projection") { options -> options.single().also { assertEquals("Next page", it) } }
            nativeReply("projectArtefact", ref.copy(projection = second)) { body ->
                assertEquals("next", decode<ArtefactProjectionQuery>(body).cursor)
            }
            select("SDK Projection") { options -> options.single().also { assertEquals("Open mesh", it) } }
            nativeReply("artefact", published) { body -> assertEquals(input, decode<ArtefactRef>(body)) }
            interact { projection.open(ref, listOf(wrong, output, input)) }
            assertEquals(IntellijEvidenceViews.describeReceipt(published), evidenceText(window, "Open mesh"))
        }

    fun testProjectionWithoutAStructuredPageShowsTheExactRetainedReceiptDetails() =
        withEvidenceWindow { window ->
            val receipt = row(output, mapOf("nativeKind" to "Unreal mesh"))
            inspectProjection()
            nativeReply("projectArtefact", receipt)
            interact { projection.open(receipt, emptyList()) }
            assertTrue(evidenceText(window, "Native inventory").contains("nativeKind  Unreal mesh"))
        }

    fun testProjectionCannotFallBackToDifferentContentWhenALaterPageIsMissing() =
        withEvidenceWindow { window ->
            val receipt = row(output)
            inspectProjection()
            nativeReply("projectArtefact", receipt.copy(projection = projectionPage(emptyList(), "next")))
            select("SDK Projection") { options -> options.single() }
            nativeReply("projectArtefact", receipt)
            val failure = interact { runCatching { projection.open(receipt, emptyList()) }.exceptionOrNull() }
            assertEquals("The saved projection changed. Open Results again.", failure?.message)
            assertTrue(evidenceText(window, "Native inventory").contains("next"))
        }

    fun testRepeatingTheProjectionCursorCannotReopenAnUnrelatedReceipt() =
        withEvidenceWindow { window ->
            val receipt = row(output)
            val page = receipt.copy(projection = projectionPage(emptyList(), "next"))
            inspectProjection()
            nativeReply("projectArtefact", page)
            nativeReply("projectArtefact", page)
            repeat(2) { select("SDK Projection") { options -> options.single() } }
            val failure = interact { runCatching { projection.open(receipt, emptyList()) }.exceptionOrNull() }
            assertEquals("Sarga repeated a projection page. Open Results again.", failure?.message)
            assertEquals(wireJson.toJson(page.projection), evidenceText(window, "Native inventory"))
        }

    fun testProjectionRejectsUnsupportedSchemaBeforeOpeningItsChildren() =
        withEvidenceWindow { window ->
            val receipt = row(output)
            inspectProjection()
            nativeReply(
                "projectArtefact",
                receipt.copy(
                    projection = projectionPage(listOf(projectionItem("mesh", input)), null).copy(version = 2),
                ),
            )
            val failure = interact { runCatching { projection.open(receipt, listOf(input)) }.exceptionOrNull() }
            assertEquals("The saved projection changed. Open Results again.", failure?.message)
            assertNull(window.contentManager.selectedContent)
        }

    fun testPipelineFromAnEarlierSdkKeepsNativeSlotsWhenOptionalParametersAndExportsAreAbsent() =
        withEvidenceWindow { window ->
            val stage = graph.nodes.last()
            val oldStage = stage.copy(sdkStage = checkNotNull(stage.sdkStage).copy(location = null))
            val earlier =
                wireJson
                    .toJsonTree(
                        graph.copy(
                            nodes = listOf(graph.nodes.first(), oldStage),
                            handoffs = graph.handoffs.map { it.copy(contract = null) },
                        ),
                    ).asJsonObject
                    .apply {
                        remove("exports")
                        getAsJsonArray("nodes").forEach { it.asJsonObject.remove("parameterTypes") }
                    }
            nativeReply("pipelineGraph", earlier) {
                val sent = decode<PipelineRequest>(it)
                assertEquals(pipeline, sent.pipeline)
                assertEquals(graph.revision, sent.graphRevision)
            }
            withReview({ Messages.YES }) {
                interact { creative.contextual(IntellijCreativeAction.PIPELINE_VIEW, pipelineChoice("import")) }
            }
            val shown = evidenceText(window, stage.label)
            assertTrue(shown.contains("Selected stage · import · Import Beacon"))
            assertTrue(shown.contains(input.format))
            assertTrue(shown.contains(output.format))
            assertFalse(shown.contains("Pipeline outputs"))
            assertFalse(shown.contains("Parameter package"))
        }

    fun testUnversionedPipelineInputUsesOnlyAnUnversionedReceiptFromTheExactProducer() =
        withEvidenceWindow {
            val node = graph.nodes.last()
            val stage = checkNotNull(node.sdkStage)
            val generic = node.copy(sdkStage = stage.copy(inputs = stage.inputs.map { it.copy(version = null) }))
            val unversioned = graph.copy(nodes = listOf(graph.nodes.first(), generic))
            queueStageGraph(unversioned)
            val incompatible = row(input.copy(identity = "new-input"), expectedInputs)
            val expected = row(input, expectedInputs - "formatVersion")
            nativeReply("artefacts", Page(listOf(incompatible, expected), null, "saved-r9"))
            select("Saved input for project") { labels ->
                assertEquals(listOf("${input.format} · ${input.identity} · ${input.uri}"), labels)
                labels.single()
            }
            withReview({ note ->
                if (note.startsWith("Run ")) {
                    assertTrue(note.contains("project · ${input.receiptId} · ${input.identity}"))
                    Messages.NO
                } else {
                    Messages.YES
                }
            }) { interact { creative.contextual(IntellijCreativeAction.PIPELINE_STAGE, pipelineChoice("import")) } }
        }

    fun testEmptyPipelineResultDoesNotReplaceTheInspectedGraphWithAnEmptyEvidenceTab() =
        withEvidenceWindow { window ->
            queueStageGraph()
            val empty = PipelineRun(graph, pipeline, emptyMap(), emptyList(), emptyList())
            nativeReply("runPipeline", empty) {
                val request = decode<WorkflowInput<PipelineRequest>>(it).input
                assertNull(request.stageId)
                assertEquals("pipeline.run", request.grant?.action)
            }
            withReview({ Messages.YES }) {
                interact { creative.contextual(IntellijCreativeAction.PIPELINE_RUN, pipelineChoice()) }
            }
            assertTrue(evidenceText(window, registration.name).contains(graph.revision))
            assertTrue(window.contentManager.contents.none { it.displayName == "Pipeline Evidence" })
        }

    fun testPipelineResultWithOnlyDiagnosticStillDisplaysTheResultsAndExactGraphOwner() =
        withEvidenceWindow { window ->
            queueStageGraph()
            val issue =
                Diagnostic("COOK_SKIPPED", "warning", "Course did not produce an updated asset.", null, null, null)
            nativeReply("runPipeline", PipelineRun(graph, pipeline, emptyMap(), emptyList(), listOf(issue)))
            withReview({ Messages.YES }) {
                interact { creative.contextual(IntellijCreativeAction.PIPELINE_RUN, pipelineChoice()) }
            }
            val facts = evidenceText(window, "Pipeline Evidence")
            assertTrue(facts.contains(issue.message))
            assertTrue(facts.contains(pipeline.identity))
        }

    fun testPipelineResultWithOnlySavedEvidenceKeepsDifferentUnreceiptedOutputUris() =
        withEvidenceWindow { window ->
            queueStageGraph()
            val transient = input.copy(receiptId = null, identity = "unretained-input")
            val another = output.copy(receiptId = null, identity = "unretained-output")
            val result = PipelineRun(graph, pipeline, emptyMap(), listOf(transient, another, transient), emptyList())
            nativeReply("runPipeline", result)
            withReview({ Messages.YES }) {
                interact { creative.contextual(IntellijCreativeAction.PIPELINE_RUN, pipelineChoice()) }
            }
            val shown = evidenceText(window, "Pipeline Evidence")
            assertEquals(1, shown.lines().count { it.endsWith(" · ${transient.uri}") })
            assertEquals(1, shown.lines().count { it.endsWith(" · ${another.uri}") })
        }

    fun testPipelineResultWithoutOptionalStageReceiptsOrLineageKeepsTheReportedState() =
        withEvidenceWindow { window ->
            queueStageGraph()
            val result =
                PipelineRun(graph, pipeline, mapOf("project" to OperationPhase.REUSED), emptyList(), emptyList())
            val earlier =
                wireJson.toJsonTree(result).asJsonObject.apply {
                    remove("receiptLineage")
                    remove("stageReceipts")
                }
            nativeReply("runPipeline", earlier)
            withReview({ Messages.YES }) {
                interact { creative.contextual(IntellijCreativeAction.PIPELINE_RUN, pipelineChoice()) }
            }
            val shown = evidenceText(window, "Pipeline Evidence")
            assertTrue(shown.contains("project"))
            assertTrue(shown.contains("REUSED"))
        }

    fun testFailedPipelineWithNoSnapshotKeepsTheCurrentGraphAndPreservesTheSdkReason() =
        withEvidenceWindow { window ->
            queueStageGraph()
            val failure = Diagnostic("COURSE_GRAPH_FAILED", "error", "Review the pipeline input.", null, null, null)
            nativeReject("runPipeline", failure)
            val actual =
                withReview({ Messages.YES }) {
                    interact {
                        runCatching { creative.contextual(IntellijCreativeAction.PIPELINE_RUN, pipelineChoice()) }
                            .exceptionOrNull()
                            ?.message
                    }
                }
            assertEquals(failure.description(), actual)
            assertTrue(evidenceText(window, registration.name).contains(graph.revision))
            assertTrue(window.contentManager.contents.none { it.displayName == "Pipeline Evidence" })
        }

    fun testLastPipelineReceiptsWithoutAnOlderProgressSnapshotKeepStageAndDependencyIdentity() =
        withEvidenceWindow { window ->
            queueStageGraph()
            val cook =
                output.copy(
                    uri = workspace.root.resolve("products/Course.app"),
                    receiptId = "beacon-cook",
                    identity = "cooked-course",
                )
            val lineage =
                listOf(
                    PipelineReceiptLineage("import", "asset", output, listOf(checkNotNull(input.receiptId))),
                    PipelineReceiptLineage("cook", "package", cook, listOf(checkNotNull(output.receiptId))),
                )
            val final =
                PipelineRun(
                    graph,
                    pipeline,
                    mapOf("cook" to OperationPhase.COMPLETED),
                    emptyList(),
                    emptyList(),
                    mapOf("import" to listOf(output), "cook" to listOf(cook, output)),
                    lineage,
                )
            nativeExchange("runPipeline") { body ->
                val request = decode<WorkflowInput<PipelineRequest>>(body)
                assertEquals(registration, request.input.registration)
                assertTrue(
                    requests.progress(
                        request.progressToken,
                        SargaProgress("cook", 95, listOf(cook), emptyList(), null, OperationPhase.RUNNING, "cook-op"),
                    ),
                )
                CompletableFuture.completedFuture(reply(final))
            }
            select("Open Pipeline Stage Receipt", DialogWrapper.CANCEL_EXIT_CODE) { labels ->
                assertEquals(
                    lineage.map {
                        "${it.stageId} · ${it.outputId} · ${it.receipt.receiptId} · ${it.receipt.identity}"
                    },
                    labels,
                )
                labels.last()
            }
            withReview(
                { Messages.YES },
            ) { interact { creative.contextual(IntellijCreativeAction.PIPELINE_RUN, pipelineChoice()) } }
            val shown = evidenceText(window, "Pipeline Evidence")
            val count = shown.lines().count { it.endsWith(" · ${output.uri}") }
            assertEquals(1, count)
            assertTrue(shown.contains("cook · package · ${cook.receiptId}"))
            assertTrue(shown.contains("Input receipt · ${output.receiptId}"))
        }

    fun testPipelineProgressStagesKeepTheirLastWarningsWhenTheSdkRejectsTheOperation() =
        withEvidenceWindow { window ->
            queueStageGraph()
            val warning = issue("INPUT_FROM_BUILD", "Reused the retained mesh.")
            val partial = PipelineRun(graph, pipeline, emptyMap(), emptyList(), listOf(warning))
            val failure = issue("COOK_FAILED", "Review the output configuration.")
            nativeExchange("runPipeline") { body ->
                val request = decode<WorkflowInput<PipelineRequest>>(body)
                assertTrue(
                    requests.progress(
                        request.progressToken,
                        SargaProgress(
                            "cook",
                            null,
                            emptyList(),
                            emptyList(),
                            wireJson.toJsonTree(partial),
                            OperationPhase.RUNNING,
                            "cook-op",
                        ),
                    ),
                )
                CompletableFuture.completedFuture(reply(null, listOf(failure), OperationPhase.FAILED))
            }
            val failed =
                withReview({ Messages.YES }) {
                    interact {
                        runCatching {
                            creative.contextual(
                                IntellijCreativeAction.PIPELINE_RUN,
                                pipelineChoice(),
                            )
                        }.exceptionOrNull()
                    }
                }
            assertEquals(failure.description(), failed?.message)
            assertTrue(evidenceText(window, "Pipeline Evidence").contains(warning.message))
        }

    fun testPlanAndJvmProjectionChoicesReflectEachPublishedReceiptFormat() =
        withEvidenceWindow { window ->
            val known =
                listOf(
                    "compiled-plan" to listOf("Plan declarations"),
                    "sarga-plan" to listOf("Plan declarations"),
                    "sarga-plan-archive" to listOf("Plan declarations", "Public JVM API"),
                    "jvm-class-archive" to listOf("Public JVM API"),
                    "unreal.game.archive" to emptyList(),
                )
            val base = listOf("Native inventory", "Preview capabilities")
            val previous = window.contentManager.selectedContent
            for ((format, extras) in known) {
                val receipt = row(output.copy(format = format))
                select("Inspect Saved SDK Receipt", DialogWrapper.CANCEL_EXIT_CODE) { labels ->
                    assertEquals(extras + base, labels)
                    labels.last()
                }
                interact { projection.open(receipt, emptyList()) }
                assertSame(previous, window.contentManager.selectedContent)
            }
        }

    fun testPackageProjectionReopensOnlyTheExactChosenRelatedOutput() =
        withEvidenceWindow { window ->
            val member = input.copy(uri = workspace.root.resolve("products/Course.app/"))
            val packageRow = row(output.copy(format = "sarga-plan-archive")).copy(entries = listOf(input, member))
            select("Inspect Saved SDK Receipt") { labels ->
                assertEquals(
                    listOf(
                        "Plan declarations",
                        "Public JVM API",
                        "Open related package output",
                        "Native inventory",
                        "Preview capabilities",
                    ),
                    labels,
                )
                labels[2]
            }
            select("Related Package Output") { labels ->
                assertEquals(2, labels.size)
                labels.single { it.contains("Course.app") }
            }
            val contents = row(member, expectedInputs)
            nativeReply("artefact", contents) { assertEquals(member, decode<ArtefactRef>(it)) }
            interact { projection.open(packageRow, listOf(input, member)) }
            assertEquals(IntellijEvidenceViews.describeReceipt(contents), evidenceText(window, member.format))
        }

    fun testClosingRelatedPackageOutputSelectionDoesNotOpenAnyAssetOrProject() =
        withEvidenceWindow { window ->
            val packageRow = row(output).copy(entries = listOf(input))
            select("Inspect Saved SDK Receipt") { labels -> labels.single { it == "Open related package output" } }
            select("Related Package Output", DialogWrapper.CANCEL_EXIT_CODE) { labels -> labels.single() }
            val previous = window.contentManager.selectedContent
            interact { projection.open(packageRow, listOf(input)) }
            assertSame(previous, window.contentManager.selectedContent)
        }

    fun testSelectedLinkedAssetCanReviewOnlyTheExactReimportStageAndKeepsTheProducerReceipt() =
        withEvidenceWindow { window ->
            val linked = linkedAsset()
            val runGraph = assetGraph(linked)
            selectLinkedAsset(linked)
            linkedGraph(runGraph)
            select("Unreal Asset Stage") { choices ->
                assertEquals(listOf("Reimport · Replace Beacon"), choices)
                choices.single()
            }
            nativeReply(
                "artefacts",
                Page(
                    listOf(
                        row(linked.asset, linked.metadata),
                        row(linked.asset.copy(identity = "superseded", receiptId = "older-beacon"), linked.metadata),
                    ),
                    null,
                    "inventory-r9",
                ),
            ) {
                assertEquals(ArtefactQuery(target, null, null, null), decode<ArtefactQuery>(it))
            }
            val reviews = mutableListOf<String>()
            withReview({ note ->
                reviews += note
                if (note.startsWith("Run ")) Messages.NO else Messages.YES
            }) { browseLinked() }
            assertEquals(3, reviews.size)
            val operation = reviews.last()
            assertTrue(operation.contains("Run Reimport · Replace Beacon at ${runGraph.revision}?"))
            assertTrue(operation.contains("prior · ${linked.asset.receiptId} · ${linked.asset.identity}"))
            assertTrue(evidenceText(window, "Sarga Asset").contains(linked.asset.identity))
        }

    fun testAssetConversionCannotReplaceARecordedAssetWithAnOutputFromAnOlderPipelineGraph() =
        withEvidenceWindow { window ->
            val linked = linkedAsset()
            val valid = assetGraph(linked)
            val alternatives =
                listOf(
                    valid.copy(revision = "pipeline-r8"),
                    valid.copy(inputRevision = null),
                    valid.copy(nodes = emptyList()),
                    valid.copy(
                        nodes =
                            valid.nodes.map { node ->
                                node.copy(
                                    sdkStage =
                                        node.sdkStage?.let { stage ->
                                            stage.copy(inputs = stage.inputs.map { slot -> slot.copy(version = 3) })
                                        },
                                )
                            },
                    ),
                )
            for (current in alternatives) {
                selectLinkedAsset(linked)
                linkedGraph(current)
                val failure = linkedResult()
                assertEquals("The selected receipt has no current Unreal import or reimport stage.", failure)
                assertTrue(evidenceText(window, "Sarga Asset").contains(linked.asset.identity))
            }
        }

    fun testReimportWithStaleInputDigestNeverFallsBackToAnotherReceiptForTheSameOutput() =
        withEvidenceWindow {
            val linked = linkedAsset()
            val available = row(linked.asset.copy(identity = "replacement"), linked.metadata)
            selectLinkedAsset(linked)
            linkedGraph(assetGraph(linked))
            select("Unreal Asset Stage") { it.single() }
            nativeReply("artefacts", Page(listOf(available), null, "inventory-r9"))
            val failure = linkedResult()
            assertEquals("The saved input for prior changed. Review the current pipeline.", failure)
        }

    fun testLinkedAssetCanDismissTheStageWithoutChoosingItsInputsOrRequestingOperations() =
        withEvidenceWindow { window ->
            val linked = linkedAsset()
            selectLinkedAsset(linked)
            linkedGraph(assetGraph(linked))
            select("Unreal Asset Stage", DialogWrapper.CANCEL_EXIT_CODE) { it.single() }
            withReview({ Messages.YES }) { browseLinked() }
            assertTrue(evidenceText(window, "Sarga Asset").contains(linked.asset.identity))
        }

    fun testLinkedAssetMetadataKeepsTheReadOnlySummaryWhenTheRegistrationIsNoLongerOffered() =
        withEvidenceWindow { window ->
            val linked = linkedAsset()
            for (offered in listOf(
                emptyList(),
                listOf(registration.copy(id = "different-pipeline")),
                listOf(registration.copy(ref = null)),
                listOf(registration, registration.copy(revision = "another-revision")),
            )) {
                selectLinkedAsset(linked)
                nativeReply("pipelines", Page(offered, null, "catalogue-r9"))
                assertEquals("The current SDK cannot find the asset’s declared pipeline.", linkedResult())
                assertTrue(evidenceText(window, "Sarga Asset").contains(linked.asset.identity))
            }
        }

    private fun linkedResult(): String? {
        val restore = TestDialogManager.setTestInputDialog { "Beacon" }
        return try {
            withReview({ Messages.YES }) {
                interact { runCatching { creative.asset(null, convert = true) }.exceptionOrNull()?.message }
            }
        } finally {
            TestDialogManager.setTestInputDialog(restore)
        }
    }

    private fun browseLinked() {
        val restore = TestDialogManager.setTestInputDialog { "Beacon" }
        try {
            interact { creative.asset(null, convert = true) }
        } finally {
            TestDialogManager.setTestInputDialog(restore)
        }
    }

    private fun linkedAsset() =
        AssetView(
            output,
            emptyList(),
            emptyList(),
            emptyList(),
            emptyList(),
            emptyList(),
            metadata =
                mapOf(
                    "name" to "Beacon",
                    "availability" to "current",
                    "pipelineRef" to registration.id,
                    "workflowGraphRevision" to graph.revision,
                    "stageId" to "import",
                    "workflowOutputId" to "asset",
                    "formatVersion" to "1",
                ),
        )

    private fun assetGraph(linked: AssetView): PipelineGraph {
        val original = checkNotNull(graph.nodes.last().sdkStage)
        val slot = PipelineSlot("prior", linked.asset.format, 1, "single", PipelineProducer("stage", "import", "asset"))
        val stage =
            graph.nodes.last().copy(
                id = "reimport",
                label = "Replace Beacon",
                sdkStage = original.copy(operation = "sarga.unreal.asset-reimport", inputs = listOf(slot)),
            )
        return graph.copy(nodes = graph.nodes + stage)
    }

    private fun selectLinkedAsset(linked: AssetView) {
        val capability = CapabilitySet(emptySet(), emptyMap(), "registered")
        val model = TargetModel(target, listOf(workspace.root), emptyList(), emptyList(), emptyList(), capability)
        nativeRead("openProject", ProjectSnapshot(workspace, target.dialect, listOf(model), target, emptyList()))
        nativeReply("assets", Page(listOf(linked), null, "catalogue-r9")) {
            assertEquals(AssetQuery(target, "Beacon", null, null, null), decode<AssetQuery>(it))
        }
        select("Sarga Asset") { labels ->
            assertEquals(listOf("Beacon · current · ${linked.asset.uri}"), labels)
            labels.single()
        }
        nativeReply("asset", linked) { assertEquals(linked.asset, decode<ArtefactRef>(it)) }
    }

    private fun linkedGraph(value: PipelineGraph) {
        nativeReply("pipelines", Page(listOf(registration), null, "catalogue-r9")) {
            val request = it.asJsonObject
            assertEquals(target, decode<TargetRef>(request.get("target")))
            assertEquals(registration.id, request.get("term").asString)
        }
        queueStageGraph(value)
    }

    private fun queueStageGraph(returned: PipelineGraph = graph) {
        nativeReply("pipelineGraph", returned) { payload ->
            val request = decode<PipelineRequest>(payload)
            assertEquals(pipeline, request.pipeline)
            assertEquals(registration, request.registration)
            assertEquals("pipeline.inspect", request.grant?.action)
        }
    }

    private fun pipelineChoice(
        stage: String? = null,
        inputs: Map<String, ArtefactRef> = emptyMap(),
    ): IntellijActionCandidate {
        val request =
            PipelineRequest(target, pipeline, stage, emptyList(), null, null, registration, graph.revision, inputs)
        val workflow =
            IntellijWorkflowChoice(
                request,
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
            )
        return IntellijActionCandidate(
            "Course Assets",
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
            workflow,
            null,
        )
    }

    private fun selectProduction(
        current: StoryboardView,
        selected: StoryboardAction,
    ) {
        nativeReply("storyboard", current) { body -> assertEquals(boardRef, decode<ArtefactRef>(body)) }
        nativeReply("storyboardActions", listOf(selected)) { body ->
            assertEquals(StoryboardActionQuery(boardRef, selected.shotId), decode<StoryboardActionQuery>(body))
        }
        select("SDK Storyboard Action") { options ->
            options.single().also {
                assertEquals(
                    "${selected.id} · ${selected.profile} · ${selected.producingTarget}",
                    it,
                )
            }
        }
    }

    private fun boardChoice(
        id: String,
        action: StoryboardAction,
    ) = IntellijEvidenceChoice(boardRef, id, action, null, null, null, null, null, null, null)

    private fun projectionPage(
        items: List<ArtefactProjectionItem>,
        next: String?,
    ) = ArtefactProjection("nativeInventory", 1, "inventory-r9", items, next)

    private fun projectionItem(
        id: String,
        child: ArtefactRef,
    ) = ArtefactProjectionItem(
        id,
        "native",
        "recorded",
        emptyList(),
        digest = child.identity,
        relatedReceiptId = child.receiptId,
    )

    private fun inspectProjection() =
        select("Inspect Saved SDK Receipt") {
            it.single { command ->
                command ==
                    "Native inventory"
            }
        }

    private fun ref(
        id: String,
        format: String,
    ) = ArtefactRef(workspace.root.resolve("receipts/$id"), format, "$id-digest", target, "course", null, id)

    private fun row(
        ref: ArtefactRef,
        metadata: Map<String, String> = emptyMap(),
    ) = ArtefactView(ref, metadata, emptyList(), emptyList(), null, false, emptyList())

    private fun issue(
        id: String,
        detail: String,
    ) = Diagnostic(id, "error", detail, null, null, null)

    private fun shot(id: String) =
        StoryboardShot(
            id,
            id.replaceFirstChar(Char::uppercase),
            0,
            null,
            null,
            emptyList(),
            emptyList(),
            emptyList(),
            null,
        )

    private fun tree(window: ToolWindow): Tree =
        checkNotNull(
            UIUtil.findComponentOfType(checkNotNull(window.contentManager.selectedContent).component, Tree::class.java),
        )

    private fun root(window: ToolWindow) = tree(window).model.root as DefaultMutableTreeNode

    private fun selectedStoryboard(window: ToolWindow) =
        (tree(window).lastSelectedPathComponent as DefaultMutableTreeNode).userObject as IntellijStoryboardItem

    private fun resultRefs(window: ToolWindow): List<ArtefactRef> =
        root(window).depthFirstEnumeration().toList().mapNotNull {
            ((it as DefaultMutableTreeNode).userObject as? IntellijResultRow)?.artefact?.ref
        }
}
