package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CaptureRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.InspectionQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import org.junit.jupiter.api.Assertions.assertEquals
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
    fun savesAndReopensTheEngineLogFromTheLiveCourseWorld() {
        val fixture = SdkCourseDebugFixture("SARGA_UNREAL_COURSE_PROJECT")
        SargaSdkAdapter().use { adapter ->
            val archive = fixture.archive(adapter)
            fixture.inspectRun(adapter, fixture.launch(archive)) { run ->
                val query = InspectionQuery(run, null, null, setOf("boundary", "process", "source"), null)
                val live = courseValue(adapter.inspect(query))
                assertEquals("/Game/Course", live.world)
                val game = courseValue(adapter.inspect(query.copy(topics = setOf("world", "entity", "visual", "gameplay", "replication"))))
                assertEquals("/Game/Course", game.gameRecords.single { it.topic == "world" }.values["world"])
                assertTrue("world" in game.availableTopics)
                assertTrue("unreal-log" in live.captureKinds)
                val approved =
                    CaptureRequest(
                        query.copy(observedAt = live.sequence),
                        "unreal-log",
                        null,
                        fixture.grant("inspection.capture").copy(
                            selectionFingerprint = live.captureReviewRevisions.getValue("unreal-log"),
                        ),
                        live,
                    )
                val unsupported = adapter.capture(approved.copy(kind = "unsupported-capture"))
                assertTrue(courseTerminal(unsupported) is Result.Failure)
                val captured = courseValue(courseTerminal(adapter.capture(approved)))
                val saved = courseValue(adapter.inspect(query.copy(observedAt = live.sequence,
                    recordedReceiptId = checkNotNull(captured.artefact.receiptId))))
                assertEquals("saved", saved.availability)
                assertEquals(live.observation, saved.observation)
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
