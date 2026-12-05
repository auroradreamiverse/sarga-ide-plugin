package aurora.dreamiverse.sarga.ide.service.execution.debugger

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugCommand
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugSessionRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.LaunchRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunRef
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
import java.util.concurrent.TimeUnit

@EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
@EnabledIfEnvironmentVariable(named = "SARGA_LOTUSRING_PROJECT", matches = ".+")
@EnabledOnOs(OS.MAC, architectures = ["aarch64"])
@Timeout(LOTUS_DEBUG_TIMEOUT_SECONDS)
class LotusDebuggerServiceIntegrationTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun recordsBlenderCheckpointsFromAnIndependentSdkConnection() =
        withRun { debugger, run, role ->
            val ref =
                whileBlenderIsLive(role) {
                    val attached = completed(debugger.attach(attach(role)))
                    assertEquals(role, attached.run)
                    assertEquals("observe", attached.mode)
                    assertEquals(setOf("debug.observe", "detach"), attached.capabilities.available)
                    assertEquals("debug.already-attached", errorCode(last(debugger.attach(attach(role)))))
                    val pause = DebugCommand(role, "pause", null, null, null, null, attached.sessionId)
                    assertEquals("sdk.debug-observation-only", errorCode(debugger.command(pause)))
                    DebugSessionRef(role, attached.sessionId)
                }
            val observation = debugger.observe(ref)
            val events = observation.events().use { it.toList() }
            assertTrue(events.all { it.operationId == observation.id })
            val final = value(checkNotNull(events.last().terminal))
            val checkpoints = events.mapNotNull { it.snapshot?.checkpoint } + checkNotNull(final.checkpoint)
            assertEquals(checkpoints.indices.map { it + 1L }, checkpoints.map { it.sequence })
            assertTrue(checkpoints.any { it.boundary == "native" && it.phase == "started" })
            val translation = checkpoints.filter { it.boundary == "translation" }
            assertTrue(
                translation.flatMap { it.sources }.any {
                    it.nativeInputId.endsWith(".py") &&
                        it.generatedDigest != null
                },
            )
            assertEquals("terminated", final.mode)
            assertEquals(0, final.exitCode)
            assertEquals("debug.not-attached", errorCode(last(debugger.observe(ref))))
            assertTrue(completed(run).outputs.any { it.format == "sarga-run-output" })
        }

    @Test
    fun detachesOnlyTheReviewedDebuggerAndLeavesTheLotusRunToFinish() =
        withRun { debugger, run, role ->
            val ref =
                whileBlenderIsLive(role) {
                    val attached = completed(debugger.attach(attach(role)))
                    assertEquals("debug.not-attached", errorCode(debugger.detach(role.copy(processId = "foreign"))))
                    assertEquals(Result.Success(Unit), debugger.detach(role))
                    DebugSessionRef(role, attached.sessionId)
                }
            assertEquals("debug.not-attached", errorCode(last(debugger.observe(ref))))
            assertTrue(completed(run).outputs.any { it.format == "sarga-run-output" })
        }

    @Test
    fun routesTheReviewedDetachCommandAndExpiresItsSession() =
        withRun { debugger, run, role ->
            whileBlenderIsLive(role) {
                val attached = completed(debugger.attach(attach(role)))
                val target = checkNotNull(role.build.target)
                assertEquals("sdk.unsupported", errorCode(debugger.checkManagedAttach(target, "local")))
                val command = DebugCommand(role, "detach", null, null, null, attached.revision, attached.sessionId)
                val detached = value(debugger.command(command))
                assertEquals(role, detached.run)
                assertEquals(attached.sessionId, detached.sessionId)
                assertEquals("debug.not-attached", errorCode(debugger.command(command)))
            }
            assertTrue(completed(run).outputs.any { it.format == "sarga-run-output" })
        }

    private fun withRun(perform: (DebuggerService, Operation<RunSession>, RunRef) -> Unit) {
        val target = target()
        SargaSdkAdapter().use { runner ->
            SargaSdkAdapter().use { provider ->
                value(provider.bind(target))
                val run = launch(runner, target)
                try {
                    val role =
                        run.events().use { stream ->
                            val started =
                                stream
                                    .filter { it.stage == "started" && it.snapshot != null }
                                    .findFirst()
                                    .orElseThrow()
                            checkNotNull(started.snapshot).roles.single()
                        }
                    perform(DebuggerService(provider), run, role)
                } finally {
                    run.cancel()
                }
            }
        }
    }

    private fun target(): TargetRef {
        val source = Path.of(checkNotNull(System.getenv("SARGA_LOTUSRING_PROJECT"))).resolve("lotus-ring")
        val project = Files.createDirectory(root.resolve("lotus-debug")).toRealPath()
        val files =
            listOf("sarga.build.json", "sarga.run.json", "sarga.project.json", "blender-package.local.properties")
        files.forEach { file -> Files.copy(source.resolve(file), project.resolve(file)) }
        Files.walk(source.resolve("src")).use { paths ->
            paths.forEach { path -> Files.copy(path, project.resolve(source.relativize(path))) }
        }
        val workspace = WorkspaceRef("lotus-debug", project.toUri(), 1)
        val sdk = checkNotNull(System.getenv("SARGA_SDK_EXECUTABLE"))
        val declarations = Files.readAllBytes(project.resolve("sarga.project.json"))
        val fingerprint = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(declarations))
        return TargetRef(workspace, ":", "component-band", sdk, fingerprint, SourceDialect.KOTLIN)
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
        val archive = checkNotNull(completed(adapter.build(build)).primary)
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

    private fun attach(run: RunRef): DebugRequest =
        DebugRequest(run, null, run.build.identity, grant(checkNotNull(run.build.target), "debug.attach"))

    private fun grant(
        target: TargetRef,
        action: String,
    ): ActionGrant = ActionGrant(target.workspace, action, true, target.graphFingerprint, "approved")

    private fun <T> completed(operation: Operation<T>): T = value(last(operation))

    private fun <T> last(operation: Operation<T>): Result<T> =
        checkNotNull(operation.events().use { it.toList().last().terminal })

    private fun <T> value(result: Result<T>): T =
        when (result) {
            is Result.Success -> result.value
            is Result.Failure -> error(result.diagnostics.joinToString { it.message })
        }
}

