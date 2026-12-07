package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.InspectionQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkRunReview
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkRuntimeBinding
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.ObjectNode
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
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
import java.nio.file.Files
import java.nio.file.Path

class SdkRuntimeObservationTest {
    @TempDir
    lateinit var root: Path

    private lateinit var project: Path
    private lateinit var sdk: Path
    private lateinit var workspace: WorkspaceRef
    private lateinit var graph: String
    private lateinit var channel: SdkConnection

    @BeforeEach
    fun bindToTheSelectedProject() {
        project = root.toRealPath()
        sdk = project.resolve("sarga")
        workspace = WorkspaceRef("runtime-observation", project.toUri(), 1)
        val declared = Files.writeString(project.resolve("sarga.project.json"), """{"targets":[{"id":":main"}]}""")
        graph = artefactDigest(declared)
        channel = SdkConnection(sdk, workspace, "runtime-sdk", emptySet(), emptySet())
    }

    @AfterEach
    fun closeWorkspaceBinding() = channel.close()

    @Test
    fun readsTheRecordedCourseProcessAndRetainedInsightsOption() {
        val sample = recorded("/sdk-batch/course-runtime-observation.json")
        val (query, selected) = selection(sample)
        val result = selected.decode(query, query.topics, sample)
        assertEquals("recorded", result.mode)
        assertEquals("/Game/Course", result.world)
        assertEquals(query.run.processId, result.values.single { it.name == "processRef" }.display)
        val insights = result.captureOptions.single()
        assertEquals("unreal-insights.open", insights.id)
        assertEquals("retained", insights.selectionMode)
        assertTrue(result.captureKinds.isEmpty())
        assertNull(result.captureReviewRevisions)
    }

    @ParameterizedTest
    @ValueSource(strings = ["0", "-1", "1.5", "9223372036854775808", "\"7\""])
    fun refusesACourseCheckpointWithoutAPositiveExactSequence(sequence: String) {
        val sample = recorded("/sdk-batch/course-runtime-observation.json")
        val (query, selected) = selection(sample)
        sample.set<JsonNode>("sequence", sdkIdeJson.readTree(sequence))

        val failure =
            assertThrows(IllegalArgumentException::class.java) {
                selected.decode(query, query.topics, sample)
            }
        assertEquals("Sarga returned a different runtime observation.", failure.message)
    }

    @Test
    fun preservesExactIntegerValuesAlongsideNativeCourseTextValues() {
        val sample = recorded("/sdk-batch/course-runtime-observation.json")
        val (query, selected) = selection(sample)
        (sample.required("values") as ObjectNode).put("overlapCount", Long.MAX_VALUE)

        val result = selected.decode(query, query.topics, sample)
        val counter = result.values.single { it.name == "overlapCount" }
        assertEquals("integer", counter.type)
        assertEquals(Long.MAX_VALUE.toString(), counter.display)
        assertEquals(query.run.processId, result.values.single { it.name == "processRef" }.display)
    }

    @ParameterizedTest
    @ValueSource(strings = ["true", "1.25", "null", """{"unreviewed":"value"}"""])
    fun declinesUnsupportedValuesInsteadOfShowingACoercedCourseCheckpoint(value: String) {
        val sample = recorded("/sdk-batch/course-runtime-observation.json")
        val (query, selected) = selection(sample)
        (sample.required("values") as ObjectNode).set<JsonNode>("overlapCount", sdkIdeJson.readTree(value))

        val failure =
            assertThrows(IllegalArgumentException::class.java) {
                selected.decode(query, query.topics, sample)
            }
        assertEquals("Sarga returned an unsupported checkpoint value.", failure.message)
    }

