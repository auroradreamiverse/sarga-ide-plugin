package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ResultComparison
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable

@EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
@EnabledIfEnvironmentVariable(named = "SARGA_UNREAL_MEDIA_PROJECT", matches = ".+")
class SdkEvidenceIntegrationTest {
    @Test
    fun keepsTheExactUnrealLogAndFrameIdentitiesAcrossEvidenceComparison() {
        val fixture = SdkCourseDebugFixture("SARGA_UNREAL_MEDIA_PROJECT")
        val target = fixture.target
        SargaSdkAdapter().use { adapter ->
            val providers = courseValue(adapter.bind(target))
            val logQuery = ArtefactQuery(target, "sarga-unreal-log", null, null)
            val frameQuery = logQuery.copy(format = "sarga-unreal-frame")
            val logs = courseValue(providers.artefacts.browse(logQuery))
            val frames = courseValue(providers.artefacts.browse(frameQuery))
            val log = courseValue(providers.artefacts.open(logs.items.first().ref)).ref
            val frame = courseValue(providers.artefacts.open(frames.items.first().ref)).ref
            val pair = ResultComparison(log, frame, "Course run evidence")

            val comparison = courseValue(providers.testing.compare(pair))
            assertEquals(log, comparison.before)
            assertEquals(frame, comparison.after)
            assertTrue(comparison.differences.isEmpty())
            assertEquals("testing.no-published-metrics", comparison.diagnostics.single().code)

            val repeated = providers.testing.compare(pair.copy(after = log)) as Result.Failure
            assertEquals("sdk.unsupported", repeated.diagnostics.single().code)
            val mismatched = frame.copy(identity = log.identity)
            val changed = providers.testing.compare(pair.copy(after = mismatched)) as Result.Failure
            assertEquals("sdk.evidence", changed.diagnostics.single().code)
        }
    }
}
