package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BreakpointSpec
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BreakpointUpdate
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugCommand
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugLaunchRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugSessionRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Range
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceSpan
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import java.nio.file.Files

/** Qualifies a workspace whose staged Course package was built by the current SDK and engine. */
@EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
@EnabledIfEnvironmentVariable(named = "SARGA_UNREAL_PACKAGED_COURSE_PROJECT", matches = ".+")
@EnabledOnOs(OS.MAC, architectures = ["aarch64"])
@Timeout(COURSE_DEBUG_TIMEOUT)
class SdkUnrealPackagedDebugIntegrationTest {
    @Test
    fun bindsThePackagedCppSourceAndReadsTheActualBeaconCharge() {
        val fixture = SdkCourseDebugFixture("SARGA_UNREAL_PACKAGED_COURSE_PROJECT")
        val source = fixture.root.resolve("native/Source/Course/Course.cpp")
        val code = Files.readString(source)
        val offset = code.indexOf("UE_LOG(LogTemp, Display, TEXT(\"Course beacon charge:")
        require(offset >= 0)
        val line = code.take(offset).count { it == '\n' } + 1
        val digest = sdkFixtureDigest(source)
        val span = SourceSpan(source.toUri(), null, Range(offset, offset), digest)
        SargaSdkAdapter().use { debugger ->
            val archive = fixture.archive(debugger)
            val reviewed = fixture.launch(archive).copy(destinationId = "desktop-packaged", debug = true)
            val request = DebugLaunchRequest(reviewed, fixture.grant("debug.launch"))
            val initial = courseValue(courseTerminal(debugger.launch(request)))
            val ref = initial.run
            try {
                assertEquals("desktop-packaged", ref.nativeBinding?.destinationId)
                verifyBeaconCharge(debugger, initial, span, digest, line)
                courseValue(debugger.detach(ref))
                assertTrue(ProcessHandle.of(ref.processId.toLong()).orElseThrow().isAlive)
            } finally {
                courseValue(debugger.stop(ref))
            }
        }
    }

    private fun verifyBeaconCharge(
        debugger: SargaSdkAdapter,
        initial: DebugSnapshot,
        span: SourceSpan,
        digest: String,
        line: Int,
    ) {
        val breakpoint = BreakpointSpec(span, null, null, null, null)
        val unsupported = breakpoint.copy(exception = "cpp_throw")
        val update = BreakpointUpdate(span.uri, digest, listOf(breakpoint, unsupported))
        val replaced = command(initial, "breakpoints.replace").copy(breakpointUpdate = update)
        val bindings = courseValue(debugger.command(replaced)).bindings
        assertEquals(listOf(breakpoint, unsupported), bindings.map { it.spec })
        assertEquals(listOf("bound", "unsupported"), bindings.map { it.state })
        val reason = checkNotNull(bindings.last().diagnostic)
        assertTrue(reason.message.isNotBlank())
        val observed = debugger.observe(DebugSessionRef(initial.run, initial.sessionId))
        try {
            courseValue(debugger.command(command(initial, "resume")))
            val stop =
                observed.events().use { events ->
                    events
                        .map { it.snapshot }
                        .filter { it?.stoppedThreadId != null && it.revision > initial.revision }
                        .findFirst()
                        .orElseThrow()
                }
            val frame = courseValue(debugger.command(command(checkNotNull(stop), "stack"))).frames.first()
            assertEquals(line, frame.sourceEvidence?.firstLine)
            assertEquals(span.uri, frame.native?.uri)
            val watch = command(stop, "evaluate").copy(frameId = frame.frameId, expression = "BeaconCharge")
            assertEquals("41", courseValue(debugger.command(watch)).evaluation?.display)
        } finally {
            observed.cancel()
        }
    }

    private fun command(
        snapshot: DebugSnapshot,
        action: String,
    ): DebugCommand =
        DebugCommand(
            snapshot.run,
            action,
            null,
            null,
            null,
            snapshot.revision,
            snapshot.sessionId,
            threadId = snapshot.stoppedThreadId,
        )
}
