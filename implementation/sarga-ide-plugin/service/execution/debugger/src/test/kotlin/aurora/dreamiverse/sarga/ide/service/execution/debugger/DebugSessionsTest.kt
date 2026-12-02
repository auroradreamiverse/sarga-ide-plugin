package aurora.dreamiverse.sarga.ide.service.execution.debugger

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BreakpointBinding
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BreakpointSpec
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BreakpointUpdate
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CapabilitySet
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugCommand
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugFrame
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugSessionRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugSourceMapping
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugThread
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Range
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceSpan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

class DebugSessionsTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun `validates session revisions and capabilities and rejects results from an old attachment`() {
        val request = request()
        val sessions = DebugSessions()
        val attachment = (sessions.begin(request) as Result.Success).value
        assertEquals("debug.already-attached", failure(sessions.begin(request)))
        val snapshot = DebugSnapshot(
            request.run, "paused", 4, CapabilitySet(setOf("variables", "breakpoint"), emptyMap(), "sdk"),
            listOf(DebugFrame("client-main", "frame-1", "Update collision", null, null, emptyList())), emptyList(),
            emptyList(), emptyList(), "debug-1", "arena",
        )
        assertEquals("debug.snapshot-mismatch", failure(sessions.accept(attachment, snapshot.copy(world = "lobby"))))
        assertEquals(Result.Success(Unit), sessions.accept(attachment, snapshot))
        val current = DebugCommand(request.run, "variables", "frame-1", null, null, 4L, "debug-1")
        assertInstanceOf(Result.Success::class.java, sessions.validate(current))
        assertEquals("debug.stale-scope", failure(sessions.validate(current.copy(scopeRevision = 3))))
        assertEquals("debug.stale-scope", failure(sessions.validate(current.copy(frameId = "server-frame"))))
        assertEquals("debug.unsupported", failure(sessions.validate(current.copy(action = "step-over"))))

        val badHitCount = BreakpointSpec(SourceSpan(root.resolve("Arena.sarga").toUri(), 1, Range(0, 5)), null, 0, null, null)
        assertEquals("debug.breakpoint", failure(sessions.validate(current.copy(action = "breakpoint", breakpoint = badHitCount))))
        sessions.remove(attachment)
        val new = (sessions.begin(request) as Result.Success).value
        assertEquals(Result.Success(Unit), sessions.accept(new, snapshot.copy(sessionId = "debug-2")))
        sessions.remove(attachment)
        assertEquals("debug.not-attached", failure(sessions.accept(attachment, snapshot.copy(revision = 8))))
        assertEquals("debug.stale-scope", failure(sessions.validate(current)))
        assertInstanceOf(Result.Success::class.java, sessions.validate(current.copy(sessionId = "debug-2")))
    }

    @Test
    fun `a delayed observation cannot overwrite a newer paused frame or replace a different source`() {
        val request = request()
        val state = DebugSessions()
        val attached = (state.begin(request) as Result.Success).value
        val first = DebugSnapshot(request.run, "paused", 3,
            CapabilitySet(setOf("debug.observe", "breakpoints.replace"), emptyMap(), "runner"),
            emptyList(), emptyList(), emptyList(), emptyList(), "selected", request.world,
            listOf(DebugThread("physics", "Physics worker")), stoppedThreadId = "physics")
        assertEquals(Result.Success(Unit), state.accept(attached, first))
        val ref = DebugSessionRef(request.run, first.sessionId)
        assertEquals(Result.Success(attached), state.observation(ref))
        val current = first.copy(revision = 8, stopReason = "breakpoint")
        assertEquals(Result.Success(current), state.observe(attached, current))
        assertEquals(Result.Success(null), state.observe(attached, first))
        assertEquals(current, attached.snapshot)
        assertEquals("debug.snapshot-mismatch", failure(state.observe(attached, first.copy(sessionId = "another"))))

        val source = root.resolve("Arena.sarga").toUri()
        val wrong = BreakpointSpec(SourceSpan(root.resolve("Other.sarga").toUri(), 1, Range(0, 0)), null, 2, null, null)
        val change = DebugCommand(request.run, "breakpoints.replace", null, null, null, 8, ref.sessionId,
            threadId = "physics", breakpointUpdate = BreakpointUpdate(source, "saved-content", listOf(wrong)))
        assertEquals("debug.breakpoint", failure(state.validate(change)))
        assertEquals(Result.Success(attached), state.validate(change.copy(
            breakpointUpdate = BreakpointUpdate(source, "saved-content", emptyList()),
        )))
    }

    @Test
    fun `maps generated frame and breakpoint locations only for the selected build`() {
        val run = request().run
        val authoredFile = Files.writeString(root.resolve("Arena.sarga"), "val collision = true")
        val generatedFile = Files.writeString(root.resolve("Arena.kt"), "val generatedCollision = true")
        val authored = SourceSpan(authoredFile.toUri(), 1, Range(4, 13))
        val native = SourceSpan(generatedFile.toUri(), null, Range(4, 22))
        val map = DebugSourceMapping(run.build.identity, native, authored)
        val frame = DebugFrame("main", "frame", "Collision", native, authored, emptyList(), map)
        val binding = BreakpointBinding(BreakpointSpec(authored, null, null, null, null), "bound", native, null, map)
        val mapper = DebugSourceMapper()

        assertEquals(frame, mapper.project(frame, run))
        assertEquals(binding, mapper.projectBinding(binding, run))
        val otherRun = run.copy(build = run.build.copy(identity = "old-build"))
        val unmapped = mapper.project(frame, otherRun)
        assertEquals(native, unmapped.native)
        assertNull(unmapped.authored)
        val unchecked = mapper.projectBinding(binding, otherRun)
        assertEquals("pending", unchecked.state)
        assertEquals(native, unchecked.native)
        assertEquals("debug.mapping-unverified", unchecked.diagnostic?.code)
    }

    private fun request(): DebugRequest {
        val workspace = WorkspaceRef("arena", root.toUri(), 1)
        val target = TargetRef(workspace, ":game", "client", "sarga", "graph", SourceDialect.KOTLIN)
        val artefact = ArtefactRef(root.resolve("arena.jar").toUri(), "jar", "compiled", target, "build", null)
        val run = RunRef("run", artefact, "local", "client", "124")
        return DebugRequest(run, "arena", artefact.identity,
            ActionGrant(workspace, "debug.attach", true, target.graphFingerprint, "approved"))
    }

    private fun failure(result: Result<*>): String =
        assertInstanceOf(Result.Failure::class.java, result).diagnostics.single().code
}
