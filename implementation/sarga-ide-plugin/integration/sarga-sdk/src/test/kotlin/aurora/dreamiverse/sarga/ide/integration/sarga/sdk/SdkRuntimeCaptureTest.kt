package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CaptureRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.InspectionQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationEvent
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RuntimeCapture
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RuntimeCaptureOption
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
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration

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
        val progress = completion().put("type", "event").put("sequence", 1)
        progress
            .putArray("diagnostics")
            .addObject()
            .put("code", "RUNTIME_TRACE_WRITING")
            .put("message", "The Course runtime trace is being written.")
        val events = captureEvents(completion(), 0, offered, listOf(progress))
        val writing = events.single { it.stage == "trace" && it.diagnostics.isNotEmpty() }
        assertEquals(OperationPhase.RUNNING, writing.phase)
        assertEquals("RUNTIME_TRACE_WRITING", writing.diagnostics.single().code)
        assertTrue(writing.outputs.isEmpty())
        val terminal = events.last()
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
        val legacy = completion()
        (legacy.required("result").required("receipt") as ObjectNode).remove("runtimeCapture")
        val terminal = observe(legacy, 0)
        val result = (terminal.terminal as Result.Success).value
        assertEquals("trace", result.kind)
        assertEquals(reviewed.sequence, result.observationSequence)
        assertEquals(record.required("receiptId").textValue(), terminal.outputs.single().receiptId)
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
            "binding", "kind", "profile", "sequence", "fractional sequence", "overflow sequence",
            "settings", "frame", "entity",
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
            "fractional sequence" -> body.put("sequence", reviewed.sequence + 0.5)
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

    @ParameterizedTest
    @ValueSource(strings = ["missing", "null", "2", "1.5", "\"1\""])
    fun rejectsCaptureReceiptsOutsideTheSupportedFormatVersion(version: String) {
        val response = completion()
        val saved = response.required("result").required("receipt") as ObjectNode
        if (version == "missing") {
            saved.remove("formatVersion")
        } else {
            saved.set<JsonNode>("formatVersion", sdkIdeJson.readTree(version))
        }

        val terminal = observe(response, 0)

        assertEquals(OperationPhase.FAILED, terminal.phase)
        assertEquals(
            "Sarga returned a receipt for a different runtime capture.",
            (terminal.terminal as Result.Failure).diagnostics.single().message,
        )
        assertTrue(terminal.outputs.isEmpty())
    }

    @ParameterizedTest
    @ValueSource(strings = ["kind", "owner generation", "binding", "sequence", "revision", "profileId", "settings"])
    fun refusesAReceiptWhoseStoredObservationDiffersFromTheApprovedCapture(field: String) {
        val terminal = completion()
        val body = terminal.required("result")
        val evidence = body.required("receipt").required("runtimeCapture") as ObjectNode
        val observation = evidence.required("observation") as ObjectNode
        when (field) {
            "kind" -> evidence.put("kind", "unreal-log")
            "owner generation" -> observation.put("ownerGeneration", "other-owner")
            "binding" -> (observation.required("binding") as ObjectNode).put("processRef", "other-process")
            "sequence" -> observation.put("sequence", reviewed.sequence + 1)
            "revision" -> observation.put("revision", "other-observation")
            "profileId" -> observation.put("profileId", "other-profile")
            else -> (evidence.required("effectiveSettings") as ObjectNode).put("profileId", "other-profile")
        }
        val end = observe(terminal, 0)
        val rejected = end.terminal as Result.Failure
        val message =
            if (field == "binding") {
                "Sarga returned runtime evidence for a different build, process or role."
            } else {
                "Sarga returned a capture receipt for a different runtime observation."
            }
        assertEquals(message, rejected.diagnostics.single().message)
        assertTrue(end.outputs.isEmpty())
    }

    @Test
    fun requiresPersistedObservationMetadataForAnSdkOptionThatIssuedAReview() {
        val terminal = completion()
        (terminal.required("result").required("receipt") as ObjectNode).remove("runtimeCapture")
        val selected = reviewed.copy(captureReviewRevisions = mapOf("trace" to "trace-selection"))
        val end = observe(terminal, 0, selected)
        assertEquals(OperationPhase.FAILED, end.phase)
        assertTrue(end.outputs.isEmpty())
    }

    @ParameterizedTest
    @CsvSource(
        "approval,sdk.unapproved",
        "missing target,sdk.unapproved",
        "missing SDK run owner,sdk.unsupported",
        "duration,sdk.runtime-capture-kind",
        "saved receipt,sdk.runtime-capture-kind",
        "no review,sdk.runtime-capture-review",
        "changed kind,sdk.runtime-capture-kind",
        "option missing,sdk.runtime-capture-kind",
        "missing option revision,sdk.runtime-capture-kind",
        "missing selection revision,sdk.runtime-capture-kind",
    )
    fun refusesInvalidCaptureSelectionsBeforeAdmission(
        scenario: String,
        code: String,
    ) {
        val approved = reviewedRequest()
        val query = approved.query
        val pinned = checkNotNull(approved.reviewedObservation)
        val invalid =
            when (scenario) {
                "approval" -> {
                    approved.copy(grant = approved.grant.copy(trusted = false))
                }

                "missing target" -> {
                    val build = query.run.build.copy(target = null)
                    approved.copy(query = query.copy(run = query.run.copy(build = build)))
                }

                "missing SDK run owner" -> {
                    approved.copy(query = query.copy(run = query.run.copy(sdkReview = null)))
                }

                "duration" -> {
                    approved.copy(duration = Duration.ofSeconds(1))
                }

                "saved receipt" -> {
                    approved.copy(query = query.copy(recordedReceiptId = record.required("receiptId").textValue()))
                }

                "no review" -> {
                    approved.copy(reviewedObservation = null)
                }

                "changed kind" -> {
                    approved.copy(kind = "unreal-log")
                }

                "option missing" -> {
                    approved.copy(reviewedObservation = pinned.copy(captureOptions = emptyList()))
                }

                "missing option revision" -> {
                    val option = pinned.captureOptions.single().copy(reviewRevision = null)
                    approved.copy(reviewedObservation = pinned.copy(captureOptions = listOf(option)))
                }

                else -> {
                    approved.copy(reviewedObservation = pinned.copy(captureReviewRevisions = emptyMap()))
                }
            }
        assertCaptureRejected(invalid, code)
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "saved observation", "different run", "changed sequence", "different world", "different entity",
            "unreviewed frame", "missing observation revision", "missing observation profile", "changed settings",
        ],
    )
    fun requiresTheReviewedLiveCheckpointAndSettings(scenario: String) {
        val approved = reviewedRequest()
        val query = approved.query
        val pinned = checkNotNull(approved.reviewedObservation)
        val invalid =
            when (scenario) {
                "saved observation" -> {
                    approved.copy(reviewedObservation = pinned.copy(mode = "recorded"))
                }

                "different run" -> {
                    val otherRun = query.run.copy(destinationId = "other-device")
                    approved.copy(reviewedObservation = pinned.copy(run = otherRun))
                }

                "changed sequence" -> {
                    approved.copy(query = query.copy(observedAt = reviewed.sequence + 1))
                }

                "different world" -> {
                    approved.copy(query = query.copy(world = "CoursePreview"))
                }

                "different entity" -> {
                    approved.copy(query = query.copy(entity = "Course.StartPoint"))
                }

                "unreviewed frame" -> {
                    approved.copy(query = query.copy(captureFrame = 8))
                }

                "missing observation revision" -> {
                    approved.copy(reviewedObservation = pinned.copy(revision = null))
                }

                "missing observation profile" -> {
                    approved.copy(reviewedObservation = pinned.copy(profile = null))
                }

                else -> {
                    approved.copy(reviewedObservation = pinned.copy(settings = pinned.settings - "buildDigest"))
                }
            }
        assertCaptureRejected(invalid, "sdk.runtime-capture-review")
    }

    private fun assertCaptureRejected(
        request: CaptureRequest,
        code: String,
    ) {
        val inspection = SdkNativeInspection(replay.channel)
        val end = inspection.capture(request).events().use { it.toList().last() }
        assertEquals(OperationPhase.FAILED, end.phase)
        assertEquals(code, (end.terminal as Result.Failure).diagnostics.single().code)
        assertTrue(end.outputs.isEmpty())
        assertEquals(0L, replay.requestCount())
    }

    @Test
    fun forwardsAnExpiredOptionReviewAndPreservesTheSdkStaleDiagnostic() {
        val approved = reviewedRequest()
        val expired =
            checkNotNull(approved.reviewedObservation).copy(captureReviewRevisions = mapOf("trace" to "earlier-review"))
        replay.fail("runtime.capture", "RUNTIME_OBSERVATION_STALE")
        val end =
            SdkNativeInspection(replay.channel)
                .capture(approved.copy(reviewedObservation = expired))
                .events()
                .use { it.toList().last() }
        assertEquals(OperationPhase.FAILED, end.phase)
        assertEquals("RUNTIME_OBSERVATION_STALE", (end.terminal as Result.Failure).diagnostics.single().code)
        assertEquals("earlier-review", sdkIdeText(replay.payload(0).required("review"), "planRevision"))
        assertTrue(end.outputs.isEmpty())
    }

    @Test
    fun preservesTheSelectedNativeCapturePrerequisiteBeforeAdmission() {
        val approved = reviewedRequest()
        val pinned = checkNotNull(approved.reviewedObservation)
        val unavailable =
            sdkDiagnostic("UNREAL_CAPTURE_UNAVAILABLE", "The selected Course role cannot capture a trace.")
        val disabled =
            pinned.captureOptions.single().copy(
                state = "unsupported",
                reviewRevision = null,
                prerequisites = listOf(unavailable),
            )
        val unqualified = pinned.copy(captureKinds = emptyList(), captureOptions = listOf(disabled))
        val end =
            SdkNativeInspection(replay.channel)
                .capture(approved.copy(reviewedObservation = unqualified))
                .events()
                .use { it.toList().last() }
        assertEquals(OperationPhase.FAILED, end.phase)
        assertEquals(listOf(unavailable), (end.terminal as Result.Failure).diagnostics)
        assertTrue(end.outputs.isEmpty())
        assertEquals(0L, replay.requestCount())
    }

    @Test
    fun reopensTheSavedTraceInAFreshHostUsingItsDigestAndObservation() {
        replay.announceSession(generation)
        val inspection = SdkNativeInspection(replay.channel)
        val query = savedQuery()
        replay.respond("receipts.open", savedReceipt())
        replay.respond("runtime.inspect", sdkPipelineFixture("course-trace.json"))
        val observation = (inspection.inspect(query) as Result.Success).value
        assertEquals("recorded", observation.mode)
        assertEquals(reviewed.run, observation.run)
        assertEquals(reviewed.sequence, observation.sequence)
        assertEquals(file.toUri().toASCIIString(), sdkIdeText(savedReceipt(), "contentUri"))
        assertEquals(query.recordedReceiptDigest, sdkIdeText(replay.payload(0), "expectedDigest"))
        assertEquals(query.recordedReceiptId, sdkIdeText(replay.payload(1), "recordedReceiptId"))
        assertEquals(query.topics.sorted(), replay.payload(1).strings("topics"))
    }

    @ParameterizedTest
    @CsvSource(
        "no receipt,sdk.runtime-receipt",
        "provider failure,RECEIPT_DIGEST_MISMATCH",
        "different target,sdk.runtime-inspection",
        "different digest,sdk.runtime-inspection",
        "different receipt,sdk.runtime-inspection",
        "replaced file,sdk.runtime-inspection",
    )
    fun refusesAnUnverifiedTraceBeforeInspectingItsRecords(
        scenario: String,
        code: String,
    ) {
        replay.announceSession(generation)
        val inspection = SdkNativeInspection(replay.channel)
        val query = savedQuery()
        val opened = savedReceipt()
        val returned = opened.required("receipt") as ObjectNode
        when (scenario) {
            "different target" -> returned.put("targetId", ":other")
            "different digest" -> returned.put("digest", "0".repeat(64))
            "different receipt" -> returned.put("receiptId", "other")
            "replaced file" -> opened.put("availability", "replaced")
        }
        when (scenario) {
            "no receipt" -> Unit
            "provider failure" -> replay.fail("receipts.open", code)
            else -> replay.respond("receipts.open", opened)
        }
        val selection = if (scenario == "no receipt") query.copy(recordedReceiptId = null) else query
        val rejected = inspection.inspect(selection) as Result.Failure
        assertEquals(code, rejected.diagnostics.single().code)
        assertEquals(if (scenario == "no receipt") 0L else 1L, replay.requestCount())
    }

    @Test
    fun requiresAnSdkRunOwnerBeforeUsingLiveInspectionOrAViewer() {
        val inspection = SdkNativeInspection(replay.channel)
        val approved = reviewedRequest()
        val legacy = approved.query.run.copy(sdkReview = null)
        val query = approved.query.copy(run = legacy)
        val read = inspection.inspect(query) as Result.Failure
        val native = inspection.openNative(legacy, "unreal-insights.open", approved.grant) as Result.Failure
        val terminal = inspection.capture(approved.copy(query = query)).events().use { it.toList().last() }
        assertEquals("sdk.unsupported", read.diagnostics.single().code)
        assertEquals("sdk.unsupported", native.diagnostics.single().code)
        assertEquals("sdk.unsupported", (terminal.terminal as Result.Failure).diagnostics.single().code)
        assertEquals(0L, replay.requestCount())
    }

    @ParameterizedTest
    @ValueSource(strings = ["valid review", "wrong owner", "wrong profile", "wrong revision", "wrong sequence"])
    fun pinsLiveCaptureChoicesToTheirSdkObservation(scenario: String) {
        val approved = reviewedRequest()
        val record = sdkPipelineFixture("course-trace.json").deepCopy<ObjectNode>()
        record.put("mode", "live")
        record
            .putArray("captureOptions")
            .addObject()
            .put("id", "trace")
            .put("format", RUNTIME_TRACE_FORMAT)
            .put("version", 1)
            .put("selectionMode", "retained")
            .put("state", "supported")
            .put("reviewRevision", "trace-review")
            .putArray("prerequisites")
        val owner = record.required("observation") as ObjectNode
        when (scenario) {
            "wrong owner" -> owner.put("ownerGeneration", "other-owner")
            "wrong profile" -> owner.put("profileId", "other-profile")
            "wrong revision" -> owner.put("revision", "other-revision")
            "wrong sequence" -> owner.put("sequence", reviewed.sequence + 1)
        }
        replay.respond("runtime.inspect", record)
        val selected = approved.query.copy(topics = record.strings("topics").toSet())
        val result = SdkNativeInspection(replay.channel).inspect(selected)
        if (scenario == "valid review") {
            val observation = (result as Result.Success).value
            assertEquals(mapOf("trace" to "trace-review"), observation.captureReviewRevisions)
            assertEquals(listOf("trace"), observation.captureKinds)
        } else {
            val rejected = result as Result.Failure
            assertEquals(
                "Sarga reviewed a different runtime checkpoint or owner.",
                rejected.diagnostics.single().message,
            )
        }
        assertEquals(1L, replay.requestCount())
    }

    @ParameterizedTest
    @ValueSource(
        strings = ["copy outside capture directory", "alias in capture directory", "directory instead of file"],
    )
    fun rejectsAnSdkCaptureLocatorEvenWhenItPreservesTheTraceIdentity(location: String) {
        val terminal = completion()
        val evidence = terminal.required("result").required("receipt") as ObjectNode
        val candidate =
            when (location) {
                "copy outside capture directory" -> Files.copy(file, replay.scope.root.resolve("course-trace.json"))
                "alias in capture directory" -> Files.createSymbolicLink(file.resolveSibling("alias.json"), file)
                else -> Files.createDirectory(file.resolveSibling("trace-directory"))
            }
        evidence.put("uri", candidate.toUri().toASCIIString())

        val event = observe(terminal, 0)

        assertEquals(OperationPhase.FAILED, event.phase)
        assertTrue(event.outputs.isEmpty())
        assertEquals(
            "The runtime capture file does not match the SDK receipt.",
            (event.terminal as Result.Failure).diagnostics.single().message,
        )
    }

    private fun reviewedRequest(): CaptureRequest {
        val query = InspectionQuery(reviewed.run, reviewed.world, null, setOf("process"), reviewed.sequence)
        val grant =
            ActionGrant(
                replay.target.workspace,
                "inspection.capture",
                true,
                replay.target.graphFingerprint,
                "Save Course trace",
            )
        val trace =
            RuntimeCaptureOption("trace", RUNTIME_TRACE_FORMAT, "retained", "supported", "trace-review", emptyList())
        val pinned =
            reviewed.copy(
                captureKinds = listOf("trace"),
                captureOptions = listOf(trace),
                captureReviewRevisions = mapOf("trace" to "trace-review"),
            )
        return CaptureRequest(query, "trace", null, grant, pinned)
    }

    private fun savedQuery(): InspectionQuery =
        InspectionQuery(
            reviewed.run,
            reviewed.world,
            reviewed.entity,
            sdkPipelineFixture("course-trace.json").strings("topics").toSet(),
            reviewed.sequence,
            recordedReceiptId = sdkIdeText(record, "receiptId"),
            recordedReceiptDigest = sdkIdeText(record, "digest"),
        )

    private fun savedReceipt(): ObjectNode =
        sdkIdeJson
            .createObjectNode()
            .put("availability", "current")
            .put("contentUri", file.toUri().toASCIIString())
            .set("receipt", record.deepCopy())

    private fun observe(
        terminal: ObjectNode,
        exit: Int,
        selection: RuntimeObservation = reviewed,
    ): OperationEvent<RuntimeCapture> = captureEvents(terminal, exit, selection).last()

    private fun captureEvents(
        terminal: ObjectNode,
        exit: Int,
        selection: RuntimeObservation = reviewed,
        progress: List<JsonNode> = emptyList(),
    ): List<OperationEvent<RuntimeCapture>> {
        val operationId = sdkIdeText(record, "operationId")
        val accepted = sdkIdeJson.createObjectNode().put("status", "accepted").put("operationId", operationId)
        accepted
            .putObject("result")
            .put("operationId", operationId)
            .put("hostGeneration", generation)
            .put("admittedRevision", "recorded-checkpoint")
        replay.records("runtime.capture", listOf(accepted), 0)
        replay.records("operation.observe", progress + listOf(terminal), exit)
        val operation = SdkOperation<RuntimeCapture>("capture") { capture.capture(selection, "trace", this) }
        return operation.events().use { it.toList() }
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
