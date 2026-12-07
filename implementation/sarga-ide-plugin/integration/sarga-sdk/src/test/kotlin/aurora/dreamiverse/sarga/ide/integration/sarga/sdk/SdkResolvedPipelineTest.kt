package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineEntry
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineRun
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.ObjectNode
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertInstanceOf
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import java.nio.file.Files
import java.nio.file.Path

@EnabledOnOs(OS.LINUX, OS.MAC)
class SdkResolvedPipelineTest {
    @TempDir
    lateinit var root: Path

    private lateinit var replay: SdkRequestReplay
    private lateinit var resolved: SdkResolvedPipeline
    private lateinit var request: PipelineRequest
    private lateinit var page: ObjectNode

    @BeforeEach
    fun loadTheReviewedBlenderGraph() {
        replay = SdkRequestReplay(root, "main")
        resolved = SdkResolvedPipeline(replay.channel)
        page = sdkPipelineFixture("blender-graph.json") as ObjectNode
        page.set<JsonNode>("scope", sdkIdeJson.valueToTree(replay.requests.exportScope.second))
        val pipeline = sdkIdeText(page, "pipelineRef")
        val authored =
            replay.scope.root
                .resolve("workflows/review-frame.yaml")
                .toUri()
        val target = replay.target
        val ref = ArtefactRef(authored, "sarga-pipeline", "review-frame", target, null, null)
        val registration = PipelineEntry(pipeline, "Review frame", "1", "sarga.run.json", true, ref, "graph")
        request = PipelineRequest(target, ref, null, emptyList(), null, null, registration)
    }

    @AfterEach
    fun closeWorkspaceBinding() = replay.close()

    @Test
    fun stitchesTheReviewedBlenderStagesAndHandoffsAcrossPages() {
        val first = page.deepCopy().put("nextCursor", "stages-two")
        val second = page.deepCopy()
        val stages = page.items("stages").toList()
        first.putArray("stages").addAll(stages.take(2))
        first.putArray("edges")
        first.putArray("exports")
        second.putArray("stages").addAll(stages.drop(2))
        replay.respond(GRAPH, first)
        replay.respond(GRAPH, second)
        val graph = (resolved.graph(replay.requests, request) as Result.Success).value
        assertTrue(graph.resolved)
        assertEquals(stages.map { sdkIdeText(it, "stageId") }, graph.nodes.map { it.id })
        assertEquals(
            setOf("build-camera/materialize", "capture-scene-settings/materialize"),
            graph.dependencies.getValue("build-scene/materialize").toSet(),
        )
        assertEquals(3, graph.handoffs.size)
        assertEquals("review-frames", graph.exports.single().id)
        assertEquals(
            "render-review/render",
            graph.exports
                .single()
                .producer.identity,
        )
        assertEquals(sdkIdeText(page, "inputRevision"), graph.inputRevision)
        assertEquals(":review-frame", sdkIdeText(replay.payload(0), "pipelineRef"))
        assertNull(graph.profile)
        assertFalse(replay.payload(0).has("profileId"))
        assertFalse(replay.payload(0).has("cursor"))
        assertEquals("stages-two", sdkIdeText(replay.payload(1), "cursor"))
    }

    @Test
    fun keepsTheExplicitRenderProfileReturnedByTheSameSdkGraph() {
        val recorded = sdkPipelineFixture("blender-profile.json") as ObjectNode
        recorded.set<JsonNode>("scope", sdkIdeJson.valueToTree(replay.requests.exportScope.second))
        val selected = request.copy(profile = "sarga.blender.render-tool")
        replay.respond(GRAPH, recorded)

        val result = (resolved.graph(replay.requests, selected) as Result.Success).value

        assertEquals(selected.profile, result.profile)
        assertEquals(selected.profile, sdkIdeText(replay.payload(0), "profileId"))
    }

    @Test
    fun refusesTheDefaultBlenderGraphWhenAnExplicitProfileWasSelected() {
        val selected = request.copy(profile = "sarga.blender.render-tool")
        replay.respond(GRAPH, page)

        val failure = assertThrows(IllegalArgumentException::class.java) { resolved.graph(replay.requests, selected) }

        assertEquals("Sarga resolved a different pipeline profile.", failure.message)
        assertEquals(selected.profile, sdkIdeText(replay.payload(0), "profileId"))
    }

