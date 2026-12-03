package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugCommand
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugSessionRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.LaunchRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import java.nio.file.Path

/** Uses a writable Course fixture with its authored launch and generated standalone project. */
@EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
@EnabledIfEnvironmentVariable(named = "SARGA_UNREAL_COURSE_PROJECT", matches = ".+")
@EnabledOnOs(OS.MAC, architectures = ["aarch64"])
@Timeout(COURSE_DEBUG_TIMEOUT)
class SdkUnrealDebuggerIntegrationTest {
    @Test
    fun attachesFromAnotherConnectionToTheExactCourseProcessAndDetachesWithoutStoppingIt() {
        val root = Path.of(checkNotNull(System.getenv("SARGA_UNREAL_COURSE_PROJECT"))).toRealPath()
        val target =
            TargetRef(
                WorkspaceRef("course-debug", root.toUri(), 1),
                ":",
                "course",
                checkNotNull(System.getenv("SARGA_SDK_EXECUTABLE")),
                sdkFixtureDigest(root.resolve("sarga.project.json")),
                SourceDialect.KOTLIN,
            )
        SargaSdkAdapter().use { runner ->
            SargaSdkAdapter().use { debugger ->
                value(debugger.bind(target))
                val request = courseLaunch(runner, target)
                val unavailable = runner.resolve(request.copy(debug = true)) as Result.Failure
                assertTrue(unavailable.diagnostics.any { "independent stop and detach" in it.message })
                val run = runner.launch(value(runner.resolve(request)), request.grant)
                try {
                    run.events().use { stream ->
                        val ref =
                            stream
                                .map { it.snapshot }
                                .filter { it?.readiness == "ready" }
                                .findFirst()
                                .orElseThrow()!!
                                .roles
                                .single()
                        val native = checkNotNull(ref.nativeBinding)
                        assertEquals("main", ref.role)
                        assertEquals("local-desktop", ref.destinationId)
                        assertEquals("game", native.roleId)
                        assertEquals("desktop-standalone", native.destinationId)
                        assertEquals("/Game/Course", native.worldId)
                        assertNotEquals(ref.sdkReview?.buildFingerprint, native.buildFingerprint)

                        val attach = DebugRequest(ref, null, ref.build.identity, grant(target, "debug.attach"))
                        val wrongWorld = terminal(debugger.attach(attach.copy(world = "/Game/Other")))
                        assertInstanceOf(Result.Failure::class.java, wrongWorld)
                        val otherRole = ref.copy(nativeBinding = native.copy(roleId = "server"))
                        val wrongRole =
                            assertInstanceOf(
                                Result.Failure::class.java,
                                terminal(debugger.attach(attach.copy(run = otherRole))),
                            )
                        assertTrue(wrongRole.diagnostics.any { it.code == "DEBUG_BINDING_STALE" })

                        val attached = value(terminal(debugger.attach(attach)))
                        assertEquals(ref, attached.run)
                        assertEquals("/Game/Course", attached.world)
                        verifyNativeStop(debugger, attached)
                        value(debugger.detach(ref))
                        assertTrue(ProcessHandle.of(ref.processId.toLong()).orElseThrow().isAlive)
                        value(runner.stop(ref))
                    }
                } finally {
                    run.cancel()
                    terminal(run)
                }
            }
        }
    }

    private fun verifyNativeStop(
        debugger: SargaSdkAdapter,
        initial: DebugSnapshot,
    ) {
        assertEquals("paused", initial.mode)
        val stopped = checkNotNull(initial.stoppedThreadId)
        val threads = value(debugger.command(command(initial, "threads"))).threads
        assertTrue(threads.any { it.id == stopped && it.name.isNotBlank() })
        val frames = value(debugger.command(command(initial, "stack", thread = stopped))).frames
        assertTrue(frames.isNotEmpty())
        val frame = frames.first()
        assertTrue(frame.sourceEvidence?.nativeInputId == initial.run.processId)
        val scopes = value(debugger.command(command(initial, "scopes", frame = frame.frameId))).scopes
        val registers = scopes.single { it.category == "registers" }
        val values = value(debugger.command(command(initial, "variables", reference = registers.reference))).variables
        val group = values.firstNotNullOf { it.childReference }
        val registersInGroup = value(debugger.command(command(initial, "variables", reference = group))).variables
        assertTrue(registersInGroup.any { it.name == "x0" && it.display.startsWith("0x") })
        val expression = command(initial, "evaluate", frame = frame.frameId, expression = "1 + 6")
        val evaluated = value(debugger.command(expression))
        assertEquals("7", evaluated.evaluation?.display)
        verifyNewStop(debugger, initial, group)
    }

    private fun verifyNewStop(
        debugger: SargaSdkAdapter,
        initial: DebugSnapshot,
        reference: String,
    ) {
        val observation = debugger.observe(DebugSessionRef(initial.run, initial.sessionId))
        try {
            val continued = value(debugger.command(command(initial, "resume", thread = initial.stoppedThreadId)))
            assertEquals("running", continued.mode)
            assertTrue(continued.frames.isEmpty())
            value(debugger.command(command(continued, "pause", thread = initial.stoppedThreadId)))
            val next =
                observation.events().use { events ->
                    events
                        .map { it.snapshot }
                        .filter { it?.stoppedThreadId != null && it.revision > initial.revision }
                        .findFirst()
                        .orElseThrow()
                }
            assertEquals("stopped", checkNotNull(next).checkpoint?.kind)
            val stale = debugger.command(command(initial, "variables", reference = reference))
            val diagnostic = assertInstanceOf(Result.Failure::class.java, stale).diagnostics.single()
            assertEquals("sdk.debug-stale-stop", diagnostic.code)
        } finally {
            observation.cancel()
        }
    }

    private fun command(
        snapshot: DebugSnapshot,
        action: String,
        thread: String? = null,
        frame: String? = null,
        reference: String? = null,
        expression: String? = null,
    ): DebugCommand =
        DebugCommand(
            snapshot.run,
            action,
            frame,
            null,
            expression,
            snapshot.revision,
            snapshot.sessionId,
            threadId = thread,
            variablesReference = reference,
        )

    private fun courseLaunch(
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
        val launch = checkNotNull(archive.launch)
        return LaunchRequest(
            target,
            archive,
            "local-desktop",
            launch.variant,
            launch.entries.single(),
            null,
            emptyList(),
            launch.roles,
            false,
            grant(target, "run"),
        )
    }

    private fun grant(
        target: TargetRef,
        action: String,
    ): ActionGrant = ActionGrant(target.workspace, action, true, target.graphFingerprint, "approved")

    private fun <T> terminal(operation: Operation<T>): Result<T> =
        checkNotNull(operation.events().use { it.toList().last() }.terminal)

    private fun <T> value(result: Result<T>): T =
        when (result) {
            is Result.Success -> result.value
            is Result.Failure -> error(result.diagnostics.joinToString { it.message })
        }
}

private const val COURSE_DEBUG_TIMEOUT = 180L
