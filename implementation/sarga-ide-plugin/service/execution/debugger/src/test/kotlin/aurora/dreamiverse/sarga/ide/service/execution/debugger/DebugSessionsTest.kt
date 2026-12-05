package aurora.dreamiverse.sarga.ide.service.execution.debugger

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BreakpointBinding
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BreakpointSpec
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BreakpointUpdate
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CapabilitySet
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugCommand
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugFrame
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugLaunchRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugSessionRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugSourceEvidence
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugSourceMapping
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugThread
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.GameplayEvent
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.LaunchRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Range
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkRuntimeBinding
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceSpan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.net.URI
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

    @Test
    fun rejectsSnapshotsForAnotherRunOrWorldAndPreservesCurrentThreads() {
        val request = request()
        val state = DebugSessions()
        val attachment = (state.begin(request) as Result.Success).value
        val snapshot = paused(request)
        val thread = snapshot.threads.single()
        val frame = snapshot.frames.single()
        val foreign = request.run.copy(processId = "other-process")
        val previous = snapshot.copy(revision = snapshot.revision - 1)
        assertEquals(Result.Success(Unit), state.accept(attachment, snapshot))

        val invalid =
            listOf(
                snapshot.copy(run = foreign),
                snapshot.copy(sessionId = ""),
                snapshot.copy(mode = ""),
                snapshot.copy(revision = -1),
                snapshot.copy(world = ""),
                snapshot.copy(sessionId = "next-attachment"),
                previous,
                snapshot.copy(frames = listOf(frame.copy(frameId = ""))),
                snapshot.copy(frames = listOf(frame.copy(threadId = ""))),
                snapshot.copy(frames = listOf(frame, frame.copy(title = "Duplicate frame"))),
                snapshot.copy(threads = listOf(thread.copy(id = ""))),
                snapshot.copy(threads = listOf(thread.copy(name = ""))),
                snapshot.copy(threads = listOf(thread, thread.copy(name = "Duplicate thread"))),
                snapshot.copy(stoppedThreadId = ""),
                snapshot.copy(stoppedThreadId = "foreign-thread"),
                snapshot.copy(events = listOf(GameplayEvent(foreign, 1, "breakpoint", "Arena", emptyList(), null))),
            )
        for (report in invalid) {
            assertEquals("debug.snapshot-mismatch", failure(state.accept(attachment, report)))
            assertEquals(snapshot, attachment.snapshot)
        }
        val frameThread = snapshot.copy(threads = emptyList(), stoppedThreadId = frame.threadId)
        assertEquals(Result.Success(Unit), state.accept(attachment, frameThread))
        val marker = GameplayEvent(request.run, 2, "step", "Arena", emptyList(), null)
        assertEquals(Result.Success(Unit), state.accept(attachment, frameThread.copy(events = listOf(marker))))
    }

    @Test
    fun validatesTheExactScopeAndSavedSourceWhenReplacingBreakpoints() {
        val request = request()
        val state = DebugSessions()
        val attachment = (state.begin(request) as Result.Success).value
        val snap = paused(request)
        val frame = snap.frames.single()
        val source = root.resolve("Arena.sarga").toUri()
        val point = BreakpointSpec(SourceSpan(source, 1L, Range(0, 7)), null, 2, null, null)
        val update = BreakpointUpdate(source, "saved-arena", listOf(point))
        val command =
            DebugCommand(
                request.run,
                "breakpoints.replace",
                frame.frameId,
                null,
                null,
                snap.revision,
                snap.sessionId,
                threadId = frame.threadId,
                breakpointUpdate = update,
            )
        assertEquals("debug.not-attached", failure(state.validate(command)))
        assertEquals(Result.Success(Unit), state.accept(attachment, snap))
        assertEquals(Result.Success(attachment), state.validate(command))
        assertEquals(Result.Success(attachment), state.validate(command.copy(threadId = null, breakpointUpdate = null)))
        val invalid =
            listOf(
                command.copy(scopeRevision = null) to "debug.stale-scope",
                command.copy(threadId = "unrelated") to "debug.stale-scope",
                command.copy(frameId = null, threadId = "") to "debug.stale-scope",
                command.copy(frameId = null, threadId = "unrelated") to "debug.stale-scope",
                command.copy(action = "") to "debug.command",
                command.copy(expression = "") to "debug.command",
                command.copy(breakpoint = point) to "debug.breakpoint",
                command.copy(breakpointUpdate = update.copy(source = URI.create("Arena.sarga"))) to "debug.breakpoint",
                command.copy(breakpointUpdate = update.copy(sourceFingerprint = "")) to "debug.breakpoint",
                command.copy(breakpointUpdate = update.copy(breakpoints = listOf(point.copy(hitCount = 0)))) to
                    "debug.breakpoint",
                command.copy(
                    breakpointUpdate = null,
                    breakpoint = point.copy(location = point.location.copy(uri = URI.create("Arena.sarga"))),
                ) to "debug.breakpoint",
                command.copy(
                    breakpointUpdate =
                        update.copy(
                            breakpoints = listOf(point.copy(location = point.location.copy(revision = -1))),
                        ),
                ) to "debug.breakpoint",
            )
        for ((request, expected) in invalid) {
            assertEquals(expected, failure(state.validate(request)))
        }
    }

    @Test
    fun validatesObservationCapabilitiesAndIgnoresAStopReplayedAfterResume() {
        val request = request()
        val state = DebugSessions()
        val attachment = (state.begin(request) as Result.Success).value
        val paused = paused(request)
        val ref = DebugSessionRef(request.run, paused.sessionId)
        assertEquals("debug.not-attached", failure(state.observation(ref)))
        assertEquals("debug.not-attached", failure(state.observe(attachment, paused)))
        assertEquals(Result.Success(Unit), state.accept(attachment, paused))
        assertEquals("debug.not-attached", failure(state.observation(ref.copy(sessionId = "another-session"))))

        val noObservation = paused.copy(capabilities = paused.capabilities.copy(available = emptySet()))
        assertEquals(Result.Success(Unit), state.accept(attachment, noObservation))
        assertEquals("debug.unsupported", failure(state.observation(ref)))
        val reason = Diagnostic("sdk.debug-disabled", "error", "Observations unavailable", null, null, null)
        val declined =
            paused.copy(
                capabilities = paused.capabilities.copy(unavailable = mapOf("debug.observe" to reason)),
            )
        assertEquals(Result.Success(Unit), state.accept(attachment, declined))
        assertEquals("sdk.debug-disabled", failure(state.observation(ref)))

        val running = paused.copy(mode = "running", stoppedThreadId = null)
        assertEquals(Result.Success(Unit), state.accept(attachment, running))
        assertEquals(Result.Success(null), state.observe(attachment, paused))
        assertEquals(running, attachment.snapshot)
        assertEquals("debug.snapshot-mismatch", failure(state.observe(attachment, paused.copy(world = "lobby"))))
        val nextStop = paused.copy(revision = paused.revision + 1)
        assertEquals(Result.Success(nextStop), state.observe(attachment, nextStop))
    }

    @Test
    fun keepsOnlyVerifiedSourceEvidenceForNativeAndAuthoredBreakpoints() {
        val run = request().run
        val authoredPath = Files.writeString(root.resolve("Arena.sarga"), "val collision = true")
        val nativePath = Files.writeString(root.resolve("arena.py"), "collision = True")
        val saved = SourceSpan(authoredPath.toUri(), 1L, Range(4, 13), "saved-arena")
        val native = SourceSpan(nativePath.toUri(), null, Range(0, 9), "generated-arena")
        val spec = BreakpointSpec(saved, null, null, null, null)
        val mapper = DebugSourceMapper()
        val binding = BreakpointBinding(spec, "bound", null, null)
        assertEquals(binding, mapper.projectBinding(binding, run))
        val direct = binding.copy(native = saved)
        assertEquals(direct, mapper.projectBinding(direct, run))

        val proof = DebugSourceEvidence("arena", "arena.py", native.contentDigest, 1, 1, "Arena.sarga", 1, 5)
        val authored = binding.copy(authored = saved.copy(range = Range(4, 10)), sourceEvidence = proof)
        assertEquals(authored, mapper.projectBinding(authored, run))
        val retained = run.copy(nativeBinding = SdkRuntimeBinding(run.build.identity, "local", "client"))
        val bound = binding.copy(native = saved.copy(range = Range(0, 3)))
        assertEquals(bound, mapper.projectBinding(bound, retained))
        val diagnostic = Diagnostic("STALE_GENERATED_SOURCE", "warning", "Rebuild the arena", saved, native, null)
        val invalids =
            listOf(
                authored.copy(sourceEvidence = null, diagnostic = diagnostic),
                authored.copy(authored = saved.copy(contentDigest = null)),
                authored.copy(authored = saved.copy(contentDigest = "older")),
                authored.copy(authored = native),
                authored.copy(authored = saved.copy(revision = -1)),
                bound.copy(native = native),
            )
        for (invalid in invalids) {
            val mapped = mapper.projectBinding(invalid, retained)
            assertEquals("pending", mapped.state)
            assertNull(mapped.authored)
            assertEquals(invalid.diagnostic?.code ?: "debug.mapping-unverified", mapped.diagnostic?.code)
        }
    }

    @Test
    fun dropsFramesThatOfferTheWrongMappingWhileRetainingValidNativeLocations() {
        val run = request().run
        val authored = SourceSpan(root.resolve("Arena.sarga").toUri(), null, Range(4, 13))
        val native = SourceSpan(root.resolve("arena.py").toUri(), 1L, Range(0, 9))
        val mapping = DebugSourceMapping(run.build.identity, native, authored)
        val valid = DebugFrame("main", "frame", "Collision", native, authored, emptyList(), mapping)
        val mapper = DebugSourceMapper()
        val withoutSource = valid.copy(native = null, authored = null, mapping = null)
        assertEquals(withoutSource, mapper.project(withoutSource, run))
        val direct = withoutSource.copy(authored = authored)
        assertEquals(direct, mapper.project(direct, run))

        val invalid =
            listOf(
                valid.copy(mapping = null),
                valid.copy(mapping = mapping.copy(native = native.copy(range = Range(0, 10)))),
                valid.copy(mapping = mapping.copy(authored = authored.copy(range = Range(4, 11)))),
                direct.copy(authored = authored.copy(uri = URI.create("Arena.sarga"))),
                valid.copy(
                    native = native.copy(revision = -1),
                    mapping = mapping.copy(native = native.copy(revision = -1)),
                ),
                valid.copy(
                    authored = authored.copy(revision = -1),
                    mapping = mapping.copy(authored = authored.copy(revision = -1)),
                ),
            )
        for (frame in invalid) {
            val mapped = mapper.project(frame, run)
            assertNull(mapped.authored)
            assertNull(mapped.mapping)
            assertEquals(frame.native?.takeIf { it.revision != -1L }, mapped.native)
        }
    }

    @Test
    fun acceptsOnlyTheExactConfigurationStopAndClearsRejectedSnapshots() {
        val original = request()
        val run = original.run.copy(entryId = ":arena-play")
        val target = checkNotNull(run.build.target)
        val launch =
            LaunchRequest(
                target,
                run.build,
                run.destinationId,
                "development",
                run.entryId,
                null,
                emptyList(),
                listOf(run.role),
                true,
                original.grant.copy(action = "run"),
            )
        val reviewed = DebugLaunchRequest(launch, original.grant.copy(action = "debug.launch"))
        val paused = paused(original.copy(run = run))
        val sessions = DebugSessions()
        val invalid =
            listOf(
                paused.copy(run = run.copy(entryId = ":arena-benchmark")),
                paused.copy(run = run.copy(build = run.build.copy(identity = "older-build"))),
                paused.copy(run = run.copy(destinationId = "remote")),
                paused.copy(run = run.copy(role = "dedicatedServer")),
                paused.copy(mode = "running"),
                paused.copy(stoppedThreadId = null),
            )
        for (snapshot in invalid) {
            assertEquals("debug.launch-mismatch", failure(sessions.beginLaunch(reviewed, snapshot)))
        }
        assertEquals("debug.snapshot-mismatch", failure(sessions.beginLaunch(reviewed, paused.copy(sessionId = ""))))
        val accepted = assertInstanceOf(Result.Success::class.java, sessions.beginLaunch(reviewed, paused))
        assertEquals(paused, (accepted.value as DebugAttachment).snapshot)
        assertEquals("debug.already-attached", failure(sessions.beginLaunch(reviewed, paused)))

        val defaults = reviewed.copy(launch = launch.copy(entry = null, roles = emptyList()))
        assertInstanceOf(Result.Success::class.java, DebugSessions().beginLaunch(defaults, paused))
    }

    private fun paused(request: DebugRequest): DebugSnapshot =
        DebugSnapshot(
            request.run,
            "paused",
            4L,
            CapabilitySet(setOf("debug.observe", "breakpoints.replace"), emptyMap(), "runner"),
            listOf(DebugFrame("physics", "frame-1", "Update collision", null, null, emptyList())),
            emptyList(),
            emptyList(),
            emptyList(),
            "debug-arena",
            request.world,
            listOf(DebugThread("physics", "Physics worker")),
            stoppedThreadId = "physics",
        )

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