    @ParameterizedTest
    @CsvSource(
        "graph revision,pipeline.graph-changed",
        "source revision,pipeline.graph-changed",
        "unreviewed stage,pipeline.stage",
        "missing input,pipeline.inputs",
        "foreign input,pipeline.input-target",
        "unregistered input,pipeline.input-receipt",
        "unavailable receipt,ARTEFACT_RECEIPT_MISSING",
    )
    fun refusesToRunAChangedBlenderGraphOrUnverifiedStageInput(
        change: String,
        diagnostic: String,
    ) {
        replay.respond(GRAPH, reviewedRunPage())
        val reviewed = request.copy(graphRevision = sdkIdeText(page, "graphRevision"))
        val render = reviewed.copy(stageId = "render-review/render")
        val input = request.pipeline.copy(format = "sarga.blender.native-asset-bundle", receiptId = "retained-scene")
        val selected =
            when (change) {
                "graph revision" -> {
                    reviewed.copy(graphRevision = "old-graph")
                }

                "source revision" -> {
                    reviewed
                }

                "unreviewed stage" -> {
                    reviewed.copy(stageId = "unreviewed")
                }

                "missing input" -> {
                    render
                }

                "foreign input" -> {
                    render.copy(inputBindings = mapOf("native-dependencies[0]" to input.copy(target = null)))
                }

                "unregistered input" -> {
                    render.copy(inputBindings = mapOf("native-dependencies[0]" to input.copy(receiptId = null)))
                }

                else -> {
                    replay.fail("receipts.open", diagnostic)
                    render.copy(inputBindings = mapOf("native-dependencies[0]" to input))
                }
            }

        assertEquals(diagnostic, runFailure(selected) { change != "source revision" })
        assertEquals(if (change == "unavailable receipt") 2L else 1L, replay.requestCount())
    }

    @Test
    fun cancelsReviewBeforeSubmittingAStageToTheSdk() {
        replay.respond(GRAPH, reviewedRunPage())
        val revision = sdkIdeText(page, "graphRevision")
        val selected = request.copy(stageId = "build-camera/materialize", graphRevision = revision)
        val operation =
            replay.pauseReply(0).use {
                SdkOperation<PipelineRun>("pipeline") {
                    resolved.run(replay.scope, selected, this) { true }
                }.also { running ->
                    replay.awaitRequest(0)
                    assertTrue(running.cancel() is Result.Success)
                }
            }

        val terminal = operation.events().use { it.toList().last() }
        assertEquals(OperationPhase.CANCELLED, terminal.phase)
        assertEquals(SDK_CANCELLED_CODE, (terminal.terminal as Result.Failure).diagnostics.single().code)
        assertTrue(terminal.outputs.isEmpty())
        assertEquals(1L, replay.requestCount())
    }

    @Test
    fun observesTheAdmittedGraphAndPublishesItsRecordedStageReceipts() {
        replay.respond(GRAPH, reviewedRunPage())
        val rows = sdkPipelineFixture("blender-observe.json").toList()
        val id = sdkIdeText(rows.last(), "operationId")
        val revision = sdkIdeText(page, "graphRevision")
        val admission = sdkIdeJson.createObjectNode().put("status", "accepted").put("operationId", id)
        admission
            .putObject("result")
            .put("operationId", id)
            .put("admittedRevision", revision)
            .put("hostGeneration", "recorded-pipeline-owner")
        replay.records("pipeline.start", listOf(admission), 0)
        replay.records("operation.observe", rows, 0)

        val selected = request.copy(graphRevision = revision)
        val operation =
            SdkOperation<PipelineRun>("pipeline") {
                resolved.run(replay.scope, selected, this) { true }
            }
        val terminal = operation.events().use { it.toList().last() }
        val run = assertInstanceOf<Result.Success<PipelineRun>>(terminal.terminal).value
        val ids = rows.last().strings("receiptIds")
        assertEquals(OperationPhase.COMPLETED, terminal.phase)
        assertEquals(ids.toSet(), run.evidence.map { it.receiptId }.toSet())
        assertEquals(run.evidence, terminal.outputs)
        assertEquals(revision, run.graph?.revision)
        assertTrue(replay.payload(1).required("inputBindings").isEmpty)
        assertFalse(replay.payload(1).has("stageId"))
        assertEquals(id, sdkIdeText(replay.payload(2).required("operation"), "operationId"))
    }

