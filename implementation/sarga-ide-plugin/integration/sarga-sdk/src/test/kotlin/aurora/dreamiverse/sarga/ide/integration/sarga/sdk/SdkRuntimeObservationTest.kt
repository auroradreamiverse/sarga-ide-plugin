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
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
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

    private fun selection(sample: ObjectNode): Pair<InspectionQuery, SdkRuntimeObservation> {
        val binding = sample.required("binding")
        val world = binding.path("worldId").textValue()
        val destination = sdkIdeText(binding, "destinationId")
        val role = sdkIdeText(binding, "roleId")
        val fingerprint = sdkIdeText(binding, "buildFingerprint")
        val target = TargetRef(workspace, ":", "main", sdk.toString(), graph, SourceDialect.KOTLIN)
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
        return query to SdkRuntimeObservation(SdkRunBinding(channel, run, world))
    }

    private fun recorded(name: String): ObjectNode =
        checkNotNull(javaClass.getResourceAsStream(name)).use { sdkIdeJson.readTree(it) as ObjectNode }
}
