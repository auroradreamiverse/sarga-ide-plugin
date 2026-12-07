package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationBoardRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationExportEncoding
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationExportPlan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationExportReview
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationExportSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationTimingSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardClock
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardTickRange
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.ObjectNode
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertInstanceOf
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/**
 * Exercises malformed and interrupted subprocess replies that the verified Presentation application
 * cannot emit deliberately. Normal editorial workflows are covered against the real standalone host.
 */
@EnabledOnOs(OS.MAC, OS.LINUX)
class PresentationHostTransportTest {
    @TempDir
    lateinit var root: Path

    @ParameterizedTest
    @ValueSource(strings = ["schema", "kind", "session", "workspace", "release", "generation"])
    fun refusesReadinessForADifferentHostAndDisposesItsProcess(field: String) {
        val fixture = PresentationTranscript(root)
        val ready = fixture.ready()
        when (field) {
            "schema" -> ready.put("schemaVersion", 2)
            "kind" -> ready.put("hostKind", "sdk")
            "session" -> ready.put("session", "unrelated-session")
            "workspace" -> ready.put("workspaceUri", root.parent.toUri().toASCIIString())
            "release" -> ready.put("presentationRevision", "2.0.0")
            else -> ready.put("hostGeneration", "invalid-generation")
        }
        fixture.setReadiness(ready.toString())

        assertThrows<IllegalArgumentException> { fixture.open().close() }
        fixture.assertServeExited()
    }

    @ParameterizedTest
    @ValueSource(strings = ["", "[]", "not-json"])
    fun refusesUnreadableReadinessAndDisposesItsProcess(wire: String) {
        val fixture = PresentationTranscript(root)
        fixture.setReadiness(wire)

        assertThrows<java.util.concurrent.ExecutionException> { fixture.open().close() }
        fixture.assertServeExited()
    }

    @ParameterizedTest
    @ValueSource(strings = ["schema", "owner", "request", "status", "result", "diagnostic", "trailing"])
    fun rejectsInvalidReplyFramesWithoutUsingTheirPayload(field: String) {
        val fixture = PresentationTranscript(root)
        val frame = fixture.reply("ok", mapOf("title" to "Expected board"))
        var exit = 0
        when (field) {
            "schema" -> {
                frame.put("schemaVersion", 2)
            }

            "owner" -> {
                frame.put("hostKind", "sdk")
            }

            "request" -> {
                frame.put("requestId", "some-other-request")
            }

            "status" -> {
                exit = 2
            }

            "result" -> {
                frame.remove("result")
            }

            "diagnostic" -> {
                frame.put("status", "rejected")
                exit = 2
            }
        }
        val frames = if (field == "trailing") listOf(frame, frame) else listOf(frame)
        fixture.respond("storyboards.query", exit, frames)

        fixture.open().use { host ->
            assertEquals("PRESENTATION_REQUEST_FAILED", failure(host.query("storyboards.query", emptyMap())))
            assertTrue(host.isAlive)
        }
        fixture.assertServeExited()
    }

    @ParameterizedTest
    @ValueSource(strings = ["", "[]", "{broken"])
    fun refusesIncompleteOrUnreadableReplyFrames(wire: String) {
        val fixture = PresentationTranscript(root)
        fixture.respondRaw("storyboards.query", 0, wire)

        fixture.open().use { host ->
            assertEquals("PRESENTATION_REQUEST_FAILED", failure(host.query("storyboards.query", emptyMap())))
        }
        fixture.assertServeExited()
    }

    @Test
    fun refusesRepliesBeyondTheFrameLimit() {
        val fixture = PresentationTranscript(root)
        fixture.respondRaw("storyboards.query", 0, "x".repeat(4 * 1024 * 1024 + 1))

        fixture.open().use { host ->
            val failure = assertInstanceOf<Result.Failure>(host.query("storyboards.query", emptyMap()))
            assertEquals("PRESENTATION_REQUEST_FAILED", failure.diagnostics.single().code)
            assertTrue(
                failure.diagnostics
                    .single()
                    .message
                    .contains("frame limit"),
            )
        }
    }

