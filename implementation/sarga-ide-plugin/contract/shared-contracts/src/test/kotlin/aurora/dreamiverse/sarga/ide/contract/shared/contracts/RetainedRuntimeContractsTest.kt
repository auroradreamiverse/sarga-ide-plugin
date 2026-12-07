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

    @Test
    fun keepsBeaconInstallReceiptsBoundToTheSelectedDestination() {
        // These are the SDK install observations from the BeaconRun iPhone-on-Mac and Android tablet runs.
        val tablet =
            InstallReceipt(
                "cede1e19-b97b-468f-bcba-9e7575e9c49a.install",
                "7429b814-841d-428a-b8c5-fd8704da4f51.stage.1",
                "abfa69b5717200ca8fa7e666ad9d573da27a3809d125d3d032468a1f27ea4ba9",
                ":beacon-package",
                "client",
                "android:avd:sarga-tablet",
                "com.YourCompany.BeaconRun",
                "emulator-5554",
            )
        val apple =
            InstallReceipt(
                "f358bd94-3607-4ecc-ba98-bafebc9c1279.install",
                "f62bc9fd-81f6-47dd-94c5-ca9d548da206.stage.1",
                "85588cf07242b1ba37ee5027e32ed5bd2970f3bc3fdd507d44cd4a6308ddb178",
                ":beacon-package",
                "client",
                "apple:mac:designed-for-iphone",
                "com.auroradreamiverse.beaconrun.phonequalification",
                "local-mac",
            )
        val restored = wire.fromJson(wire.toJson(arrayOf(tablet, apple)), Array<InstallReceipt>::class.java)
        val selected = restored.single { it.destinationId == "android:avd:sarga-tablet" }
        val prior = restored.single { it.destinationId == "apple:mac:designed-for-iphone" }
        assertEquals(":beacon-package", selected.entryId)
        assertEquals("client", selected.roleId)
        assertEquals(selected.entryId, prior.entryId)
        assertEquals(selected.roleId, prior.roleId)
        assertEquals(tablet.applicationId, selected.applicationId)
        assertEquals("emulator-5554", selected.nativeDeviceId)
        assertEquals("local-mac", prior.nativeDeviceId)
        assertNotEquals(selected.receiptId, prior.receiptId)
        assertNotEquals(selected.buildReceiptId, prior.buildReceiptId)
        assertNotEquals(selected.inputDigest, prior.inputDigest)
    }

    @Test
    fun preservesTheCourseDebugStopAfterReopeningOrderedCheckpoints() {
        val events =
            arrayOf(
                DebugCheckpoint(1, "configuration", "execution", null, null, null, emptyList()),
                DebugCheckpoint(2, "continued", "native", null, null, null, emptyList()),
                DebugCheckpoint(3, "stopped", "native", null, null, null, emptyList()),
            )
        val restored = wire.fromJson(wire.toJson(events), Array<DebugCheckpoint>::class.java)
        assertEquals(listOf(1L, 2L, 3L), restored.map { it.sequence })
        assertEquals(listOf("configuration", "continued", "stopped"), restored.map { it.kind })
        assertEquals("execution", restored.first().boundary)
        val stop = restored.last { it.kind == "stopped" }
        assertEquals("native", stop.boundary)
        assertNull(stop.invocation)
        assertNull(stop.stage)
        assertNull(stop.phase)
        assertTrue(stop.sources.isEmpty())
    }

    @Test
    fun distinguishesNativeFrameScopesAndGeneratedSourceAtTheCourseStop() {
        val scopes =
            arrayOf(DebugScope("524288", "Locals", "locals", "1"), DebugScope("524288", "Globals", "Globals", "2"))
        val restoredScopes = wire.fromJson(wire.toJson(scopes), Array<DebugScope>::class.java)
        val locals = restoredScopes.single { it.name == "Locals" }
        val globals = restoredScopes.single { it.name == "Globals" }
        assertEquals("524288", locals.frameId)
        assertEquals(locals.frameId, globals.frameId)
        assertEquals("locals", locals.category)
        assertEquals("1", locals.reference)
        assertEquals("2", globals.reference)
        val evidence =
            DebugSourceEvidence("139afc19-d4c1-429a-b560-b043672a31a7", "92774", null, 20, 20, null, null, null)
        val restored = wire.fromJson(wire.toJson(evidence), DebugSourceEvidence::class.java)
        assertEquals(evidence.unitId, restored.unitId)
        assertEquals("92774", restored.nativeInputId)
        assertEquals(20, restored.firstLine)
        assertEquals(20, restored.lastLine)
        assertNull(restored.generatedDigest)
        assertNull(restored.authoredFile)
        assertNull(restored.authoredLine)
        assertNull(restored.authoredColumn)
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