    @Test
    fun retainsLiveLotusProcessAndAdvertisesTheOriginalTraceCapability() {
        val sample = recorded("/sdk-runtime-replies/lotus-live-observation.json")
        val (query, selected) = selection(sample)
        val result = selected.decode(query, query.topics, sample)
        assertEquals("live", result.mode)
        assertEquals("local-jvm", result.profile)
        assertEquals("local-desktop", result.settings.getValue("destinationId"))
        assertEquals(listOf("trace"), result.captureKinds)
        val entity = selected.decode(query.copy(entity = "ring-petal"), query.topics, sample)
        assertTrue(entity.captureKinds.isEmpty())
        assertEquals(query.topics, result.availableTopics)
        val refused = selected.read(query.copy(topics = setOf("unqualified-topic"))) as Result.Failure
        assertEquals("sdk.runtime-topic", refused.diagnostics.single().code)
    }

    @ParameterizedTest
    @EnabledOnOs(OS.LINUX, OS.MAC)
    @ValueSource(
        strings = [
            "exact frame", "different frame", "foreign owner",
            "different revision", "different sequence", "text sequence",
        ],
    )
    fun exposesACaptureReviewOnlyForTheRequestedFrameAndObservation(scenario: String) {
        val sample = recorded("/sdk-batch/course-runtime-observation.json").put("mode", "live")
        val reference = sample.required("observation") as ObjectNode
        reference.put("ownerGeneration", "owner")
        val option = sample.items("captureOptions").single() as ObjectNode
        option
            .put(
                "id",
                "unreal-frame",
            ).put("format", "sarga-unreal-frame")
            .put("selectionMode", "live")
            .put("frame", 8)
        when (scenario) {
            "different frame" -> option.put("frame", 9)
            "foreign owner" -> reference.put("ownerGeneration", "previous-host")
            "different revision" -> reference.put("revision", "previous-checkpoint")
            "different sequence" -> reference.put("sequence", sample.debugLong("sequence") + 1)
            "text sequence" -> reference.put("sequence", sample.debugLong("sequence").toString())
        }
        SdkRequestReplay(root, "course").use { wire ->
            val (query, selected) = selection(sample, wire.requests, "course")
            val request =
                query.copy(
                    entity = "BeaconActor",
                    captureFrame = 8,
                    observedAt = sample.debugLong("sequence"),
                )
            wire.respond("runtime.inspect", sample)
            if (scenario == "exact frame") {
                val observation = selected.read(request).presentationValue()
                assertEquals(8L, observation.captureOptions.single().frame)
                assertEquals(listOf("unreal-frame"), observation.captureKinds)
                assertEquals(
                    option.requiredText("reviewRevision"),
                    observation.captureReviewRevisions?.get("unreal-frame"),
                )
                assertEquals(request.entity, observation.entity)
            } else {
                val rejected = assertThrows(IllegalArgumentException::class.java) { selected.read(request) }
                val expected =
                    if (scenario == "different frame") {
                        "Sarga reviewed a different capture or frame."
                    } else {
                        "Sarga reviewed a different runtime checkpoint or owner."
                    }
                assertEquals(expected, rejected.message)
            }
            val payload = wire.payload(0)
            assertEquals(request.entity, payload.requiredText("entityId"))
            assertEquals(8L, payload.long("captureFrame"))
            assertEquals(request.observedAt, payload.long("observationSequence"))
        }
    }