    @ParameterizedTest
    @CsvSource(
        "cancelled,2,sdk.cancelled",
        "cancelled,0,PRESENTATION_OBSERVATION_FAILED",
        "ok,2,PRESENTATION_OBSERVATION_FAILED",
        "failed,2,ENCODER_EXITED",
        "failed,0,PRESENTATION_OBSERVATION_FAILED",
        "failed without diagnostic,2,PRESENTATION_OBSERVATION_FAILED",
        "unsupported event,0,PRESENTATION_OBSERVATION_FAILED",
    )
    fun preservesTheTerminalStreamSemantics(
        status: String,
        exit: Int,
        code: String,
    ) {
        val fixture = PresentationTranscript(root)
        val terminal =
            fixture
                .reply(
                    if (status ==
                        "failed without diagnostic"
                    ) {
                        "failed"
                    } else {
                        status
                    },
                ).put("type", "terminal")
        val frames =
            when (status) {
                "failed" -> {
                    terminal
                        .putArray("diagnostics")
                        .addObject()
                        .put("code", "ENCODER_EXITED")
                        .put("message", "The contracted encoder exited before publication.")
                    listOf(terminal)
                }

                "unsupported event" -> {
                    listOf(fixture.reply("ok").put("type", "unknown"), terminal)
                }

                else -> {
                    listOf(terminal)
                }
            }
        fixture.respond("operation.observe", exit, frames)

        fixture.open().use { host ->
            val events = mutableListOf<JsonNode>()
            val result = host.observe(fixture.reference("reviewed-revision"), events::add)
            assertEquals(code, failure(result))
            assertTrue(events.isEmpty())
            assertEquals("presentation", fixture.request(0).requiredText("hostKind"))
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["capability unavailable", "incompatible host"])
    fun closesHostsThatCannotServeStoryboardDocuments(scenario: String) {
        val fixture = PresentationTranscript(root)
        val frame = fixture.reply("ok", mapOf("features" to listOf("earlierStoryboardProtocol")))
        val exit =
            if (scenario == "capability unavailable") {
                frame.put("status", "rejected")
                frame
                    .putArray("diagnostics")
                    .addObject()
                    .put("code", "PROVIDER_UNAVAILABLE")
                    .put("message", "The host could not read its capability inventory.")
                2
            } else {
                0
            }
        fixture.bindings(frame, exit).use { bindings ->
            val result = bindings.open(fixture.workspace)
            val expected = if (exit == 2) "PROVIDER_UNAVAILABLE" else "PRESENTATION_PIN_INVALID"
            assertEquals(expected, failure(result))
        }
        fixture.assertServeExited()
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "missing action",
            "duplicate action",
            "board",
            "revision",
            "timeline",
            "range",
            "destination",
            "encoding",
            "prerequisite",
            "review unchanged",
        ],
    )
    fun acceptsOnlyTheRequestedExportWithSatisfiedPrerequisites(scenario: String) {
        val fixture = PresentationTranscript(root)
        fixture.bindings().use { bindings ->
            val plan = fixture.openPlan(bindings)
            val selection = plan.selection
            val board = selection.timing.board
            val reviewed =
                sdkIdeJson
                    .createObjectNode()
                    .put("boardId", board.boardId)
                    .put("boardRevision", board.boardRevision)
                    .put("timelineDigest", selection.timelineDigest)
                    .put("destination", plan.destination)
                    .put("inputDigest", plan.inputDigest)
            reviewed.set<JsonNode>("selectedRange", sdkIdeJson.valueToTree(selection.selectedRange.wire()))
            reviewed.set<JsonNode>("encoding", sdkIdeJson.valueToTree(selection.encoding.wire()))
            reviewed.set<JsonNode>("clock", sdkIdeJson.valueToTree(mapOf("ticksPerSecond" to 240, "originTick" to 0)))
            when (scenario) {
                "board" -> reviewed.put("boardId", "workshop/story/earlier/1.0")
                "revision" -> reviewed.put("boardRevision", "0".repeat(64))
                "timeline" -> reviewed.put("timelineDigest", "0".repeat(64))
                "range" -> (reviewed.required("selectedRange") as ObjectNode).put("start", 1)
                "destination" -> reviewed.put("destination", "build/presentation/animatics/different.mp4")
                "encoding" -> (reviewed.required("encoding") as ObjectNode).put("width", 128)
            }
            val action = sdkIdeJson.createObjectNode().put("actionId", "export-animatic")
            val prerequisites = action.putArray("prerequisites")
            if (scenario == "prerequisite") {
                prerequisites
                    .addObject()
                    .put("code", "PRESENTATION_EXPORT_CODEC_UNAVAILABLE")
                    .put("message", "The requested animatic video encoder is unavailable.")
            }
            action
                .putObject("reviewPlan")
                .put("planId", plan.planId)
                .put("planRevision", plan.planRevision)
                .set<JsonNode>("selection", reviewed)
            val actions =
                when (scenario) {
                    "missing action" -> emptyList()
                    "duplicate action" -> listOf(action, action)
                    else -> listOf(action)
                }
            fixture.respond("storyboards.actions.list", 0, listOf(fixture.reply("ok", mapOf("items" to actions))))

            val result = PresentationStoryboardExport(bindings).plan(selection)
            when (scenario) {
                "review unchanged" -> assertEquals(plan, result.presentationValue())
                "missing action", "duplicate action" -> assertEquals("PRESENTATION_EXPORT_UNAVAILABLE", failure(result))
                "prerequisite" -> assertEquals("PRESENTATION_EXPORT_CODEC_UNAVAILABLE", failure(result))
                else -> assertEquals("PRESENTATION_RESPONSE_INVALID", failure(result))
            }
            val request = fixture.request(1)
            assertEquals(board.boardRevision, request.required("scope").requiredText("expectedRevision"))
            assertEquals(
                selection.timelineDigest,
                request.required("payload").required("exportSelection").requiredText("timelineDigest"),
            )
            assertEquals(2, fixture.requestCount())
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["changed plan", "foreign host", "foreign generation", "foreign admission revision"])
    fun rejectsUnrelatedApprovalOrAdmissionBeforeObservingTheExport(scenario: String) {
        val fixture = PresentationTranscript(root)
        fixture.bindings().use { bindings ->
            val plan = fixture.openPlan(bindings)
            val approved = fixture.approval(plan)
            if (scenario == "changed plan") approved["planRevision"] = "previous-review"
            fixture.respond("review.approve", 0, listOf(fixture.reply("ok", approved)))
            if (scenario != "changed plan") {
                val reference = fixture.reference(plan.planRevision).toMutableMap()
                when (scenario) {
                    "foreign host" -> reference["hostKind"] = "sdk"
                    "foreign generation" -> reference["hostGeneration"] = "older-generation"
                    else -> reference["admittedRevision"] = "older-revision"
                }
                fixture.respond("storyboards.produce", 2, listOf(fixture.reply("accepted", reference)))
            }

            val events =
                PresentationStoryboardExport(
                    bindings,
                ).submit(fixture.review(plan)).events().use { it.toList() }
            assertEquals(OperationPhase.FAILED, events.last().phase)
            assertEquals("PRESENTATION_RESPONSE_INVALID", failure(checkNotNull(events.last().terminal)))
            assertEquals(if (scenario == "changed plan") 2 else 3, fixture.requestCount())
        }
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "missing acknowledgement", "duplicate acknowledgement", "foreign acknowledgement",
            "unannounced event", "foreign event", "skipped sequence",
            "zero progress total", "progress past total",
        ],
    )
    fun rejectsMalformedExportObservationsBeforePublishingAnOutput(scenario: String) {
        val fixture = PresentationTranscript(root)
        fixture.bindings().use { bindings ->
            val plan = fixture.openPlan(bindings)
            val reference = fixture.reference(plan.planRevision)
            fixture.respond("review.approve", 0, listOf(fixture.reply("ok", fixture.approval(plan))))
            fixture.respond("storyboards.produce", 2, listOf(fixture.reply("accepted", reference)))
            val acknowledgement = fixture.reply("accepted").put("type", "accepted")
            acknowledgement.set<JsonNode>("operation", sdkIdeJson.valueToTree(reference))
            val event = fixture.reply("ok").put("type", "event")
            val eventFields = event.putObject("event").put("operationId", reference.getValue("operationId"))
            eventFields.put("sequence", 1).put("state", "encoding")
            val progress = eventFields.putObject("progress").put("completed", 2).put("total", 3)
            val terminal = fixture.reply("ok").put("type", "terminal")
            val frames =
                when (scenario) {
                    "missing acknowledgement" -> {
                        listOf(terminal)
                    }

                    "duplicate acknowledgement" -> {
                        listOf(acknowledgement, acknowledgement, terminal)
                    }

                    "foreign acknowledgement" -> {
                        (acknowledgement.required("operation") as ObjectNode).put("operationId", "different-export")
                        listOf(acknowledgement, terminal)
                    }

                    "unannounced event" -> {
                        listOf(event, terminal)
                    }

                    else -> {
                        when (scenario) {
                            "foreign event" -> eventFields.put("operationId", "different-export")
                            "skipped sequence" -> eventFields.put("sequence", 2)
                            "zero progress total" -> progress.put("total", 0)
                            else -> progress.put("completed", 4)
                        }
                        listOf(acknowledgement, event, terminal)
                    }
                }
            fixture.respond("operation.observe", 0, frames)

            val events =
                PresentationStoryboardExport(
                    bindings,
                ).submit(fixture.review(plan)).events().use { it.toList() }
            assertEquals(OperationPhase.FAILED, events.last().phase)
            val result = assertInstanceOf<Result.Failure>(checkNotNull(events.last().terminal))
            if (scenario == "missing acknowledgement") {
                assertEquals("PRESENTATION_RESPONSE_INVALID", result.diagnostics.single().code)
                assertTrue(
                    result.diagnostics
                        .single()
                        .message
                        .contains("did not acknowledge"),
                )
            } else {
                assertEquals("PRESENTATION_OBSERVATION_FAILED", result.diagnostics.single().code)
            }
            assertTrue(events.none { it.outputs.isNotEmpty() })
            assertEquals(
                reference,
                sdkIdeJson.convertValue(fixture.request(3).required("payload").required("operation"), Map::class.java),
            )
        }
    }