    @ParameterizedTest
    @CsvSource(
        "exact,PIPELINE_PROFILE_UNAVAILABLE",
        "format,pipeline.input-producer",
        "format version,pipeline.input-producer",
        "stage,pipeline.input-producer",
        "graph,pipeline.input-producer",
        "pipeline,pipeline.input-producer",
        "output,pipeline.input-producer",
        "replaced,artefact.modified",
        "removed,artefact.removed",
    )
    fun requiresTheSavedSceneFromTheReviewedProducerBeforeAdmittingTheRender(
        change: String,
        diagnostic: String,
    ) {
        replay.respond(GRAPH, reviewedRunPage())
        val revision = sdkIdeText(page, "graphRevision")
        val completed = sdkPipelineFixture("blender-observe.json").last().required("result")
        val scene = completed.items("stages").single { sdkIdeText(it, "stageId") == "build-scene/materialize" }
        val receipt = scene.items("receipts").single().deepCopy<ObjectNode>()
        val workflow = receipt.required("workflow") as ObjectNode
        val local = Files.createDirectory(replay.scope.root.resolve("saved-scene"))
        receipt.put("uri", local.toUri().toASCIIString())
        when (change) {
            "format" -> receipt.put("format", "sarga.blender.rendered-frame-files")
            "format version" -> receipt.put("formatVersion", 2)
            "stage" -> receipt.put("stageId", "build-camera/materialize")
            "graph" -> workflow.put("graphRevision", "previous-graph")
            "pipeline" -> workflow.put("pipelineRef", ":different-pipeline")
            "output" -> workflow.put("outputId", "different-output")
        }
        val availability = if (change == "replaced" || change == "removed") change else "current"
        val result =
            sdkIdeJson
                .createObjectNode()
                .put("availability", availability)
                .put("contentUri", local.toUri().toASCIIString())
                .set<ObjectNode>("receipt", receipt)
        val saved = SdkReceiptRecord(receipt, replay.scope, availability).summary(replay.target, emptyList()).ref
        replay.respond("receipts.open", result)
        if (change == "exact") replay.fail("pipeline.start", diagnostic)
        val selection =
            request.copy(
                stageId = "render-review/render",
                graphRevision = revision,
                inputBindings = mapOf("native-dependencies[0]" to saved),
            )

        assertEquals(diagnostic, runFailure(selection) { true })
        assertEquals(saved.receiptId, sdkIdeText(replay.payload(1), "receiptId"))
        assertEquals(saved.identity, sdkIdeText(replay.payload(1), "expectedDigest"))
        if (change == "exact") {
            val admitted = replay.payload(2)
            assertEquals(saved.receiptId, sdkIdeText(admitted.required("inputBindings"), "native-dependencies[0]"))
            assertEquals("render-review/render", sdkIdeText(admitted, "stageId"))
            assertEquals(3L, replay.requestCount())
        } else {
            assertEquals(2L, replay.requestCount())
        }
    }

    @Test
    fun presentsOnlyTheReviewedCameraStageWhenNativeAdmissionIsRefused() {
        replay.respond(GRAPH, reviewedRunPage())
        replay.fail("pipeline.start", "PIPELINE_PROFILE_UNAVAILABLE")
        val revision = sdkIdeText(page, "graphRevision")
        val selected = request.copy(stageId = "build-camera/materialize", graphRevision = revision)

        assertEquals("PIPELINE_PROFILE_UNAVAILABLE", runFailure(selected) { true })
        val sent = replay.payload(1)
        assertEquals(":review-frame", sdkIdeText(sent, "pipelineRef"))
        assertEquals("build-camera/materialize", sdkIdeText(sent, "stageId"))
        assertEquals(revision, sdkIdeText(sent.required("review"), "planRevision"))
        assertTrue(sent.required("inputBindings").isEmpty)
    }

