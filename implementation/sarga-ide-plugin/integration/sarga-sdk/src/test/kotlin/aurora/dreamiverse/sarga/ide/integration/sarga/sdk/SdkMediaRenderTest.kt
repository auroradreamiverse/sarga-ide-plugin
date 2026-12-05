package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaRange
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaRenderChoice
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaReview
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaTimebase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RenderResult
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.ObjectNode
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import java.net.URI
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class SdkMediaRenderTest {
    @TempDir
    lateinit var root: Path

    private lateinit var workspace: WorkspaceRef
    private lateinit var channel: SdkConnection
    private lateinit var requests: SdkIdeRequests

    @BeforeEach
    fun bindTheRenderDecoderToTheWorkspace() {
        val project = root.toRealPath()
        val sdk = project.resolve("sarga")
        workspace = WorkspaceRef("render-review", project.toUri(), 1)
        channel = SdkConnection(sdk, workspace, "course-sdk", emptySet(), emptySet())
        requests = SdkIdeRequests(channel, "review", "generation", emptyMap())
    }

    @AfterEach
    fun closeWorkspaceBinding() = channel.close()

    @Test
    fun retainsTheFailedBlenderIntervalAndItsProviderDiagnostic() {
        val recorded = reply("blender-render-failure.json")
        val target = target("main")
        val range = mediaRange(recorded.items("frames").single().required("range"))
        val source =
            ArtefactRef(
                root.resolve("blender-scene").toUri(),
                "sarga.blender.native-asset-bundle",
                sdkIdeText(recorded, "sourceDigest"),
                target,
                null,
                null,
                sdkIdeText(recorded, "sourceReceiptId"),
            )
        val selection =
            choice(
                sdkIdeText(recorded, "passId"),
                sdkIdeText(recorded, "profileId"),
                MediaTimebase("blender", "frames", 1, 24),
                range,
            )
        val request = request(target, source, selection, range)
        val rendered = render(request, range).decode(recorded, "render-native", "render-ide", selection)
        assertEquals(request, rendered.request)
        assertTrue(rendered.outputs.isEmpty())
        assertEquals(range, rendered.frameOutcomes.single().range)
        assertEquals("failed", rendered.frameOutcomes.single().state)
        assertEquals("PIPELINE_START", rendered.diagnostics.single().code)
        assertEquals(rendered.diagnostics, rendered.frameOutcomes.single().diagnostics)
    }

    @ParameterizedTest
    @ValueSource(strings = ["produced", "reused"])
    fun preservesTheRealArrivalFrameReceiptAndSeparatesSdkAndEditorOperationIds(state: String) {
        val frame = arrival()
        val actualProducer = sdkIdeText(frame.receipt, "operationId")
        val operation = if (state == "reused") "later-render" else actualProducer
        val recorded = terminal(frame, state)
        val result =
            render(frame.request, frame.range).decode(recorded, operation, "arrival-ide", frame.selection)
        val output = result.outputs.single()
        assertEquals("arrival-ide", output.producer)
        assertEquals(actualProducer, output.nativeOperationId)
        assertEquals(sdkIdeText(frame.receipt, "digest"), output.identity)
        assertEquals(sdkIdeText(frame.receipt, "receiptId"), output.receiptId)
        assertEquals("unreal.storyboard.media", output.format)
        assertEquals(frame.range, result.frameOutcomes.single().range)
        assertEquals(state, result.frameOutcomes.single().state)
        assertEquals(output, result.frameOutcomes.single().receipt)
    }

    @ParameterizedTest
    @ValueSource(strings = ["sourceReceiptId", "sourceDigest", "passId", "profileId"])
    fun refusesEvidenceForAnotherMediaSelection(field: String) {
        val frame = arrival()
        val record = terminal(frame, "produced").put(field, "different")
        val error =
            assertThrows(IllegalArgumentException::class.java) {
                render(frame.request, frame.range).decode(
                    record,
                    sdkIdeText(frame.receipt, "operationId"),
                    "arrival-ide",
                    frame.selection,
                )
            }
        assertEquals("Sarga rendered a different media selection.", error.message)
    }

    @ParameterizedTest
    @ValueSource(
        strings = ["range", "empty", "duplicate", "state", "without receipt"],
    )
    fun refusesAnInvalidOutcomeForTheReviewedFrame(dimension: String) {
        val frame = arrival()
        val record = terminal(frame, "produced")
        val outcome = record.items("frames").single() as ObjectNode
        when (dimension) {
            "range" -> {
                outcome
                    .putObject("range")
                    .put("unit", "frames")
                    .put("start", 7)
                    .put("endExclusive", 8)
            }

            "empty" -> {
                record.putArray("frames")
            }

            "duplicate" -> {
                record.withArray("frames").add(outcome.deepCopy())
            }

            "state" -> {
                outcome.put("state", "pending").remove("receipt")
            }

            else -> {
                outcome.remove("receipt")
            }
        }
        val error =
            assertThrows(IllegalArgumentException::class.java) {
                render(
                    frame.request,
                    frame.range,
                ).decode(record, sdkIdeText(frame.receipt, "operationId"), "arrival-ide", frame.selection)
            }
        val expected =
            when (dimension) {
                "range" -> "Sarga returned a different frame range."
                "empty", "duplicate" -> "Sarga omitted or repeated the selected frame range."
                "state" -> "Sarga returned an unknown frame outcome."
                else -> "Sarga returned frame evidence inconsistent with the render outcome."
            }
        assertEquals(expected, error.message)
    }

    @ParameterizedTest
    @ValueSource(strings = ["dependency", "pass", "profile", "range", "operation"])
    fun refusesAnOutputThatCannotBeAttributedToTheReviewedRender(dimension: String) {
        val frame = arrival()
        val recorded = terminal(frame, "produced")
        val receipt = recorded.items("frames").single().required("receipt") as ObjectNode
        val facts = receipt.required("media") as ObjectNode
        when (dimension) {
            "dependency" -> {
                receipt.putArray("dependencyReceiptIds").add("another-project")
            }

            "pass" -> {
                facts.put("passId", "beauty")
            }

            "profile" -> {
                receipt.put("profileId", "another-profile")
            }

            "range" -> {
                facts
                    .putArray(
                        "ranges",
                    ).addObject()
                    .put("unit", "frames")
                    .put("start", 9)
                    .put("endExclusive", 10)
            }

            else -> {
                receipt.put("operationId", "another-operation")
            }
        }
        val error =
            assertThrows(IllegalArgumentException::class.java) {
                render(
                    frame.request,
                    frame.range,
                ).decode(recorded, sdkIdeText(frame.receipt, "operationId"), "arrival-ide", frame.selection)
            }
        val expected =
            if (dimension == "operation") {
                "Sarga returned a render receipt from a different operation."
            } else {
                "Sarga returned a render receipt that does not contain the selected frames."
            }
        assertEquals(expected, error.message)
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "graph absent",
            "choice absent",
            "review absent",
            "graph changed",
            "pass",
            "profile",
            "prerequisite",
            "range",
        ],
    )
    fun rejectsAnUnreviewedOrDifferentRenderBeforeStartingTheSdk(dimension: String) {
        val frame = arrival()
        val original = frame.selection
        val offered =
            when (dimension) {
                "choice absent" -> {
                    null
                }

                "review absent" -> {
                    original.copy(review = null)
                }

                "graph changed" -> {
                    original.copy(graphRevision = "changed")
                }

                "pass" -> {
                    original.copy(pass = "other")
                }

                "profile" -> {
                    original.copy(profile = "other")
                }

                "prerequisite" -> {
                    original.copy(
                        prerequisites = listOf(sdkDiagnostic("gpu", "Native render is unavailable.")),
                    )
                }

                "range" -> {
                    original.copy(ranges = listOf(MediaRange("frames", 0, 1)))
                }

                else -> {
                    original
                }
            }
        val request = frame.request.copy(renderChoice = offered)
        val source = sourceView(request.source, if (dimension == "graph absent") null else original.graphRevision)
        val operation =
            SdkOperation<RenderResult>("media.render") { render(request, frame.range).run(this, source) }
        val terminal = operation.events().use { it.toList().last() }
        assertEquals(OperationPhase.FAILED, terminal.phase)
        val failure = terminal.terminal as Result.Failure
        assertEquals(
            if (dimension ==
                "graph absent"
            ) {
                "media.render-source"
            } else {
                "media.render-settings"
            },
            failure.diagnostics.single().code,
        )
    }

    @Test
    fun cancelsBeforeSendingAnOtherwiseValidReview() {
        val frame = arrival()
        val source = sourceView(frame.request.source, frame.selection.graphRevision)
        val selected = CountDownLatch(1)
        val operation =
            SdkOperation<RenderResult>("media.render") {
                check(selected.await(5, TimeUnit.SECONDS))
                render(frame.request, frame.range).run(this, source)
            }
        try {
            operation.cancel()
        } finally {
            selected.countDown()
        }
        val terminal = operation.events().use { it.toList().last() }
        assertEquals(OperationPhase.CANCELLED, terminal.phase)
        assertTrue(terminal.outputs.isEmpty())
    }

    @EnabledOnOs(OS.LINUX, OS.MAC)
    @ParameterizedTest
    @CsvSource(
        "failed,running,RUNNING",
        "failed,completed,COMPLETED",
        "failed,failed,FAILED",
        "cancelled,cancelled,CANCELLED",
        "missing result,unexecuted,SKIPPED",
        "null result,reused,REUSED",
        "admission,running,RUNNING",
    )
    fun preservesNativeRenderProgressAndTheReviewedInterval(
        outcome: String,
        state: String,
        phaseOfStage: OperationPhase,
    ) {
        SdkRequestReplay(root, "main").use { replay ->
            val evidence = reply("blender-render-failure.json")
            val range = mediaRange(evidence.items("frames").single().required("range"))
            val source =
                ArtefactRef(
                    root.resolve("blender-scene").toUri(),
                    "sarga.blender.native-asset-bundle",
                    sdkIdeText(evidence, "sourceDigest"),
                    replay.target,
                    null,
                    null,
                    sdkIdeText(evidence, "sourceReceiptId"),
                )
            val select =
                choice(
                    sdkIdeText(evidence, "passId"),
                    sdkIdeText(evidence, "profileId"),
                    MediaTimebase("blender", "frames", 1, 24),
                    range,
                )
            val request = request(replay.target, source, select, range)
            val reviewed = sourceView(source, select.graphRevision)
            if (outcome == "admission") {
                replay.fail("media.render", "RENDER_OPTIONS_UNAVAILABLE")
            } else {
                renderEvents(replay, evidence, outcome, state)
            }
            val operation =
                SdkOperation<RenderResult>("render-one-frame") {
                    SdkMediaRender(replay.scope, replay.requests, request, range).run(this, reviewed)
                }
            val events = operation.events().use { it.toList() }
            val terminal = events.last()
            val expected =
                when (outcome) {
                    "admission" -> "RENDER_OPTIONS_UNAVAILABLE"
                    "missing result", "null result" -> "media.render-evidence"
                    else -> "PIPELINE_START"
                }
            val phase = if (outcome == "cancelled") OperationPhase.CANCELLED else OperationPhase.FAILED
            assertEquals(phase, terminal.phase)
            assertEquals(expected, (terminal.terminal as Result.Failure).diagnostics.single().code)
            assertTrue(terminal.outputs.isEmpty())
            assertPinnedRenderRequest(replay.payload(0), source, select, range)
            if (outcome != "admission") {
                assertEquals(phaseOfStage, events.single { it.stage == "render-review/render" }.phase)
            }
            val saved = events.firstNotNullOfOrNull { it.snapshot }
            if (outcome == "failed" || outcome == "cancelled") {
                assertEquals(range, checkNotNull(saved).frameOutcomes.single().range)
                assertEquals(outcome, saved.frameOutcomes.single().state)
            } else {
                assertEquals(null, saved)
            }
        }
    }

    @EnabledOnOs(OS.LINUX, OS.MAC)
    @ParameterizedTest
    @ValueSource(strings = ["produced", "reused"])
    fun publishesAnObservedArrivalFrameUnderItsOwningRenderOperation(state: String) {
        SdkRequestReplay(root, "boards").use { replay ->
            val frame = arrival()
            val source = frame.request.source.copy(target = replay.target)
            val request = frame.request.copy(target = replay.target, source = source)
            val owner = sdkIdeText(frame.receipt, "operationId")
            val nativeId = if (state == "produced") owner else "arrival-render-second-review"
            val admission =
                sdkIdeJson.createObjectNode().put("status", "accepted").put("operationId", nativeId)
            admission
                .putObject("result")
                .put("operationId", nativeId)
                .put("hostGeneration", "recorded-sdk-host")
                .put("admittedRevision", "reviewed-interval")
            replay.records("media.render", listOf(admission), 0)

            val native =
                checkNotNull(javaClass.getResourceAsStream("/sdk-storyboard-production/arrival-cutscene-observe.json"))
                    .use { sdkIdeJson.readTree(it).map { record -> record as ObjectNode } }
            native.forEach { it.put("operationId", nativeId) }
            val result = terminal(frame, state)
            native.last().set<ObjectNode>("result", result)
            replay.records("operation.observe", native, 0)
            val render = SdkMediaRender(replay.scope, replay.requests, request, frame.range)
            val sourceView = sourceView(source, frame.selection.graphRevision)
            val operation = SdkOperation<RenderResult>("render-reviewed-arrival") { render.run(this, sourceView) }

            val events = operation.events().use { it.toList() }
            val end = events.last()
            val outcome = (end.terminal as Result.Success).value.frameOutcomes.single()

            assertEquals(OperationPhase.COMPLETED, end.phase)
            assertEquals(state, outcome.state)
            assertEquals(frame.range, outcome.range)
            assertEquals(checkNotNull(outcome.receipt), end.outputs.single())
            assertEquals(owner, outcome.receipt?.nativeOperationId)
            assertEquals(sdkIdeText(frame.receipt, "digest"), outcome.receipt?.identity)
            assertTrue(events.any { it.stage == "cutscene" && it.phase == OperationPhase.RUNNING })
            assertPinnedRenderRequest(replay.payload(0), source, frame.selection, frame.range)
        }
    }

    private fun assertPinnedRenderRequest(
        payload: JsonNode,
        source: ArtefactRef,
        select: MediaRenderChoice,
        range: MediaRange,
    ) {
        assertEquals(source.receiptId, sdkIdeText(payload, "sourceReceiptId"))
        assertEquals(source.identity, sdkIdeText(payload, "digest"))
        assertEquals(select.profile, sdkIdeText(payload, "profileId"))
        assertEquals(select.product, sdkIdeText(payload, "productId"))
        assertEquals(range, mediaRange(payload.items("ranges").single()))
    }

    private fun renderEvents(
        replay: SdkRequestReplay,
        evidence: ObjectNode,
        outcome: String,
        state: String,
    ) {
        val nativeId = "reviewed-blender-render"
        val accepted = sdkIdeJson.createObjectNode().put("status", "accepted").put("operationId", nativeId)
        accepted
            .putObject("result")
            .put("operationId", nativeId)
            .put("hostGeneration", "recorded-sdk-host")
            .put("admittedRevision", "reviewed-interval")
        replay.records("media.render", listOf(accepted), 0)
        val stage =
            sdkPipelineFixture("blender-observe.json").first { record ->
                record.path("stageId").textValue() == "render-review/render" &&
                    record.path("state").textValue() == "running"
            }
        val update = (stage as ObjectNode).put("operationId", nativeId).put("sequence", 1).put("state", state)
        (update.required("result") as ObjectNode).put("state", state)
        val terminal = sdkIdeJson.createObjectNode().put("type", "terminal").put("operationId", nativeId)
        when (outcome) {
            "failed", "cancelled" -> {
                val interval = evidence.items("frames").single() as ObjectNode
                interval.put("state", outcome)
                terminal.put("status", outcome)
                terminal.set<JsonNode>("result", evidence)
                terminal.set<JsonNode>("diagnostics", evidence.items("frames").single().required("diagnostics"))
            }

            "null result" -> {
                terminal.put("status", "ok").putNull("result")
            }

            else -> {
                terminal.put("status", "ok")
            }
        }
        val status = sdkIdeText(terminal, "status")
        replay.records(
            "operation.observe",
            listOf(update, terminal),
            if (status ==
                "ok"
            ) {
                0
            } else {
                sdkIdeFailureExit(status)
            },
        )
    }

    private fun arrival(): FrameReceipt {
        val record = reply("arrival-render-receipt.json")
        val source = record.required("source")
        val receipt = record.required("receipt")
        val media = receipt.required("media")
        val range = mediaRange(media.items("ranges").single())
        val target = target("boards")
        val input =
            ArtefactRef(
                URI(sdkIdeText(source, "uri")),
                sdkIdeText(source, "format"),
                sdkIdeText(source, "digest"),
                target,
                null,
                null,
                sdkIdeText(source, "receiptId"),
            )
        val selected =
            choice(
                sdkIdeText(media, "passId"),
                sdkIdeText(receipt, "profileId"),
                mediaTimebase(media.required("timebase")),
                range,
            )
        return FrameReceipt(request(target, input, selected, range), selected, range, receipt)
    }

    private data class FrameReceipt(
        val request: MediaRequest,
        val selection: MediaRenderChoice,
        val range: MediaRange,
        val receipt: JsonNode,
    )

    private fun terminal(
        frame: FrameReceipt,
        state: String,
    ): ObjectNode =
        sdkIdeJson.createObjectNode().apply {
            put("sourceReceiptId", frame.request.source.receiptId)
            put("sourceDigest", frame.request.source.identity)
            put("passId", frame.selection.pass)
            put("profileId", frame.selection.profile)
            putArray("frames").addObject().apply {
                put("state", state)
                set<JsonNode>("receipt", frame.receipt.deepCopy<ObjectNode>())
                set<JsonNode>("range", sdkIdeJson.valueToTree(frame.range.payload()))
                putArray("diagnostics")
            }
        }

    private fun choice(
        pass: String,
        profile: String,
        clock: MediaTimebase,
        range: MediaRange,
    ) = MediaRenderChoice(
        "saved-frame",
        "option-revision",
        "graph-revision",
        "input-revision",
        pass,
        "main",
        emptyList(),
        profile,
        "profile-revision",
        clock,
        listOf(range),
        listOf("png"),
        emptyList(),
        MediaReview("save-arrival", "reviewed-interval"),
    )

    private fun request(
        target: TargetRef,
        source: ArtefactRef,
        choice: MediaRenderChoice,
        range: MediaRange,
    ) = MediaRequest(
        target,
        source,
        choice.pass,
        range.start,
        range.endExclusive - 1,
        null,
        null,
        profile = choice.profile,
        renderChoice = choice,
    )

    private fun sourceView(
        source: ArtefactRef,
        graph: String?,
    ) = ArtefactView(
        source,
        graph
            ?.let {
                mapOf("workflowGraphRevision" to it)
            }.orEmpty(),
        emptyList(),
        emptyList(),
        null,
        false,
        emptyList(),
    )

    private fun target(id: String) =
        TargetRef(workspace, ":", id, root.resolve("sarga").toString(), "graph", SourceDialect.KOTLIN)

    private fun render(
        request: MediaRequest,
        range: MediaRange,
    ) = SdkMediaRender(SdkBuildScope(root.toRealPath(), request.target), requests, request, range)

    private fun reply(name: String): ObjectNode =
        checkNotNull(
            javaClass.getResourceAsStream("/sdk-runtime-replies/$name"),
        ).use { sdkIdeJson.readTree(it) as ObjectNode }
}
