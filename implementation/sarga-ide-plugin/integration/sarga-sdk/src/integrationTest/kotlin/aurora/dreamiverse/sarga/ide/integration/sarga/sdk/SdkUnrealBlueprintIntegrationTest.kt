package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BreakpointSpec
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BreakpointUpdate
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugCommand
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugSessionRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Range
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceSpan
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import java.nio.file.Files

@EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
@EnabledIfEnvironmentVariable(named = "SARGA_UNREAL_BLUEPRINT_COURSE_PROJECT", matches = ".+")
@EnabledOnOs(OS.MAC, architectures = ["aarch64"])
@Timeout(COURSE_DEBUG_TIMEOUT)
class SdkUnrealBlueprintIntegrationTest {
    @Test
    fun mapsLiveBlueprintBreakpointsAndStepsToTheSavedSargaSource() {
        val fixture = SdkCourseDebugFixture("SARGA_UNREAL_BLUEPRINT_COURSE_PROJECT")
        val definitions = fixture.root.resolve("src/main/sarga/example/Course.sarga")
        val nodes = Files.readAllLines(fixture.root.resolve("native/graph-nodes.txt"))
        val source = Files.readString(definitions)
        val locations =
            nodes.map { node ->
                val definition = source.indexOf("UnrealBlueprintSource(\"/Game/Beacon.Beacon\", \"$node\"")
                require(definition >= 0)
                SourceSpan(definitions.toUri(), null, Range(definition, definition), sdkFixtureDigest(definitions))
            }
        SargaSdkAdapter().use { runner ->
            SargaSdkAdapter().use { debugger ->
                courseValue(debugger.bind(fixture.target))
                fixture.inspectRun(runner, fixture.launch(fixture.archive(runner))) { ref ->
                    assertTrue(checkNotNull(ref.nativeBinding?.worldId).contains("UEDPIE_0_Course"))
                    val request = DebugRequest(ref, null, ref.build.identity, fixture.grant("debug.attach"))
                    val attachment = courseTerminal(debugger.attach(request))
                    if (attachment is Result.Failure) {
                        val unavailable = attachment.diagnostics.single()
                        assertEquals("LIVE_DEBUG_UNAVAILABLE", unavailable.code)
                        assertEquals("unsupportedOperation", unavailable.category)
                        assertTrue(ProcessHandle.of(ref.processId.toLong()).orElseThrow().isAlive)
                        return@inspectRun
                    }
                    val session = courseValue(attachment)
                    val first = locations.first()
                    val breakpoint = BreakpointSpec(first, null, null, null, null)
                    val update = BreakpointUpdate(first.uri, checkNotNull(first.contentDigest), listOf(breakpoint))
                    val binding =
                        courseValue(
                            debugger.command(session.action("breakpoints.replace").copy(breakpointUpdate = update)),
                        ).bindings
                            .single()
                    assertEquals("bound", binding.state)
                    assertEquals(first.range.start, binding.authored?.range?.start)
                    val frameNodes = verifyStops(debugger, session, locations)
                    assertEquals(nodes.map { "/Game/Beacon.Beacon#$it" }, frameNodes)
                    courseValue(debugger.detach(ref))
                    assertTrue(ProcessHandle.of(ref.processId.toLong()).orElseThrow().isAlive)
                    courseValue(runner.stop(ref))
                }
            }
        }
    }

    private fun verifyStops(
        debugger: SargaSdkAdapter,
        session: DebugSnapshot,
        locations: List<SourceSpan>,
    ): List<String> {
        val observation = debugger.observe(DebugSessionRef(session.run, session.sessionId))
        try {
            val first = laterStop(observation, session.revision)
            val frame = courseValue(debugger.command(first.action("stack"))).frames.first()
            assertEquals(locations[0].range.start, frame.authored?.range?.start)
            assertEquals(locations[0].contentDigest, frame.authored?.contentDigest)
            val evaluate = first.action("evaluate").copy(frameId = frame.frameId, expression = "self.BeaconCount")
            val result = courseValue(debugger.command(evaluate)).evaluation
            assertEquals("41", result?.display)
            assertEquals("int32", result?.type)
            courseValue(debugger.command(first.action("step-in")))
            val second = laterStop(observation, first.revision)
            val nextFrame = courseValue(debugger.command(second.action("stack"))).frames.first()
            assertEquals(locations[1].range.start, nextFrame.authored?.range?.start)
            assertNotEquals(first.revision, second.revision)
            return listOf(frame, nextFrame).map { checkNotNull(it.sourceEvidence).nativeInputId }
        } finally {
            observation.cancel()
        }
    }

    private fun laterStop(
        observation: Operation<DebugSnapshot>,
        after: Long,
    ): DebugSnapshot =
        checkNotNull(
            observation.events().use { events ->
                events
                    .map { it.snapshot }
                    .filter { it?.stoppedThreadId != null && it.revision > after }
                    .findFirst()
                    .orElseThrow()
            },
        )

    private fun DebugSnapshot.action(action: String): DebugCommand =
        DebugCommand(run, action, null, null, null, revision, sessionId, threadId = stoppedThreadId)
}