    @Test
    fun keepsTheNativeDiagnosticWhenTheReviewedGraphCannotBeResolvedAgain() {
        reviewedRunPage()
        replay.fail(GRAPH, "PIPELINE_GRAPH_CHANGED")
        val selected = request.copy(graphRevision = sdkIdeText(page, "graphRevision"))

        assertEquals("PIPELINE_GRAPH_CHANGED", runFailure(selected) { error("The graph failed before source review.") })
        assertEquals(1L, replay.requestCount())
        assertEquals(":review-frame", sdkIdeText(replay.payload(0), "pipelineRef"))
    }

    @Test
    fun doesNotReturnAPartialGraphWhenTheSdkRejectsItsContinuation() {
        val prefix = page.deepCopy().put("nextCursor", "retained-after-build-camera")
        prefix.putArray("stages").add(page.items("stages").first())
        prefix.putArray("edges")
        prefix.putArray("exports")
        replay.respond(GRAPH, prefix)
        replay.fail(GRAPH, "CURSOR_EXPIRED")

        val result = resolved.graph(replay.requests, request) as Result.Failure
        assertEquals("CURSOR_EXPIRED", result.diagnostics.single().code)
        assertEquals("retained-after-build-camera", sdkIdeText(replay.payload(1), "cursor"))
        assertEquals(2L, replay.requestCount())
    }

    @Test
    fun sendsTheExplicitProfileWhenTheReviewedRenderStageIsAdmitted() {
        val replayScope = reviewedRunPage().required("scope")
        val recorded = sdkPipelineFixture("blender-profile.json").deepCopy<ObjectNode>()
        recorded.set<JsonNode>("scope", replayScope)
        val profile = sdkIdeText(recorded, "profileId")
        val revision = sdkIdeText(recorded, "graphRevision")
        replay.respond(GRAPH, recorded)
        replay.fail("pipeline.start", "PIPELINE_PROFILE_UNAVAILABLE")

        assertEquals(
            "PIPELINE_PROFILE_UNAVAILABLE",
            runFailure(
                request.copy(profile = profile, graphRevision = revision),
            ) {
                true
            },
        )
        assertEquals(profile, sdkIdeText(replay.payload(0), "profileId"))
        assertEquals(profile, sdkIdeText(replay.payload(1), "profileId"))
        assertEquals(revision, sdkIdeText(replay.payload(1).required("review"), "planRevision"))
    }

    private fun reviewedRunPage(): ObjectNode {
        replay.announceSession("recorded-pipeline-owner")
        val scope = replay.scope
        Files.writeString(scope.root.resolve("sarga.project.json"), """{"targets":[{"id":":main"}]}""")
        val requests = replay.channel.ideAt(scope.root).projectRequests(scope.target)
        return page.deepCopy().set("scope", sdkIdeJson.valueToTree(requests.exportScope.second))
    }

