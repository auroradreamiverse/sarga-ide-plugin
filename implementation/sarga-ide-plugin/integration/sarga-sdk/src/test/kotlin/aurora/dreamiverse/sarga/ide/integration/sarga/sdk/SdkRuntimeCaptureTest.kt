package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.InspectionQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationEvent
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RuntimeCapture
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RuntimeObservation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkRunReview
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkRuntimeBinding
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.ObjectNode
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.nio.file.Files
import java.nio.file.Path

@EnabledOnOs(OS.LINUX, OS.MAC)
class SdkRuntimeCaptureTest {
    @TempDir
    lateinit var root: Path

    private lateinit var replay: SdkRequestReplay
    private lateinit var capture: SdkRuntimeCapture
    private lateinit var reviewed: RuntimeObservation
    private lateinit var record: ObjectNode
    private lateinit var file: Path
    private lateinit var generation: String

    @BeforeEach
    fun loadTheCapturedCourseTraceAndItsOwningCheckpoint() {
        record = sdkPipelineFixture("course-capture-receipt.json") as ObjectNode
        val trace = sdkPipelineFixture("course-trace.json")
        val owner = trace.required("observation")
        generation = sdkIdeText(owner, "ownerGeneration")
        replay = SdkRequestReplay(root, "course", generation)
        val project = replay.scope.root
        val declarations =
            Files.writeString(
                project.resolve("sarga.project.json"),
                """{"targets":[{"id":":course"}]}""",
            )
        val folder = Files.createDirectories(project.resolve(".sarga-local/runtime-captures"))
        file = folder.resolve("course-trace.json")
        checkNotNull(
            javaClass.getResourceAsStream("/sdk-pipeline-replies/course-trace.json"),
        ).use { Files.copy(it, file) }
        record.put("uri", file.toUri().toASCIIString())
        val binding = trace.required("binding")
        val fingerprint = sdkIdeText(binding, "buildFingerprint")
        val destination = sdkIdeText(binding, "destinationId")
        val role = sdkIdeText(binding, "roleId")
        val world = sdkIdeText(binding, "worldId")
        val build =
            ArtefactRef(
                project.resolve("plan.jar").toUri(),
                "sarga-plan-archive",
                sdkIdeText(trace.required("effectiveSettings"), "buildDigest"),
                replay.target,
                null,
                null,
                record.strings("dependencyReceiptIds").single(),
            )
        val review =
            SdkRunReview(
                "vinyasa-57bae163-a8be-4e15-918e-dc8cc2c661b1",
                generation,
                "sdk",
                artefactDigest(declarations),
                "review",
                "plan",
                fingerprint,
            )
        val run =
            RunRef(
                "course",
                build,
                destination,
                role,
                sdkIdeText(binding, "processRef"),
                nativeRunId = sdkIdeText(binding, "runId"),
                sdkReview = review,
                nativeBinding = SdkRuntimeBinding(fingerprint, destination, role, world),
            )
        val selected = SdkRunBinding(replay.channel, run, world)
        capture = SdkRuntimeCapture(replay.channel, selected)
        val topics = trace.strings("topics").toSet()
        val query = InspectionQuery(run, world, null, topics, null, recordedReceiptId = sdkIdeText(record, "receiptId"))
        reviewed = SdkRuntimeObservation(selected).decode(query, topics, trace).copy(mode = "live")
    }

    @AfterEach
    fun closeWorkspaceBinding() = replay.close()

    @Test
    fun publishesTheExactRecordedTraceAndPinsTheReviewedCheckpoint() {
        val offered = reviewed.copy(captureReviewRevisions = mapOf("trace" to "trace-selection"))
        val terminal = observe(completion(), 0, offered)
        val result = (terminal.terminal as Result.Success).value
        assertEquals(OperationPhase.COMPLETED, terminal.phase)
        assertEquals(file.toUri(), result.artefact.uri)
        assertEquals(artefactDigest(file), result.artefact.identity)
        assertEquals(reviewed.sequence, result.observationSequence)
        assertEquals(reviewed.revision, result.observationRevision)
        assertEquals(listOf(result.artefact), terminal.outputs)
        val request = replay.payload(0)
        val reference = request.required("observation")
        assertEquals(generation, sdkIdeText(reference, "ownerGeneration"))
        assertEquals(reviewed.sequence, reference.required("sequence").longValue())
        assertEquals("trace-selection", sdkIdeText(request.required("review"), "planRevision"))
        assertEquals(reviewed.revision, sdkIdeText(reference, "revision"))
    }

    @Test
    fun usesTheObservationRevisionWithAnSdkThatHasNoPerKindReview() {
        val terminal = observe(completion(), 0)
        val result = (terminal.terminal as Result.Success).value
        assertEquals("trace", result.kind)
        val request = replay.payload(0)
        assertFalse(request.has("observation"))
        assertEquals(reviewed.revision, sdkIdeText(request.required("review"), "planRevision"))
    }