private fun errorCode(result: Result<*>): String =
    assertInstanceOf(Result.Failure::class.java, result).diagnostics.single().code

private const val LOTUS_DEBUG_TIMEOUT_SECONDS = 180L

private const val BLENDER_START_SECONDS = 30L
private const val BLENDER_PROCESS_POLL_MILLIS = 25L

private fun <T> whileBlenderIsLive(
    binding: RunRef,
    action: () -> T,
): T {
    val project = Path.of(checkNotNull(binding.build.target).workspace.root).toString()
    val process = ownedBlender(project)
    // Preserve the live checkpoint through the independent SDK host's attachment review.
    signal(process, "-STOP")
    try {
        return action()
    } finally {
        if (process.isAlive) signal(process, "-CONT")
    }
}

private fun ownedBlender(project: String): ProcessHandle {
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(BLENDER_START_SECONDS)
    do {
        val processes =
            ProcessHandle.current().descendants().use { descendants ->
                descendants
                    .filter { child ->
                        val executable =
                            child
                                .info()
                                .command()
                                .orElse("")
                                .substringAfterLast('/')
                        val parentArguments = child.parent().map { it.info().arguments().orElse(emptyArray()) }
                        child.isAlive && executable.equals("blender", ignoreCase = true) &&
                            parentArguments.orElse(emptyArray()).contains(project)
                    }.toList()
            }
        check(processes.size <= 1) { "Expected one Blender process for the copied LotusRing project." }
        processes.singleOrNull()?.let { return it }
        Thread.sleep(BLENDER_PROCESS_POLL_MILLIS)
    } while (System.nanoTime() < deadline)
    error("The copied LotusRing project did not start Blender.")
}

private fun signal(
    process: ProcessHandle,
    signal: String,
) {
    val command = ProcessBuilder("/bin/kill", signal, process.pid().toString()).start()
    try {
        assertTrue(command.waitFor(BLENDER_START_SECONDS, TimeUnit.SECONDS))
        assertEquals(0, command.exitValue())
    } finally {
        if (command.isAlive) command.destroyForcibly()
    }
}
