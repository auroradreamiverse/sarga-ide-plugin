package aurora.dreamiverse.sarga.ide.service.execution.runtime.inspection

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CaptureRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.InspectionQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.LaunchRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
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
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

@EnabledOnOs(OS.MAC, architectures = ["aarch64"])
@EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
@Timeout(COURSE_INSPECTION_TIMEOUT_SECONDS)
class CourseRuntimeInspectionIntegrationTest {
    @Test
    @EnabledIfEnvironmentVariable(named = "SARGA_UNREAL_MEDIA_PROJECT", matches = ".+")
    fun comparesTheOrderedGameRecordsFromReviewedCourseCaptures() {
        val target = target("SARGA_UNREAL_MEDIA_PROJECT")
        SargaSdkAdapter().use { sdk ->
            val launch = reviewLaunch(sdk, target)
            val operation = sdk.launch(value(sdk.resolve(launch)), launch.grant)
            try {
                val started =
                    operation.events().use { stream ->
                        stream
                            .filter { it.snapshot?.readiness == "ready" || it.terminal != null }
                            .findFirst()
                            .orElseThrow()
                    }
                started.terminal?.let(::value)
                val run = checkNotNull(started.snapshot).roles.single()
                val service = RuntimeInspectionService(sdk)
                val query = InspectionQuery(run, null, null, setOf("world", "gameplay", "replication", "source"), null)
                val observed = value(service.inspect(query))
                assertTrue(observed.gameRecords.any { it.topic == "replication" && it.source != null })
                assertTrue(observed.gameRecords.zipWithNext().all { (first, second) -> first.ordinal < second.ordinal })
                val review =
                    CaptureRequest(
                        query.copy(observedAt = observed.sequence),
                        "trace",
                        null,
                        grant(target, "inspection.capture"),
                        observed,
                    )
                val before = value(terminal(service.capture(review)))
                val after = value(terminal(service.capture(review)))
                SargaSdkAdapter().use { fresh ->
                    val reopened = RuntimeInspectionService(fresh)
                    val comparison = value(reopened.compare(before, after))
                    assertEquals(observed.gameRecords, checkNotNull(comparison.beforeRuntime).gameRecords)
                    assertEquals(observed.gameRecords, checkNotNull(comparison.afterRuntime).gameRecords)
                    val noReceipt = after.copy(artefact = after.artefact.copy(receiptId = null))
                    assertEquals(null, value(reopened.compare(before, noReceipt)).afterRuntime)
                    val wrongDigest = after.copy(artefact = after.artefact.copy(identity = run.build.identity))
                    val declined = value(reopened.compare(before, wrongDigest))
                    assertEquals(observed.gameRecords, checkNotNull(declined.beforeRuntime).gameRecords)
                    assertEquals(null, declined.afterRuntime)
                    assertTrue(declined.diagnostics.any { it.code == "RECEIPT_DIGEST_MISMATCH" })
                }
            } finally {
                operation.cancel()
                terminal(operation)
            }
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "SARGA_UNREAL_TRACE_PROJECT", matches = ".+")
    @EnabledIfEnvironmentVariable(named = "SARGA_UNREAL_INSIGHTS_RECEIPT", matches = ".+")
    fun handsOffOnlyTheApprovedSavedInsightsTrace() {
        val target = target("SARGA_UNREAL_TRACE_PROJECT")
        val captureRoot = Path.of(target.workspace.root).resolve(".sarga-local/runtime-captures")
        val existing = traceTools(captureRoot).map(ProcessHandle::pid).toSet()
        try {
            SargaSdkAdapter().use { sdk ->
                val artefacts = value(sdk.bind(target)).artefacts
                val id = checkNotNull(System.getenv("SARGA_UNREAL_INSIGHTS_RECEIPT"))
                val query = ArtefactQuery(target, "sarga-unreal-insights", null, null)
                val receipt = value(artefacts.browse(query)).items.single { it.ref.receiptId == id }.ref
                val reviewed = grant(target, "inspection.open-native").copy(selectionFingerprint = receipt.identity)
                val service = RuntimeInspectionService(sdk)
                val invalid =
                    listOf(
                        reviewed.copy(trusted = false),
                        reviewed.copy(action = "inspection.capture"),
                        reviewed.copy(confirmation = ""),
                        reviewed.copy(selectionFingerprint = "different-receipt"),
                        reviewed.copy(workspace = reviewed.workspace.copy(revision = 2)),
                    )
                for (approval in invalid) {
                    assertEquals("inspection.unapproved", failure(service.openSavedInsights(receipt, approval)))
                }
                assertEquals(
                    "inspection.unapproved",
                    failure(service.openSavedInsights(receipt.copy(format = "jar"), reviewed)),
                )
                val missing = receipt.copy(receiptId = "missing-insights")
                assertEquals("RECEIPT_NOT_FOUND", failure(service.openSavedInsights(missing, reviewed)))
                val opened = Path.of(value(service.openSavedInsights(receipt, reviewed)))
                assertTrue(opened.startsWith(captureRoot))
                assertTrue(opened != Path.of(receipt.uri))
                assertEquals(receipt.identity, digest(opened))
            }
        } finally {
            traceTools(captureRoot).filterNot { it.pid() in existing }.forEach { process ->
                process.destroy()
                try {
                    process.onExit().get(TRACE_TOOL_STOP_SECONDS, TimeUnit.SECONDS)
                } catch (_: TimeoutException) {
                    process.destroyForcibly()
                    process.onExit().get(TRACE_TOOL_STOP_SECONDS, TimeUnit.SECONDS)
                }
            }
        }
    }

    private fun traceTools(captureRoot: Path): List<ProcessHandle> =
        ProcessHandle.allProcesses().use { processes ->
            processes
                .filter { process ->
                    process
                        .info()
                        .command()
                        .orElse("")
                        .endsWith("/UnrealInsights") &&
                        process
                            .info()
                            .arguments()
                            .orElse(
                                emptyArray(),
                            ).any { it.startsWith("-OpenTraceFile=$captureRoot/") }
                }.toList()
        }

    private fun reviewLaunch(
        sdk: SargaSdkAdapter,
        target: TargetRef,
    ): LaunchRequest {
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
        val archive = checkNotNull(value(terminal(sdk.build(build))).primary)
        val authored = checkNotNull(archive.launch)
        return LaunchRequest(
            target,
            archive,
            "desktop-standalone",
            authored.variant,
            authored.entries.single(),
            null,
            emptyList(),
            authored.roles,
            false,
            grant(target, "run"),
        )
    }

    private fun target(variable: String): TargetRef {
        val root = Path.of(checkNotNull(System.getenv(variable))).toRealPath()
        val sdk = checkNotNull(System.getenv("SARGA_SDK_EXECUTABLE"))
        return TargetRef(
            WorkspaceRef("course-inspection", root.toUri(), 1),
            ":",
            "course",
            sdk,
            digest(root.resolve("sarga.project.json")),
            SourceDialect.KOTLIN,
        )
    }

    private fun digest(file: Path): String =
        HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file)))

    private fun grant(
        target: TargetRef,
        action: String,
    ): ActionGrant = ActionGrant(target.workspace, action, true, target.graphFingerprint, "approved")

    private fun <T> terminal(operation: Operation<T>): Result<T> =
        checkNotNull(operation.events().use { it.toList().last().terminal })

    private fun <T> value(result: Result<T>): T =
        when (result) {
            is Result.Success -> result.value
            is Result.Failure -> error(result.diagnostics.joinToString { it.message })
        }

    private fun failure(result: Result<*>): String =
        assertInstanceOf(Result.Failure::class.java, result).diagnostics.single().code
}

private const val COURSE_INSPECTION_TIMEOUT_SECONDS = 180L
private const val TRACE_TOOL_STOP_SECONDS = 5L
