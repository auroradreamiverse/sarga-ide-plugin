package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CaptureRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.InspectionQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.LaunchRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunSession
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat

@EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
@EnabledIfEnvironmentVariable(named = "SARGA_LOTUSRING_PROJECT", matches = ".+")
@EnabledOnOs(OS.MAC, architectures = ["aarch64"])
@Timeout(SDK_TRACE_TIMEOUT_SECONDS)
class SdkRuntimeTraceIntegrationTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun capturesTheReviewedLotusCupTranslationAfterExitAndReopensTheVerifiedReceipt() {
        val target = target()
        SargaSdkAdapter().use { adapter ->
            val run = launch(adapter, target)
            val role = started(run)
            val query = InspectionQuery(role, null, null, setOf("boundary", "process", "source"), TRANSLATION)
            val live = value(adapter.inspect(query))
            assertEquals("live", live.mode)
            assertEquals("prepared", live.values.single { it.name == "phase" }.display)
            assertTrue(live.sources.any { it.nativeInputId.endsWith(".py") && it.generatedDigest != null })
            val grant = grant(target, "inspection.capture")
            val reviewed = CaptureRequest(query, "trace", null, grant, live)
            assertTrue(checkNotNull(live.captureReviewRevisions).containsKey("trace"))
            value(completed(run))
            val finished = value(adapter.inspect(query))
            assertEquals("retained", finished.availability)
            assertEquals(live.revision, finished.revision)
            assertEquals(live.captureReviewRevisions, finished.captureReviewRevisions)
            val staleReview = live.copy(captureReviewRevisions = mapOf("trace" to "0".repeat(64)))
            val staleRequest = reviewed.copy(reviewedObservation = staleReview)
            val declined = completed(adapter.capture(staleRequest)) as Result.Failure
            assertEquals("RUNTIME_OBSERVATION_STALE", declined.diagnostics.single().code)

            val evidence = value(completed(adapter.capture(reviewed)))
            val receipt = checkNotNull(evidence.artefact.receiptId)
            val path = Path.of(evidence.artefact.uri)
            assertEquals("sarga-runtime-trace", evidence.artefact.format)
            assertEquals(live.revision, evidence.observationRevision)
            assertEquals(live.settings, evidence.settings)
            assertEquals(digest(path), evidence.artefact.identity)

            SargaSdkAdapter().use { reopened ->
                val saved = query.copy(recordedReceiptId = receipt)
                val trace = value(reopened.inspect(saved))
                assertEquals("recorded", trace.mode)
                assertEquals(live.sources, trace.sources)
                assertEquals(live.values, trace.values)
                assertEquals(live.settings, trace.settings)

                val differentRole = saved.copy(run = role.copy(processId = "different-process"))
                assertTrue(reopened.inspect(differentRole) is Result.Failure)
                Files.writeString(path, "{}")
                assertTrue(reopened.inspect(saved) is Result.Failure)
            }
        }
    }

    private fun target(): TargetRef {
        val project = copyLotusProject(root, "lotus-cup-runtime")
        val sdk = checkNotNull(System.getenv("SARGA_SDK_EXECUTABLE"))
        return TargetRef(
            WorkspaceRef("lotus-cup-runtime", project.toUri(), 1),
            ":",
            "component-cup",
            sdk,
            digest(project.resolve("sarga.project.json")),
            SourceDialect.KOTLIN,
        )
    }

    private fun launch(
        adapter: SargaSdkAdapter,
        target: TargetRef,
    ): Operation<RunSession> {
        val request =
            BuildRequest(
                target,
                "jvm",
                "main",
                "macos",
                "aarch64",
                "local-jvm",
                "plan-archive",
                grant(target, "plan-archive"),
            )
        val artifact = checkNotNull(value(completed(adapter.build(request))).primary)
        val available = checkNotNull(artifact.launch)
        val approval = grant(target, "run")
        val launch =
            LaunchRequest(
                target,
                artifact,
                "local-desktop",
                available.variant,
                available.entries.single(),
                null,
                emptyList(),
                available.roles,
                false,
                approval,
            )
        return adapter.launch(value(adapter.resolve(launch)), approval)
    }

    private fun started(run: Operation<RunSession>): RunRef =
        run.events().use { stream ->
            val live = stream.filter { it.stage == "started" && it.snapshot != null }.findFirst().orElseThrow()
            checkNotNull(live.snapshot).roles.single()
        }

    private fun grant(
        target: TargetRef,
        action: String,
    ): ActionGrant = ActionGrant(target.workspace, action, true, target.graphFingerprint, "approved")

    private fun <T> completed(operation: Operation<T>): Result<T> =
        checkNotNull(operation.events().use { it.toList().last() }.terminal)

    private fun <T> value(result: Result<T>): T =
        when (result) {
            is Result.Success -> result.value
            is Result.Failure -> error(result.diagnostics.joinToString { it.message })
        }
}

private fun digest(path: Path): String =
    HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(path)))

private const val SDK_TRACE_TIMEOUT_SECONDS = 180L
private const val TRANSLATION = 2L
