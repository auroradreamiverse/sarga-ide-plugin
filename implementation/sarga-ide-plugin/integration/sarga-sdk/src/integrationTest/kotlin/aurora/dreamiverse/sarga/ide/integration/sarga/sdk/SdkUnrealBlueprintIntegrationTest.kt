package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BreakpointSpec
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BreakpointUpdate
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugCommand
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugLaunchRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugSessionAdoption
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugSessionRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Range
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunRef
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
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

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
        SargaSdkAdapter().use { owner ->
            val archive = fixture.archive(owner)
            val reviewed = fixture.launch(archive).copy(destinationId = "desktop-editor-play", debug = true)
            val approval = fixture.grant("debug.launch")
            val request = DebugLaunchRequest(reviewed, approval)
            val initial = courseValue(courseTerminal(owner.launch(request)))
            val editor = courseEditor(initial.run, fixture.root)
            try {
                checkNotNull(editor) { "Select the Unreal Editor process owned by the Course fixture." }
                SargaSdkAdapter().use { debugger ->
                    val adopted = courseValue(courseTerminal(debugger.adopt(DebugSessionAdoption(initial, approval))))
                    assertEquals(initial.sessionId, adopted.sessionId)
                    assertEquals(initial.revision, adopted.revision)
                    verifyBlueprint(debugger, adopted, locations, nodes)
                    courseValue(debugger.detach(adopted.run))
                    assertTrue(ProcessHandle.of(adopted.run.processId.toLong()).orElseThrow().isAlive)
                }
            } finally {
                stopCourseEditor(owner, initial.run, editor)
            }
        }
    }

    private fun courseEditor(
        run: RunRef,
        root: Path,
    ): ProcessHandle? {
        val handle = ProcessHandle.of(run.processId.toLong()).orElse(null) ?: return null
        val info = handle.info()
        return handle.takeIf {
            info.command().orElse("").endsWith("/UnrealEditor") &&
                info.arguments().orElse(emptyArray()).any { argument ->
                    argument.endsWith(".uproject") && Path.of(argument).normalize().startsWith(root)
                }
        }
    }

    private fun stopCourseEditor(
        owner: SargaSdkAdapter,
        run: RunRef,
        editor: ProcessHandle?,
    ) {
        try {
            courseValue(owner.stop(run))
            if (editor == null) return
            try {
                editor.onExit().get(EDITOR_EXIT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            } catch (_: TimeoutException) {
                println(
                    "Sarga acknowledged Stop for Course run ${run.nativeRunId}. " +
                        "Editor PID ${editor.pid()} remained alive.",
                )
            }
        } finally {
            if (editor?.isAlive == true) {
                editor.destroy()
                try {
                    editor.onExit().get(EDITOR_EXIT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                } catch (_: TimeoutException) {
                    editor.destroyForcibly()
                    editor.onExit().get(EDITOR_EXIT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                }
            }
        }
    }

    private fun verifyBlueprint(
        debugger: SargaSdkAdapter,
        session: DebugSnapshot,
        locations: List<SourceSpan>,
        nodes: List<String>,
    ) {
        assertTrue(checkNotNull(session.run.nativeBinding?.worldId).contains("UEDPIE_0_Course"))
        val first = locations.first()
        val breakpoint = BreakpointSpec(first, null, null, null, null)
        val update = BreakpointUpdate(first.uri, checkNotNull(first.contentDigest), listOf(breakpoint))
        val binding =
            courseValue(debugger.command(session.action("breakpoints.replace").copy(breakpointUpdate = update)))
                .bindings
                .single()
        assertEquals("bound", binding.state)
        assertEquals(first.range.start, binding.authored?.range?.start)
        val frameNodes = verifyStops(debugger, session, locations)
        assertEquals(nodes.map { "/Game/Beacon.Beacon#$it" }, frameNodes)
    }

    private fun verifyStops(
        debugger: SargaSdkAdapter,
        session: DebugSnapshot,
        locations: List<SourceSpan>,
    ): List<String> {
        val observation = debugger.observe(DebugSessionRef(session.run, session.sessionId))
        try {
            courseValue(debugger.command(session.action("resume")))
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

private const val EDITOR_EXIT_TIMEOUT_SECONDS = 5L