    private fun runFailure(
        selected: PipelineRequest,
        sourceCurrent: () -> Boolean,
    ): String {
        val operation =
            SdkOperation<PipelineRun>("pipeline") {
                resolved.run(replay.scope, selected, this, sourceCurrent)
            }
        val terminal = operation.events().use { it.toList().last().terminal }
        return (terminal as Result.Failure).diagnostics.single().code
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "missing producer",
            "missing consumer",
            "missing output",
            "wrong type",
            "wrong version",
            "repeated export",
            "foreign export",
        ],
    )
    fun refusesHandoffsAndExportsThatDoNotResolveInTheCompleteGraph(reason: String) {
        val firstEdge = page.items("edges").first() as ObjectNode
        val firstExport = page.items("exports").first() as ObjectNode
        val stage = page.items("stages").last()
        val input = stage.items("inputs").single() as ObjectNode
        when (reason) {
            "missing producer" -> firstEdge.put("producer", "undisclosed-camera")
            "missing consumer" -> firstEdge.put("consumer", "undisclosed-scene")
            "missing output" -> (input.required("producer") as ObjectNode).put("outputId", "undisclosed-render")
            "wrong type" -> input.put("typeId", "sarga.artifact.uri")
            "wrong version" -> input.put("version", 2)
            "repeated export" -> page.withArray("exports").add(firstExport.deepCopy())
            else -> (firstExport.required("producer") as ObjectNode).put("identity", "undisclosed-render")
        }
        replay.respond(GRAPH, page)

        val failure = assertThrows(IllegalArgumentException::class.java) { resolved.graph(replay.requests, request) }

        val expected =
            when (reason) {
                "missing producer", "missing consumer" -> {
                    "Sarga returned a dependency for an undisclosed pipeline stage."
                }

                "wrong type", "wrong version" -> {
                    "Sarga returned incompatible contracts for a pipeline handoff."
                }

                "repeated export" -> {
                    "Sarga repeated a pipeline export."
                }

                else -> {
                    "Sarga returned a reference to an undisclosed pipeline output."
                }
            }
        assertEquals(expected, failure.message)
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "pipeline",
            "scope",
            "graphRevision",
            "inputRevision",
            "profileId",
            "loop",
            "malformed cursor",
            "missing page",
        ],
    )
    fun refusesToMergeUnrelatedOrIncompleteGraphPages(dimension: String) {
        val first = page.deepCopy().put("nextCursor", "next-page")
        first.putArray("stages").add(page.items("stages").first())
        first.putArray("edges")
        first.putArray("exports")
        val second = page.deepCopy()
        second.putArray("stages").addAll(page.items("stages").toList().drop(1))
        when (dimension) {
            "pipeline" -> first.put("pipelineRef", ":different")
            "scope" -> (first.required("scope") as ObjectNode).put("targetId", ":other")
            "graphRevision", "inputRevision", "profileId" -> second.put(dimension, "changed")
            "loop" -> second.put("nextCursor", "next-page")
            "malformed cursor" -> first.put("nextCursor", false)
        }
        replay.respond(GRAPH, first)
        if (dimension == "missing page") {
            replay.fail(GRAPH, "GRAPH_UNAVAILABLE")
            assertEquals(
                "GRAPH_UNAVAILABLE",
                (resolved.graph(replay.requests, request) as Result.Failure).diagnostics.single().code,
            )
        } else {
            replay.respond(GRAPH, second)
            val failure =
                assertThrows(IllegalArgumentException::class.java) {
                    resolved.graph(replay.requests, request)
                }
            if (dimension == "loop") {
                assertEquals("Sarga repeated a graph cursor.", failure.message)
                assertEquals("next-page", sdkIdeText(replay.payload(1), "cursor"))
            }
        }
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "stage duplicate",
            "slot duplicate",
            "operation version",
            "tool version",
            "slot version",
            "nonpositive operation version",
        ],
    )
    fun refusesAnAmbiguousOrIllTypedStageDeclaration(dimension: String) {
        val stages = page.withArray("stages")
        val stage = stages.last() as ObjectNode
        val outputs = stage.withArray("outputs")
        when (dimension) {
            "stage duplicate" -> stages.add(stage.deepCopy())
            "slot duplicate" -> outputs.add(outputs.single().deepCopy<ObjectNode>())
            "operation version" -> stage.put("operationVersion", "1")
            "nonpositive operation version" -> stage.put("operationVersion", 0)
            "tool version" -> stage.put("toolContractVersion", 1.5)
            else -> (outputs.single() as ObjectNode).put("version", true)
        }
        replay.respond(GRAPH, page)
        assertThrows(IllegalArgumentException::class.java) { resolved.graph(replay.requests, request) }
    }

    private companion object {
        const val GRAPH = "pipeline.graph"
    }
}

internal fun sdkPipelineFixture(name: String): JsonNode =
    checkNotNull(SdkResolvedPipelineTest::class.java.getResourceAsStream("/sdk-pipeline-replies/$name"))
        .use { sdkIdeJson.readTree(it) }
