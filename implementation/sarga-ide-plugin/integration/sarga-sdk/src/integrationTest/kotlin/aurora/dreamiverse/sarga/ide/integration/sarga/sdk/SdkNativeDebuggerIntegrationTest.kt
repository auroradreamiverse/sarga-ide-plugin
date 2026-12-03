package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugCommand
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugSessionRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.LaunchRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunSession
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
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
@Timeout(SDK_DEBUG_TIMEOUT)
class SdkNativeDebuggerIntegrationTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun observesRealBlenderCheckpointsFromAnIndependentSdkConnection() {
        val target = target("lotus-observed")
        SargaSdkAdapter().use { runner ->
            SargaSdkAdapter().use { debugger ->
                value(debugger.bind(target))
                val run = launch(runner, target)
                val binding = started(run)
                val declined = completed(debugger.attach(attach(binding)) { null })
                assertTrue(declined is Result.Failure)
                val stale = completed(debugger.attach(attach(binding)) {
                    grant(target, "debug.attach").copy(selectionFingerprint = "another-plan")
                })
                assertEquals("sdk.unapproved", (stale as Result.Failure).diagnostics.single().code)
                val attachment = value(completed(debugger.attach(attach(binding), approveAttach(binding, "observe"))))
                assertEquals(binding, attachment.run)
                assertEquals("observe", attachment.mode)
                assertEquals(setOf("debug.observe", "detach"), attachment.capabilities.available)
                assertEquals("sdk.debug-observation-only", attachment.capabilities.unavailable["pause"]?.code)
                val pause = DebugCommand(binding, "pause", null, null, null, null, attachment.sessionId)
                assertTrue(debugger.command(pause) is Result.Failure)
                val observed = debugger.observe(DebugSessionRef(binding, attachment.sessionId))
                val events = observed.events().use { it.toList() }
                val final = value(checkNotNull(events.last().terminal))
                val checkpoints = events.mapNotNull { it.snapshot?.checkpoint } + checkNotNull(final.checkpoint)
                assertEquals(checkpoints.indices.map { it + 1L }, checkpoints.map { it.sequence })
                assertTrue(checkpoints.any { it.boundary == "native" && it.phase == "started" })
                assertTrue(
                    checkpoints.any { point ->
                        point.boundary == "translation" &&
                            point.sources.any {
                                it.nativeInputId.endsWith(".py") && it.generatedDigest?.matches(SHA256_HEX) == true
                            }
                    },
                )
                assertEquals("terminated", final.mode)
                assertEquals(0, final.exitCode)
                assertTrue(value(completed(run)).outputs.any { it.format == "sarga-run-output" })
            }
        }
    }

    @Test
    fun detachesTheExactDebuggerWithoutStoppingTheLotusRun() {
        val target = target("lotus-detached")
        SargaSdkAdapter().use { runner ->
            SargaSdkAdapter().use { debugger ->
                value(debugger.bind(target))
                val run = launch(runner, target)
                val binding = started(run)
                val attachment = value(completed(debugger.attach(attach(binding), approveAttach(binding, "observe"))))
                assertTrue(debugger.detach(binding.copy(processId = "different-process")) is Result.Failure)
                value(debugger.detach(binding))
                val old = debugger.observe(DebugSessionRef(binding, attachment.sessionId))
                assertTrue(completed(old) is Result.Failure)
                val finished = value(completed(run))
                assertEquals(OperationPhase.COMPLETED, finished.phase)
                assertTrue(finished.outputs.any { it.format == "sarga-run-output" })
            }
        }
    }

    private fun target(name: String): TargetRef {
        val project = copyLotusProject(root, name)
        val workspace = WorkspaceRef(name, project.toUri(), 1)
        val sdk = checkNotNull(System.getenv("SARGA_SDK_EXECUTABLE"))
        return TargetRef(
            workspace,
            ":",
            "component-band",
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
        val archive = checkNotNull(value(completed(adapter.build(request))).primary)
        val inputs = checkNotNull(archive.launch)
        val approval = grant(target, "run")
        val run =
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
        val interactive = adapter.resolve(run.copy(debug = true)) as Result.Failure
        assertTrue(interactive.diagnostics.any { it.code == "DEBUG_BOUNDARY_UNAVAILABLE" })
        val plan = value(adapter.resolve(run))
        return adapter.launch(plan, approval)
    }

    private fun started(run: Operation<RunSession>): RunRef =
        run
            .events()
            .use { stream ->
                stream.filter { it.stage == "started" && it.snapshot != null }.findFirst().orElseThrow()
            }.snapshot!!
            .roles
            .single()
            .also { assertFalse(it.sdkReview?.buildFingerprint.isNullOrBlank()) }

    private fun attach(run: RunRef): DebugRequest =
        DebugRequest(run, null, run.build.identity, grant(checkNotNull(run.build.target), "debug.attach"))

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

private const val SDK_DEBUG_TIMEOUT = 180L

private fun digest(path: Path): String =
    HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(path)))

private val SHA256_HEX = Regex("[0-9a-f]{64}")