    @ParameterizedTest
    @CsvSource(
        "'', trace|unreal-log",
        "'bookmark,log', trace|unreal-log|unreal-insights",
        "'bookmark,frame,log,screenshot', trace|unreal-log|unreal-insights|unreal-frame",
    )
    fun keepsLegacyCourseCapturesWithinTheSelectedDesktopTraceProfile(
        channels: String,
        expected: String,
    ) {
        val sample = recorded("/sdk-batch/course-runtime-observation.json")
        sample.put("mode", "live").remove("captureOptions")
        val settings = sample.required("effectiveSettings") as ObjectNode
        if (channels.isEmpty()) {
            settings.remove("unrealTraceChannels")
        } else {
            settings.put("unrealTraceChannels", channels)
        }
        val (query, selected) = selection(sample)

        val result = selected.decode(query, query.topics, sample)
        assertEquals(expected.split('|'), result.captureKinds)
        assertEquals("/Game/Course", result.world)
        assertNull(result.captureReviewRevisions)
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "mode", "ordinal", "overflow ordinal", "profile", "destination", "build",
            "topics", "foreign run", "values", "unsupported value", "settings",
        ],
    )
    fun refusesAResponseForAnotherObservationOrCorruptedValue(dimension: String) {
        val sample = recorded("/sdk-batch/course-runtime-observation.json")
        val (query, selected) = selection(sample)
        val altered = sample.deepCopy()
        val settings = altered.required("effectiveSettings") as ObjectNode
        when (dimension) {
            "mode" -> altered.put("mode", "live")
            "ordinal" -> altered.put("sequence", 0)
            "overflow ordinal" -> altered.set<JsonNode>("sequence", sdkIdeJson.readTree("18446744073709551621"))
            "profile" -> altered.put("profileId", "other")
            "destination" -> settings.put("destinationId", "other")
            "build" -> settings.put("buildDigest", "other")
            "topics" -> altered.putArray("topics").add("world")
            "foreign run" -> (altered.required("binding") as ObjectNode).put("runId", "another-run")
            "values" -> altered.putArray("values")
            "unsupported value" -> (altered.required("values") as ObjectNode).put("processRef", false)
            else -> settings.put("buildDigest", false)
        }
        assertThrows(IllegalArgumentException::class.java) { selected.decode(query, query.topics, altered) }
    }

    @Test
    fun rejectsTheRightRunAtADifferentCheckpoint() {
        val sample = recorded("/sdk-batch/course-runtime-observation.json")
        val (query, selected) = selection(sample)
        val wrongCheckpoint = query.copy(observedAt = sample.debugLong("sequence") + 1)
        assertThrows(IllegalArgumentException::class.java) { selected.decode(wrongCheckpoint, query.topics, sample) }
    }

    @Test
    @EnabledOnOs(OS.LINUX, OS.MAC)
    fun opensTheExactCourseReceiptBeforeRequestingItsSavedCheckpoint() {
        val sample = recorded("/sdk-batch/course-runtime-observation.json")
        val opened = recorded("/sdk-runtime-replies/course-insights-receipt.json")
        val receipt = opened.required("receipt")
        SdkRequestReplay(root, "course").use { wire ->
            val (query, selected) = selection(sample, wire.requests, "course")
            val saved =
                query.copy(
                    recordedReceiptId = sdkIdeText(receipt, "receiptId"),
                    recordedReceiptDigest = sdkIdeText(receipt, "digest"),
                    observedAt = sample.debugLong("sequence"),
                )
            wire.respond("receipts.open", opened)
            wire.respond("runtime.inspect", sample)

            val observation = (selected.read(saved) as Result.Success).value

            assertEquals("recorded", observation.mode)
            assertEquals(saved.observedAt, observation.sequence)
            assertEquals(saved.recordedReceiptId, wire.payload(0).sdkText("receiptId"))
            assertEquals(saved.recordedReceiptDigest, wire.payload(0).sdkText("expectedDigest"))
            assertEquals(saved.recordedReceiptId, wire.payload(1).sdkText("recordedReceiptId"))
            assertEquals(saved.observedAt, wire.payload(1).debugLong("observationSequence"))
        }
    }

    @ParameterizedTest
    @EnabledOnOs(OS.LINUX, OS.MAC)
    @ValueSource(strings = ["availability", "receipt", "digest", "target"])
    fun refusesChangedSavedReceiptEvidenceBeforeInspectingTheCourse(dimension: String) {
        val sample = recorded("/sdk-batch/course-runtime-observation.json")
        val opened = recorded("/sdk-runtime-replies/course-insights-receipt.json")
        val receipt = opened.required("receipt") as ObjectNode
        SdkRequestReplay(root, "course").use { wire ->
            val (query, selected) = selection(sample, wire.requests, "course")
            val saved =
                query.copy(
                    recordedReceiptId = sdkIdeText(receipt, "receiptId"),
                    recordedReceiptDigest = sdkIdeText(receipt, "digest"),
                )
            when (dimension) {
                "availability" -> opened.put("availability", "stale")
                "receipt" -> receipt.put("receiptId", "different-receipt")
                "digest" -> receipt.put("digest", "a".repeat(64))
                else -> receipt.put("targetId", ":other-course")
            }
            wire.respond("receipts.open", opened)

            val error = assertThrows(IllegalArgumentException::class.java) { selected.read(saved) }

            assertEquals("Sarga opened a different saved runtime receipt.", error.message)
            assertEquals(1L, wire.requestCount())
        }
    }

    @Test
    @EnabledOnOs(OS.LINUX, OS.MAC)
    fun preservesDenialsAtBothRuntimeBoundaries() {
        val sample = recorded("/sdk-batch/course-runtime-observation.json")
        val opened = recorded("/sdk-runtime-replies/course-insights-receipt.json")
        val receipt = opened.required("receipt")
        SdkRequestReplay(root, "course").use { wire ->
            val (query, selected) = selection(sample, wire.requests, "course")
            val saved =
                query.copy(
                    recordedReceiptId = sdkIdeText(receipt, "receiptId"),
                    recordedReceiptDigest = sdkIdeText(receipt, "digest"),
                )
            val missing = selected.read(saved.copy(recordedReceiptId = "")) as Result.Failure
            assertEquals("sdk.runtime-receipt", missing.diagnostics.single().code)
            assertEquals(0L, wire.requestCount())
            wire.fail("receipts.open", "RECEIPT_NOT_AVAILABLE")
            val missingContents = selected.read(saved) as Result.Failure
            assertEquals("RECEIPT_NOT_AVAILABLE", missingContents.diagnostics.single().code)
            assertEquals(1L, wire.requestCount())
            wire.respond("receipts.open", opened)
            wire.fail("runtime.inspect", "RUNTIME_OBSERVATION_STALE")
            val stale = selected.read(saved) as Result.Failure
            assertEquals("RUNTIME_OBSERVATION_STALE", stale.diagnostics.single().code)
            assertEquals(3L, wire.requestCount())
        }
    }

    private fun selection(
        sample: ObjectNode,
        requests: SdkIdeRequests? = null,
        targetId: String = "main",
    ): Pair<InspectionQuery, SdkRuntimeObservation> {
        val binding = sample.required("binding")
        val world = binding.path("worldId").textValue()
        val destination = sdkIdeText(binding, "destinationId")
        val role = sdkIdeText(binding, "roleId")
        val fingerprint = sdkIdeText(binding, "buildFingerprint")
        val target = TargetRef(workspace, ":", targetId, sdk.toString(), graph, SourceDialect.KOTLIN)
        val build =
            ArtefactRef(
                project.resolve("plan.jar").toUri(),
                "sarga-plan-archive",
                sdkIdeText(sample.required("effectiveSettings"), "buildDigest"),
                target,
                null,
                null,
            )
        val review =
            SdkRunReview(
                "vinyasa-57bae163-a8be-4e15-918e-dc8cc2c661b1",
                "owner",
                "sdk",
                graph,
                "review",
                "plan",
                fingerprint,
            )
        val run =
            RunRef(
                "runtime",
                build,
                destination,
                role,
                sdkIdeText(binding, "processRef"),
                nativeRunId = sdkIdeText(binding, "runId"),
                sdkReview = review,
                nativeBinding = SdkRuntimeBinding(fingerprint, destination, role, world),
            )
        val receipt = "retained-insights".takeIf { sample.path("mode").textValue() == "recorded" }
        val query =
            InspectionQuery(run, world, null, sample.strings("topics").toSet(), null, recordedReceiptId = receipt)
        val selected = SdkRunBinding(channel, run, world)
        return query to SdkRuntimeObservation(selected, requests ?: selected.requests)
    }

    private fun recorded(name: String): ObjectNode =
        checkNotNull(javaClass.getResourceAsStream(name)).use { sdkIdeJson.readTree(it) as ObjectNode }
}
