package aurora.dreamiverse.sarga.ide.adapter.debugprotocol

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CapabilitySet
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugFrame
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugThread
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunRef
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

class DapHandlesTest {
    @TempDir
    lateinit var workspace: Path

    @Test
    fun keepsThreadHandlesAndExpiresFrameValuesAfterTheGameResumes() {
        val handles = DapHandles()
        val native = stopped()
        val frame = native.frames.single()
        val variable = DapVariableSource("contact-arm", native = true)
        assertTrue(handles.nativeThreads().isEmpty())
        handles.update(native)
        val thread = checkNotNull(handles.threadId(frame.threadId))
        val firstFrame = handles.frameId(frame)
        val firstVariable = handles.scope(variable)
        assertEquals(frame, handles.nativeFrame(firstFrame))
        assertEquals(variable, handles.scopeReference(firstVariable))
        assertNull(handles.nativeThread(-1))
        assertNull(handles.nativeFrame(-1))
        assertNull(handles.scopeReference(-1))
        handles.update(native.copy(stopReason = "breakpoint"))
        assertEquals(firstFrame, handles.frameId(frame))
        assertEquals(firstVariable, handles.scope(variable))

        handles.update(native.copy(mode = "running", frames = emptyList()))
        assertEquals(thread, handles.threadId(frame.threadId))
        assertNull(handles.nativeFrame(firstFrame))
        assertNull(handles.scopeReference(firstVariable))

        handles.update(native.copy(revision = native.revision + 1))
        assertEquals(thread, handles.threadId(frame.threadId))
        assertNotEquals(firstFrame, handles.frameId(frame))
        assertNotEquals(firstVariable, handles.scope(variable))
        assertNull(handles.nativeFrame(firstFrame))
        assertNull(handles.scopeReference(firstVariable))
    }

    @Test
    fun expiresThreadIdsWhenRolesChangeOrTheSameGameIsReopened() {
        val handles = DapHandles()
        val native = stopped()
        val collision = native.frames.single()
        val streamed = DebugFrame("streamed-content", "scene-load", "Course streaming", null, null, emptyList())
        handles.update(native.copy(mode = "inspection", frames = listOf(collision, streamed)))
        val collisionThread = checkNotNull(handles.threadId(collision.threadId))
        val streamingThread = checkNotNull(handles.threadId(streamed.threadId))
        assertEquals(listOf("Game thread", streamed.threadId), handles.nativeThreads().map { it.name })
        assertEquals(streamed.threadId, handles.nativeThread(streamingThread))
        val streamedFrame = handles.frameId(streamed)

        handles.update(native.copy(mode = "inspection"))
        assertEquals(collisionThread, handles.threadId(collision.threadId))
        assertNull(handles.nativeThread(streamingThread))
        assertNull(handles.nativeFrame(streamedFrame))

        handles.update(native.copy(sessionId = "reopened-practice-course"))
        assertNull(handles.nativeThread(collisionThread))
        val reopenedThread = checkNotNull(handles.threadId(collision.threadId))
        assertNotEquals(collisionThread, reopenedThread)
        handles.clear()
        assertTrue(handles.nativeThreads().isEmpty())
        assertNull(handles.nativeThread(reopenedThread))
        assertNull(handles.threadId(collision.threadId))
    }

    private fun stopped(): DebugSnapshot {
        val build =
            ArtefactRef(workspace.resolve("course.plan").toUri(), "plan-archive", "practice-course", null, null, null)
        val run = RunRef("practice-session", build, "local-desktop", "server", "1718")
        val frame = DebugFrame("game", "contact", "Resolve ring contact", null, null, emptyList())
        return DebugSnapshot(
            run = run,
            mode = "paused",
            revision = 2,
            capabilities = CapabilitySet(setOf("debug.observe"), emptyMap(), "selected-sdk"),
            frames = listOf(frame),
            bindings = emptyList(),
            events = emptyList(),
            diagnostics = emptyList(),
            sessionId = "practice-course",
            threads = listOf(DebugThread(frame.threadId, "Game thread")),
        )
    }
}