    @ParameterizedTest
    @ValueSource(strings = ["failed", "cancelled"])
    fun preservesTheNativeFailureWithoutPublishingAReceipt(status: String) {
        val result = completion().put("status", status)
        result.remove("result")
        result
            .putArray(
                "diagnostics",
            ).addObject()
            .put("code", "RUNTIME_CAPTURE_FAILED")
            .put("message", "The trace could not be captured.")
        val outcome = observe(result, if (status == "cancelled") 130 else 1)
        assertTrue(outcome.outputs.isEmpty())
        assertEquals(
            if (status == "cancelled") OperationPhase.CANCELLED else OperationPhase.FAILED,
            outcome.phase,
        )
        assertEquals("RUNTIME_CAPTURE_FAILED", (outcome.terminal as Result.Failure).diagnostics.single().code)
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "binding", "kind", "profile", "sequence", "overflow sequence", "settings", "frame", "entity",
        ],
    )
    fun refusesEvidenceFromAnotherRuntimeCheckpoint(dimension: String) {
        val result = completion()
        val body = result.required("result") as ObjectNode
        val capture = body.required("receipt").required("runtimeCapture") as ObjectNode
        when (dimension) {
            "binding" -> (body.required("binding") as ObjectNode).put("processRef", "other")
            "kind" -> body.put("kind", "unreal-log")
            "profile" -> body.put("profileId", "other")
            "sequence" -> body.put("sequence", reviewed.sequence + 1)
            "overflow sequence" -> body.set<JsonNode>("sequence", sdkIdeJson.readTree("18446744073709551621"))
            "settings" -> (body.required("effectiveSettings") as ObjectNode).put("destinationId", "other")
            "frame" -> capture.put("frame", 8)
            else -> capture.put("entityId", "other")
        }
        val error = (observe(result, 0).terminal as Result.Failure).diagnostics.single()
        assertTrue(error.message.startsWith("Sarga returned"), error.message)
    }

    @ParameterizedTest
    @ValueSource(strings = ["id", "format", "operationId", "targetId", "dependency", "digest", "file"])
    fun refusesAReceiptThatDoesNotMatchTheSavedTrace(dimension: String) {
        val result = completion()
        val item = result.required("result").required("receipt") as ObjectNode
        val expected =
            when (dimension) {
                "digest", "file" -> "The runtime capture file does not match the SDK receipt."
                else -> "Sarga returned a receipt for a different runtime capture."
            }
        when (dimension) {
            "id" -> result.putArray("receiptIds").add("another")
            "dependency" -> item.putArray("dependencyReceiptIds").add("another")
            "digest" -> item.put("digest", "0".repeat(64))
            "file" -> Files.writeString(file, "changed")
            else -> item.put(dimension, "another")
        }
        val terminal = observe(result, 0)
        assertEquals(OperationPhase.FAILED, terminal.phase)
        assertEquals(expected, (terminal.terminal as Result.Failure).diagnostics.single().message)
        assertTrue(terminal.outputs.isEmpty())
    }

    private fun observe(
        terminal: ObjectNode,
        exit: Int,
        selection: RuntimeObservation = reviewed,
    ): OperationEvent<RuntimeCapture> {
        val operationId = sdkIdeText(record, "operationId")
        val accepted = sdkIdeJson.createObjectNode().put("status", "accepted").put("operationId", operationId)
        accepted
            .putObject("result")
            .put("operationId", operationId)
            .put("hostGeneration", generation)
            .put("admittedRevision", "recorded-checkpoint")
        replay.records("runtime.capture", listOf(accepted), 0)
        replay.records("operation.observe", listOf(terminal), exit)
        val operation = SdkOperation<RuntimeCapture>("capture") { capture.capture(selection, "trace", this) }
        return operation.events().use { it.toList().last() }
    }

    private fun completion(): ObjectNode {
        val id = sdkIdeText(record, "operationId")
        val result =
            sdkIdeJson
                .createObjectNode()
                .put("type", "terminal")
                .put("status", "ok")
                .put("operationId", id)
        result.putArray("receiptIds").add(sdkIdeText(record, "receiptId"))
        val body = result.putObject("result")
        val evidence = record.required("runtimeCapture")
        val observation = evidence.required("observation")
        for (field in listOf("binding", "sequence", "profileId")) {
            body.set<JsonNode>(field, observation.required(field))
        }
        body.put("kind", sdkIdeText(evidence, "kind"))
        body.set<JsonNode>("effectiveSettings", evidence.required("effectiveSettings").deepCopy<ObjectNode>())
        body.set<JsonNode>("receipt", record.deepCopy())
        return result
    }
}
