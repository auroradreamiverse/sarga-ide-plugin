package aurora.dreamiverse.sarga.ide.contract.shared.contracts

import com.google.gson.Gson
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

class RetainedRuntimeContractsTest {
    @TempDir
    lateinit var root: Path
    private val wire = Gson()

    @Test
    fun reopensTheCourseTraceWithTheRecordedWorldAndReceiptDigest() {
        val run = courseRun()
        val binding = checkNotNull(run.nativeBinding)
        val record = RuntimeGameRecord("process", 5, null, mapOf("processRef" to "89126"))
        val trace =
            ArtefactRef(
                root.resolve("Course.utrace").toUri(),
                "sarga-unreal-insights",
                "35293383450d32583bdf0393a053dbbafee8632f9cd730b7c6ed391c834e1570",
                null,
                "unreal-insights",
                null,
                receiptId = "c6d71dea-ad55-4b4d-b686-67752c9cdc34.unreal-insights",
                nativeOperationId = "c6d71dea-ad55-4b4d-b686-67752c9cdc34",
            )
        val reopen =
            InspectionQuery(
                run,
                binding.worldId,
                record.entity,
                setOf(record.topic),
                record.ordinal,
                recordedReceiptId = trace.receiptId,
                recordedReceiptDigest = trace.identity,
            )
        val restored = wire.fromJson(wire.toJson(reopen), InspectionQuery::class.java)
        val restoredRun = restored.run
        assertEquals(trace.receiptId, restored.recordedReceiptId)
        assertEquals(trace.identity, restored.recordedReceiptDigest)
        assertEquals(run.build, restoredRun.build)
        assertNotEquals(trace.identity, restoredRun.build.identity)
        assertEquals(run.nativeRunId, restoredRun.nativeRunId)
        assertEquals(binding.worldId, restored.world)
        assertEquals("/Game/Course", restored.world)
        assertEquals(restoredRun.destinationId, binding.destinationId)
        assertEquals("game", binding.roleId)
        assertNotEquals(restoredRun.role, binding.roleId)
        assertEquals(":course-play", restoredRun.entryId)
        assertNotEquals(restoredRun.build.identity, binding.buildFingerprint)
        assertEquals(record.values["processRef"], restoredRun.processId)
        assertEquals(record.ordinal, restored.observedAt)
        assertEquals(setOf("process"), restored.topics)
        assertNull(restored.captureFrame)
        assertNull(record.source)
    }

    @Test
    fun preservesTheRetainedInsightsReviewForTheSameCourseObservation() {
        val run = courseRun()
        val binding = checkNotNull(run.nativeBinding)
        val traceReview =
            RuntimeCaptureOption(
                "unreal-insights.open",
                "sarga-unreal-insights",
                "retained",
                "supported",
                "13d9b06d8d925c7a3786ad4a39bce46dd2b190db4f52ecb78740d67e900e63f1",
                emptyList(),
            )
        val observation =
            RuntimeObservation(
                run,
                binding.worldId,
                "recorded",
                5,
                emptyList(),
                settings =
                    mapOf(
                        "runtimeEventTimebase" to "native-log-byte-offset",
                        "buildDigest" to run.build.identity,
                    ),
                revision = "275ac3467378784a6073bec63976a1c4f9bcb1b277d0b7ff63d679d18089cda6",
                profile = "local-jvm",
                captureKinds = listOf(traceReview.id),
                captureReviewRevisions = mapOf(traceReview.id to checkNotNull(traceReview.reviewRevision)),
                availableTopics = setOf("process"),
                captureOptions = listOf(traceReview),
            )
        val restored = wire.fromJson(wire.toJson(observation), RuntimeObservation::class.java)
        val option = restored.captureOptions.single()
        assertEquals(observation.revision, restored.revision)
        assertEquals("recorded", restored.mode)
        assertEquals("local-jvm", restored.profile)
        assertEquals("native-log-byte-offset", restored.settings["runtimeEventTimebase"])
        assertEquals(restored.run.build.identity, restored.settings["buildDigest"])
        assertEquals(binding, restored.run.nativeBinding)
        assertEquals(setOf("process"), restored.availableTopics)
        assertEquals(traceReview.id, option.id)
        assertEquals("sarga-unreal-insights", option.format)
        assertTrue(option.id in restored.captureKinds)
        assertEquals(option.reviewRevision, restored.captureReviewRevisions?.get(option.id))
        assertEquals("retained", option.selectionMode)
        assertEquals("supported", option.state)
        assertNull(option.frame)
        assertTrue(option.prerequisites.isEmpty())
    }

    // Evidence from the SDK's retained Course Insights inspection and receipt.
    private fun courseRun(): RunRef {
        val nativeId = "95195c79-7440-4967-a3c2-12f61f1fa6b6"
        val binding =
            SdkRuntimeBinding(
                "60af02a983e632d7bc1519dba25b5e153bfbf12701225e6ea70934dd01fdac31",
                "desktop-standalone",
                "game",
                "/Game/Course",
            )
        val build =
            ArtefactRef(
                root.resolve("Course.sarga-plan").toUri(),
                "sarga-plan-archive",
                "541fe6a9afbe815222e0daae3030525da1fd577fabc488adc0909ab3890cc5f1",
                null,
                null,
                null,
            )
        return RunRef(
            nativeId,
            build,
            binding.destinationId,
            "main",
            "89126",
            nativeId,
            entryId = ":course-play",
            nativeBinding = binding,
        )
    }
}
