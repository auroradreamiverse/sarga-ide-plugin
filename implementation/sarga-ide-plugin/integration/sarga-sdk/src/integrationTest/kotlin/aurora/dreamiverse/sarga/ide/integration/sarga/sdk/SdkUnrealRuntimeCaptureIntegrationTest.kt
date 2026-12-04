package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CaptureRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.InspectionQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import java.nio.file.Path

@EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
@EnabledIfEnvironmentVariable(named = "SARGA_UNREAL_COURSE_PROJECT", matches = ".+")
@EnabledOnOs(OS.MAC, architectures = ["aarch64"])
@Timeout(COURSE_DEBUG_TIMEOUT)
class SdkUnrealRuntimeCaptureIntegrationTest {
    @Test
    @EnabledIfEnvironmentVariable(named = "SARGA_UNREAL_TRACE_PROJECT", matches = ".+")
    @EnabledIfEnvironmentVariable(named = "SARGA_UNREAL_INSIGHTS_RECEIPT", matches = ".+")
    fun opensTheOriginalSavedInsightsTraceInANewSdkHost() {
        val fixture = SdkCourseDebugFixture("SARGA_UNREAL_TRACE_PROJECT")
        val id = System.getenv("SARGA_UNREAL_INSIGHTS_RECEIPT")
        SargaSdkAdapter().use { reopened ->
            val artefacts = courseValue(reopened.bind(fixture.target)).artefacts
            val query = ArtefactQuery(fixture.target, "sarga-unreal-insights", null, null)
            val receipts = courseValue(artefacts.browse(query))
            val exact = receipts.items.single { it.ref.receiptId == id }.ref
            val grant = fixture.grant("inspection.open-native").copy(selectionFingerprint = exact.identity)
            val locator = courseValue(reopened.openSavedInsights(exact, grant))
            assertEquals(exact.identity, sdkFixtureDigest(Path.of(locator)))
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "SARGA_UNREAL_MEDIA_PROJECT", matches = ".+")
    fun reopensTheExactOrderedGameFactsInAFreshSdkSession() {
        val fixture = SdkCourseDebugFixture("SARGA_UNREAL_MEDIA_PROJECT")
        val topics = setOf("world", "gameplay", "replication", "source")
        SargaSdkAdapter().use { runner ->
            val launch = fixture.launch(fixture.archive(runner)).copy(destinationId = "desktop-standalone")
            fixture.inspectRun(runner, launch) { run ->
                val query = InspectionQuery(run, null, null, topics, null)
                val live = courseValue(runner.inspect(query))
                assertTrue(live.availableTopics.containsAll(setOf("world", "gameplay", "replication")))
                assertTrue(live.gameRecords.zipWithNext().all { (left, right) -> left.ordinal < right.ordinal })
                assertTrue(
                    live.gameRecords.any { it.topic == "gameplay" && it.values.getValue("message").isNotBlank() },
                )
                assertTrue(live.gameRecords.any { it.topic == "replication" && it.source != null })
                val exact = query.copy(observedAt = live.sequence)
                val capture = CaptureRequest(exact, "trace", null, fixture.grant("inspection.capture"), live)
                val saved = courseValue(courseTerminal(runner.capture(capture)))
                SargaSdkAdapter().use { reopened ->
                    val retained =
                        courseValue(reopened.inspect(exact.copy(recordedReceiptId = saved.artefact.receiptId)))
                    assertEquals("saved", retained.availability)
                    assertEquals("recorded", retained.mode)
                    assertEquals(live.gameRecords, retained.gameRecords)
                    assertEquals(live.run, retained.run)
                }
            }
        }
    }

    @Test
    fun savesAndReopensTheEngineLogFromTheLiveCourseWorld() {
        val fixture = SdkCourseDebugFixture("SARGA_UNREAL_COURSE_PROJECT")
        SargaSdkAdapter().use { adapter ->
            val archive = fixture.archive(adapter)
            fixture.inspectRun(adapter, fixture.launch(archive)) { run ->
                val query =
                    InspectionQuery(run, null, null, setOf("boundary", "process", "source", "world", "entity"), null)
                val live = courseValue(adapter.inspect(query))
                assertEquals("/Game/Course", live.world)
                assertTrue("world" in live.availableTopics)
                assertEquals(live.world, live.gameRecords.single { it.topic == "world" }.values["world"])
                val wrongEntity =
                    query.copy(
                        entity = "/Game/Course/AnEntityAbsentFromThisCheckpoint",
                        observedAt = live.sequence,
                    )
                val unavailable =
                    assertInstanceOf(
                        Result.Failure::class.java,
                        adapter.inspect(wrongEntity),
                    ).diagnostics.single()
                assertEquals("UNREAL_ENTITY_OBSERVATION_UNAVAILABLE", unavailable.code)
                assertTrue("unreal-log" in live.captureKinds)
                val approved =
                    CaptureRequest(
                        query.copy(observedAt = live.sequence),
                        "unreal-log",
                        null,
                        fixture.grant("inspection.capture"),
                        live,
                    )
                val unsupported = adapter.capture(approved.copy(kind = "unsupported-capture"))
                assertTrue(courseTerminal(unsupported) is Result.Failure)
                val captured = courseValue(courseTerminal(adapter.capture(approved)))
                assertEquals(live.revision, captured.observationRevision)
                assertEquals(live.world, captured.world)
                assertEquals("sarga-unreal-log", captured.artefact.format)
                assertEquals(sdkFixtureDigest(Path.of(captured.artefact.uri)), captured.artefact.identity)

                val artifacts = courseValue(adapter.bind(fixture.target)).artefacts
                val queryByFormat = ArtefactQuery(fixture.target, "sarga-unreal-log", null, null)
                val stored =
                    courseValue(artifacts.browse(queryByFormat))
                        .items
                        .single { it.ref.receiptId == captured.artefact.receiptId }
                val reopened = courseValue(artifacts.open(stored.ref))
                assertEquals(captured.artefact.identity, reopened.ref.identity)
                assertNotNull(reopened.representation)
                assertTrue(reopened.representation.orEmpty().contains("Log"))
            }
        }
    }
}
