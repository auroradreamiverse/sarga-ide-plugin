package aurora.dreamiverse.sarga.ide.service.execution.runtime.inspection

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CaptureRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.InspectionQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.LaunchRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunSession
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import aurora.dreamiverse.sarga.ide.integration.sarga.sdk.SargaSdkAdapter
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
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
@Timeout(LOTUS_INSPECTION_TIMEOUT_SECONDS)
class LotusRuntimeInspectionIntegrationTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun recordsTheReviewedBlenderTranslationAndReopensTheExactReceipt() {
        val target = target()
        SargaSdkAdapter().use { sdk ->
            val service = RuntimeInspectionService(sdk)
            val operation = launch(sdk, target)
            try {
                val role =
                    operation.events().use { stream ->
                        val live =
                            stream
                                .filter { it.stage == "started" && it.snapshot != null }
                                .findFirst()
                                .orElseThrow()
                        checkNotNull(live.snapshot).roles.single()
                    }
                val query = InspectionQuery(role, null, null, setOf("boundary", "process", "source"), TRANSLATION)
                val live = value(service.inspect(query))
                assertEquals("live", live.mode)
                assertEquals("prepared", live.values.single { it.name == "phase" }.display)
                assertTrue(live.sources.any { it.nativeInputId.endsWith(".py") && it.generatedDigest != null })
                val capture = CaptureRequest(query, "trace", null, grant(target, "inspection.capture"), live)
                val evidence = value(last(service.capture(capture)))
                val artefact = evidence.artefact
                val receipt = checkNotNull(artefact.receiptId)
                assertEquals("sarga-runtime-trace", artefact.format)
                assertEquals(digest(Path.of(artefact.uri)), artefact.identity)
                assertEquals(live.revision, evidence.observationRevision)
                assertEquals(live.settings, evidence.settings)
                assertTrue(value(service.compare(evidence, evidence)).differences.isEmpty())

                value(last(operation))
                verifyRetainedReview(service, capture)
                SargaSdkAdapter().use { reopened ->
                    val recorded = RuntimeInspectionService(reopened)
                    val saved = query.copy(recordedReceiptId = receipt, recordedReceiptDigest = artefact.identity)
                    val trace = value(recorded.inspect(saved))
                    assertEquals("recorded", trace.mode)
                    assertEquals(live.sources, trace.sources)
                    assertEquals(live.values, trace.values)
                    assertEquals(
                        "inspection.capture-selection",
                        errorCode(last(recorded.capture(capture.copy(query = saved)))),
                    )
                    Files.writeString(Path.of(artefact.uri), "{}")
                    assertInstanceOf(Result.Failure::class.java, recorded.inspect(saved))
                }
            } finally {
                operation.cancel()
            }
        }
    }

    private fun verifyRetainedReview(
        service: RuntimeInspectionService,
        capture: CaptureRequest,
    ) {
        val live = checkNotNull(capture.reviewedObservation)
        val completed = value(service.inspect(capture.query))
        assertEquals("retained", completed.availability)
        assertEquals(live.revision, completed.revision)
        assertEquals(live.captureReviewRevisions, completed.captureReviewRevisions)
        val stale = live.copy(captureReviewRevisions = mapOf("trace" to "0".repeat(64)))
        assertEquals(
            "RUNTIME_OBSERVATION_STALE",
            errorCode(last(service.capture(capture.copy(reviewedObservation = stale)))),
        )
        val afterExit = value(last(service.capture(capture)))
        assertEquals(live.revision, afterExit.observationRevision)
        assertEquals(digest(Path.of(afterExit.artefact.uri)), afterExit.artefact.identity)
    }

    private fun target(): TargetRef {
        val source = Path.of(checkNotNull(System.getenv("SARGA_LOTUSRING_PROJECT"))).resolve("lotus-ring")
        val project = Files.createDirectory(root.resolve("lotus-inspection")).toRealPath()
        val files =
            listOf("sarga.build.json", "sarga.run.json", "sarga.project.json", "blender-package.local.properties")
        files.forEach { file -> Files.copy(source.resolve(file), project.resolve(file)) }
        Files.walk(source.resolve("src")).use { paths ->
            paths.forEach { path -> Files.copy(path, project.resolve(source.relativize(path))) }
        }
        val workspace = WorkspaceRef("lotus-inspection", project.toUri(), 1)
        val sdk = checkNotNull(System.getenv("SARGA_SDK_EXECUTABLE"))
        return TargetRef(
            workspace,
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
        val build =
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
        val archive = checkNotNull(value(last(adapter.build(build))).primary)
        val inputs = checkNotNull(archive.launch)
        val approval = grant(target, "run")
        val request =
            LaunchRequest(
                target,
                archive,
                "local-desktop",
                inputs.variant,
                inputs.entries.single(),
                null,
                emptyList(),
                inputs.roles,
                false,
                approval,
            )
        return adapter.launch(value(adapter.resolve(request)), approval)
    }

    private fun grant(
        target: TargetRef,
        action: String,
    ): ActionGrant = ActionGrant(target.workspace, action, true, target.graphFingerprint, "approved")

    private fun digest(file: Path): String =
        HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file)))

    private fun <T> last(operation: Operation<T>): Result<T> =
        checkNotNull(operation.events().use { it.toList().last().terminal })

    private fun <T> value(result: Result<T>): T =
        when (result) {
            is Result.Success -> result.value
            is Result.Failure -> error(result.diagnostics.joinToString { it.message })
        }

    private fun errorCode(result: Result<*>): String =
        assertInstanceOf(Result.Failure::class.java, result).diagnostics.single().code
}

private const val LOTUS_INSPECTION_TIMEOUT_SECONDS = 180L
private const val TRANSLATION = 2L