    private fun failure(result: Result<*>): String = assertInstanceOf<Result.Failure>(result).diagnostics.single().code
}

internal class PresentationTranscript(
    temp: Path,
) {
    private val directory = temp.toRealPath()
    private val launcher = directory.resolve("presentation")
    val workspace = WorkspaceRef("recorded-presentation", directory.toUri(), 1)
    private val selection = PresentationSelection("1.2.0", "a".repeat(64))
    private val generation = "c50ade66-410b-4b9d-9f98-7357786ca07e"
    private val release = PresentationRelease(selection, launcher, emptyList())
    private var next = 0

    init {
        checkNotNull(javaClass.getResourceAsStream("/sdk-observation-replies/replay-sdk.sh"))
            .use { Files.copy(it, directory.resolve("replay-sdk.sh")) }
        Files.writeString(
            launcher,
            """
            #!/bin/sh
            set -eu
            shift 3
            directory=${'$'}{0%/*}
            if [ "${'$'}{1-}:${'$'}{3-}:${'$'}{4-}" = "-C:ide:serve" ]; then
                printf '%s\n' "${'$'}${'$'}" > "${'$'}directory/serve.pid"
            fi
            exec /bin/sh "${'$'}directory/replay-sdk.sh" "${'$'}@"
            """.trimIndent(),
        )
        check(launcher.toFile().setExecutable(true))
        setReadiness(ready().toString())
    }

    fun ready(): ObjectNode =
        sdkIdeJson
            .createObjectNode()
            .put("schemaVersion", 1)
            .put("hostKind", "presentation")
            .put("session", "sdk-test-session")
            .put("workspaceUri", workspace.root.toASCIIString())
            .put("presentationRevision", selection.version)
            .put("hostGeneration", generation)

    fun setReadiness(wire: String) {
        Files.writeString(directory.resolve("ready.json"), "$wire\n")
    }

    fun reply(
        status: String,
        result: Map<String, Any>? = null,
    ): ObjectNode =
        sdkIdeJson
            .createObjectNode()
            .put("schemaVersion", 1)
            .put("hostKind", "presentation")
            .put("requestId", "sdk-test-request-id")
            .put("status", status)
            .apply {
                putArray("diagnostics")
                result?.let { set<JsonNode>("result", sdkIdeJson.valueToTree(it)) }
            }

    fun respond(
        operation: String,
        exit: Int,
        frames: List<ObjectNode>,
    ) {
        respondRaw(operation, exit, frames.joinToString(separator = "\n"))
    }

    fun respondRaw(
        operation: String,
        exit: Int,
        wire: String,
    ) {
        val index = next++
        Files.writeString(directory.resolve("operation-$index"), operation)
        Files.writeString(directory.resolve("exit-$index"), exit.toString())
        Files.writeString(directory.resolve("reply-$index.ndjson"), "$wire\n")
    }

    fun open(): PresentationHost = PresentationHost.start(workspace, release)

    fun bindings(
        capabilities: ObjectNode = reply("ok", mapOf("features" to listOf("storyboardDocuments/1"))),
        exit: Int = 0,
    ): PresentationBindings {
        val lock = Files.createDirectory(directory.resolve("gradle")).resolve("presentation.lock.json")
        val record =
            mapOf(
                "schemaVersion" to 1,
                "pluginId" to "aurora.dreamiverse.sarga.presentation",
                "version" to selection.version,
                "manifestSha256" to selection.manifestDigest,
            )
        Files.write(lock, sdkIdeJson.writeValueAsBytes(record))
        respond("capabilities.list", exit, listOf(capabilities))
        return PresentationBindings(resolveRelease = { pin ->
            check(pin == selection)
            Result.success(release)
        })
    }

    fun openPlan(bindings: PresentationBindings): PresentationExportPlan {
        val host = assertInstanceOf<Result.Success<PresentationHost>>(bindings.open(workspace)).value
        val board =
            PresentationBoardRef(
                host.ref,
                "workshop/story/arrival/1.0",
                "catalogue-pin",
                "b".repeat(64),
                "c".repeat(64),
            )
        val selection =
            PresentationExportSelection(
                PresentationTimingSelection(board, "d".repeat(64)),
                "e".repeat(64),
                StoryboardTickRange(0, 30),
                PresentationExportEncoding("mp4", "av1", 64, 64, 24, 1, null, null),
                "build/presentation/animatics/arrival.mp4",
            )
        return PresentationExportPlan(
            selection,
            "review-plan",
            "f".repeat(64),
            "0".repeat(64),
            selection.destination,
            null,
            StoryboardClock(240, 0),
        )
    }

    fun reference(revision: String): Map<String, String> =
        mapOf(
            "hostKind" to "presentation",
            "hostGeneration" to generation,
            "operationId" to "animatic-export",
            "admittedRevision" to revision,
        )

    fun approval(plan: PresentationExportPlan): MutableMap<String, Any> =
        mutableMapOf(
            "planId" to plan.planId,
            "planRevision" to plan.planRevision,
            "authorizationRef" to "test-review-approval",
        )

    fun review(plan: PresentationExportPlan): PresentationExportReview =
        PresentationExportReview(
            plan,
            ActionGrant(workspace, "export-animatic", true, plan.planRevision, "Review Arrival"),
        )

    fun request(index: Int): JsonNode = sdkIdeJson.readTree(directory.resolve("request-$index.json").toFile())

    fun requestCount(): Int =
        Files.list(directory).use { files ->
            files.filter { it.fileName.toString().startsWith("request-") }.count().toInt()
        }

    fun assertServeExited() {
        val pid = Files.readString(directory.resolve("serve.pid")).trim().toLong()
        val process = ProcessHandle.of(pid)
        if (process.isPresent) {
            assertFalse(
                process
                    .get()
                    .onExit()
                    .get(5, TimeUnit.SECONDS)
                    .isAlive,
            )
        }
    }
}
