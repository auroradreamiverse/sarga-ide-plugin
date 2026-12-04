package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugCommand
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugLaunchRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugSessionRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunRef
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
import java.util.concurrent.TimeUnit

/** Uses a writable Course fixture with its authored launch and generated standalone project. */
@EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
@EnabledOnOs(OS.MAC, architectures = ["aarch64"])
@Timeout(COURSE_DEBUG_TIMEOUT)
class SdkUnrealDebuggerIntegrationTest {
    @Test
    @EnabledIfEnvironmentVariable(named = "SARGA_UNREAL_COURSE_PROJECT", matches = ".+")
    fun stopsBeforeExecutionAndKeepsTheOwnedRunAfterDetach() {
        val fixture = SdkCourseDebugFixture("SARGA_UNREAL_COURSE_PROJECT")
        SargaSdkAdapter().use { sdk ->
            val archive = fixture.archive(sdk)
            val launch = fixture.launch(archive).copy(destinationId = "desktop-standalone", debug = true)
            courseValue(sdk.checkManagedAttach(fixture.target, launch.destinationId))
            val request = DebugLaunchRequest(launch, fixture.grant("debug.launch"))
            val initial = courseValue(courseTerminal(sdk.launch(request)))
            val run = initial.run
            val process = ProcessHandle.of(run.processId.toLong()).orElseThrow()
            try {
                assertEquals(archive, run.build)
                assertEquals("main", run.role)
                assertEquals("desktop-standalone", run.destinationId)
                assertEquals("desktop-standalone", run.nativeBinding?.destinationId)
                assertEquals("paused", initial.mode)
                val stopped = checkNotNull(initial.stoppedThreadId)
                val threads = courseValue(sdk.command(command(initial, "threads"))).threads
                assertTrue(threads.any { it.id == stopped })
                courseValue(sdk.detach(run))
                assertTrue(process.isAlive)
            } finally {
                courseValue(sdk.stop(run))
                process.onExit().get(COURSE_STOP_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            }
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "SARGA_UNREAL_COURSE_PROJECT", matches = ".+")
    fun attachesFromAnotherConnectionToTheExactCourseProcessAndDetachesWithoutStoppingIt() {
        val fixture = SdkCourseDebugFixture("SARGA_UNREAL_COURSE_PROJECT")
        SargaSdkAdapter().use { runner ->
            SargaSdkAdapter().use { debugger ->
                courseValue(debugger.bind(fixture.target))
                val request = fixture.launch(fixture.archive(runner))
                val unavailable = runner.resolve(request.copy(debug = true)) as Result.Failure
                assertTrue(unavailable.diagnostics.any { "reviewed debugger launch" in it.message })
                fixture.inspectRun(runner, request) { ref ->
                    val native = checkNotNull(ref.nativeBinding)
                    assertEquals("main", ref.role)
                    assertEquals("local-desktop", ref.destinationId)
                    assertEquals("game", native.roleId)
                    assertEquals("desktop-standalone", native.destinationId)
                    assertEquals("/Game/Course", native.worldId)
                    assertNotEquals(ref.sdkReview?.buildFingerprint, native.buildFingerprint)

                    val attach = DebugRequest(ref, null, ref.build.identity, fixture.grant("debug.attach"))
                    val wrongWorld = courseTerminal(debugger.attach(attach.copy(world = "/Game/Other")))
                    assertInstanceOf(Result.Failure::class.java, wrongWorld)
                    val otherRole = ref.copy(nativeBinding = native.copy(roleId = "server"))
                    val wrongRole =
                        assertInstanceOf(
                            Result.Failure::class.java,
                            courseTerminal(debugger.attach(attach.copy(run = otherRole))),
                        )
                    assertTrue(wrongRole.diagnostics.any { it.code == "DEBUG_BINDING_STALE" })

                    val attached = courseValue(courseTerminal(debugger.attach(attach)))
                    assertEquals(ref, attached.run)
                    assertEquals("/Game/Course", attached.world)
                    verifyNativeStop(debugger, attached)
                    courseValue(debugger.detach(ref))
                    assertTrue(ProcessHandle.of(ref.processId.toLong()).orElseThrow().isAlive)
                    courseValue(runner.stop(ref))
                }
            }
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "SARGA_UNREAL_MULTIPLAYER_COURSE_PROJECT", matches = ".+")
    fun keepsCourseClientAndDedicatedServerDebuggersBoundToTheirOwnProcesses() {
        val fixture = SdkCourseDebugFixture("SARGA_UNREAL_MULTIPLAYER_COURSE_PROJECT")
        SargaSdkAdapter().use { runner ->
            SargaSdkAdapter().use { debugger ->
                courseValue(debugger.bind(fixture.target))
                val archive = fixture.archive(runner)
                fixture.inspectRun(runner, fixture.launch(archive, ":course-server")) { server ->
                    fixture.inspectRun(runner, fixture.launch(archive, ":course-client")) { client ->
                        verifyRoleIsolation(runner, debugger, fixture, server, client)
                    }
                }
            }
        }
    }

    private fun verifyRoleIsolation(
        runner: SargaSdkAdapter,
        debugger: SargaSdkAdapter,
        fixture: SdkCourseDebugFixture,
        server: RunRef,
        client: RunRef,
    ) {
        assertEquals("server", server.nativeBinding?.roleId)
        assertEquals("client", client.nativeBinding?.roleId)
        assertEquals("/Game/Course", client.nativeBinding?.worldId)
        assertEquals(client.nativeBinding?.worldId, server.nativeBinding?.worldId)
        assertNotEquals(server.nativeRunId, client.nativeRunId)
        assertNotEquals(server.processId, client.processId)
        val approval = fixture.grant("debug.attach")
        val serverSession =
            courseValue(courseTerminal(debugger.attach(DebugRequest(server, null, server.build.identity, approval))))
        val clientSession =
            courseValue(courseTerminal(debugger.attach(DebugRequest(client, null, client.build.identity, approval))))
        val wrongSession = debugger.command(command(clientSession, "threads").copy(run = server))
        assertEquals(
            "sdk.debug-stale",
            assertInstanceOf(Result.Failure::class.java, wrongSession).diagnostics.single().code,
        )
        assertTrue(courseValue(debugger.command(command(clientSession, "threads"))).threads.isNotEmpty())
        courseValue(debugger.detach(client))
        assertTrue(ProcessHandle.of(client.processId.toLong()).orElseThrow().isAlive)
        courseValue(runner.stop(client))
        assertTrue(ProcessHandle.of(server.processId.toLong()).orElseThrow().isAlive)
        assertTrue(courseValue(debugger.command(command(serverSession, "threads"))).threads.isNotEmpty())
        courseValue(debugger.detach(server))
        courseValue(runner.stop(server))
    }

    private fun verifyNativeStop(
        debugger: SargaSdkAdapter,
        initial: DebugSnapshot,
    ) {
        assertEquals("paused", initial.mode)
        val stopped = checkNotNull(initial.stoppedThreadId)
        val threads = courseValue(debugger.command(command(initial, "threads"))).threads
        assertTrue(threads.any { it.id == stopped && it.name.isNotBlank() })
        val frames = courseValue(debugger.command(command(initial, "stack", thread = stopped))).frames
        assertTrue(frames.isNotEmpty())
        val frame = frames.first()
        assertTrue(frame.sourceEvidence?.nativeInputId == initial.run.processId)
        val scopes = courseValue(debugger.command(command(initial, "scopes", frame = frame.frameId))).scopes
        val registers = scopes.single { it.category == "registers" }
        val values =
            courseValue(
                debugger.command(command(initial, "variables", reference = registers.reference)),
            ).variables
        val group = values.firstNotNullOf { it.childReference }
        val registersInGroup = courseValue(debugger.command(command(initial, "variables", reference = group))).variables
        assertTrue(registersInGroup.any { it.name == "x0" && it.display.startsWith("0x") })
        val expression = command(initial, "evaluate", frame = frame.frameId, expression = "1 + 6")
        val evaluated = courseValue(debugger.command(expression))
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
            val continued = courseValue(debugger.command(command(initial, "resume", thread = initial.stoppedThreadId)))
            assertEquals("running", continued.mode)
            assertTrue(continued.frames.isEmpty())
            courseValue(debugger.command(command(continued, "pause", thread = initial.stoppedThreadId)))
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
}

private const val COURSE_STOP_TIMEOUT_SECONDS = 15L
