package aurora.dreamiverse.sarga.ide.adapter.debugprotocol

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugCheckpoint
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugCommand
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugFrame
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugSourceEvidence
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugThread
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Range
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceSpan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import org.eclipse.lsp4j.debug.CancelArguments
import org.eclipse.lsp4j.debug.ConfigurationDoneArguments
import org.eclipse.lsp4j.debug.DisconnectArguments
import org.eclipse.lsp4j.debug.ExceptionBreakMode
import org.eclipse.lsp4j.debug.ExceptionFilterOptions
import org.eclipse.lsp4j.debug.ExceptionOptions
import org.eclipse.lsp4j.debug.NextArguments
import org.eclipse.lsp4j.debug.PauseArguments
import org.eclipse.lsp4j.debug.ScopesArguments
import org.eclipse.lsp4j.debug.SetExceptionBreakpointsArguments
import org.eclipse.lsp4j.debug.StackTraceArguments
import org.eclipse.lsp4j.debug.StepInArguments
import org.eclipse.lsp4j.debug.StepOutArguments
import org.eclipse.lsp4j.debug.SteppingGranularity
import org.eclipse.lsp4j.debug.VariablesArguments
import org.eclipse.lsp4j.debug.services.IDebugProtocolServer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

@EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
class DapEventStreamIntegrationTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun keepsProtocolHandlesConsistentAcrossUnsolicitedNativeThreadChangesAndExit() =
        withCourseObservation(root) { server, editor, provider, authored ->
            val oldThread =
                server
                    .threads()
                    .get(DAP_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                    .threads
                    .single()
                    .id
            assertCourseThreadTransition(server, editor, provider, oldThread, authored)
        }

    @Test
    fun rejectsSavedFrameHandlesWhenTheProviderRemovesTheFrameAtTheSameRevision() =
        withCourseObservation(root) { server, editor, provider, _ ->
            val threadResponse = server.threads().get(DAP_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            val thread = threadResponse.threads.single().id
            val stackRequest = StackTraceArguments().apply { threadId = thread }
            val stack = server.stackTrace(stackRequest).get(DAP_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            val frame = ScopesArguments().apply { frameId = stack.stackFrames.single().id }
            val scope =
                server
                    .scopes(frame)
                    .get(DAP_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                    .scopes
                    .single()
            val reference = VariablesArguments().apply { variablesReference = scope.variablesReference }
            val values = server.variables(reference).get(DAP_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            assertEquals("contactDepth", values.variables.single().name)
            provider.report {
                val unloaded = Diagnostic("fixture.frame-removed", "info", "The frame was removed.", null, null, null)
                it.copy(frames = emptyList(), diagnostics = listOf(unloaded))
            }
            val unloaded = checkNotNull(editor.outputs.poll(DAP_TIMEOUT_SECONDS, TimeUnit.SECONDS))
            assertTrue(unloaded.output.contains("fixture.frame-removed"))
            assertDapFailure("stale", server.variables(reference))
            assertDapFailure("stale", server.scopes(frame))
        }

    @Test
    fun projectsNativeDiagnosticsAndKeepsTheSessionUsableAfterTheObserverTransportEnds() =
        withCourseObservation(root) { server, editor, provider, authored ->
            val span = SourceSpan(authored.toUri(), null, Range(0, 5))
            val recent = Diagnostic("course.streaming", "warning", "Course streaming is delayed.", span, null, null)
            provider.report { it.copy(revision = it.revision + 1, diagnostics = listOf(recent)) }
            val diagnostic = checkNotNull(editor.outputs.poll(DAP_TIMEOUT_SECONDS, TimeUnit.SECONDS))
            assertEquals("console", diagnostic.category)
            assertEquals(authored.toUri().toString(), diagnostic.source.path)
            assertEquals(1, diagnostic.line)
            assertTrue(diagnostic.output.contains("Course streaming is delayed."))
            provider.closeObservationTransport()
            val failure = checkNotNull(editor.outputs.poll(DAP_TIMEOUT_SECONDS, TimeUnit.SECONDS))
            assertEquals("stderr", failure.category)
            assertTrue(failure.output.contains("closed runtime events without a result"))
            assertEquals(
                "Game thread",
                server
                    .threads()
                    .get(DAP_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                    .threads
                    .single()
                    .name,
            )
            server.disconnect(DisconnectArguments()).get(DAP_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        }

    @Test
    fun keepsThePausedSessionUsableAfterTheSdkObserverReturnsAnError() =
        withCourseObservation(root) { server, editor, provider, authored ->
            val native = SourceSpan(authored.toUri(), null, Range(0, 5))
            val failure =
                Diagnostic("debug.stream-closed", "error", "The native checkpoint stream ended.", null, native, null)
            provider.closeObservationTransport(failure)
            val notice = checkNotNull(editor.outputs.poll(DAP_TIMEOUT_SECONDS, TimeUnit.SECONDS))
            assertEquals("stderr", notice.category)
            assertEquals(authored.toUri().toString(), notice.source.path)
            assertTrue(notice.output.contains("debug.stream-closed"))
            assertEquals(
                "Game thread",
                server
                    .threads()
                    .get(DAP_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                    .threads
                    .single()
                    .name,
            )
            server.disconnect(DisconnectArguments()).get(DAP_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        }

    @Test
    fun doesNotRepeatCheckpointOutputOrForwardSnapshotsFromAnotherDebugSession() =
        withCourseObservation(root) { server, editor, provider, _ ->
            val first = DebugCheckpoint(1, "attach", "translation", null, null, null, emptyList())
            provider.report { it.copy(revision = it.revision + 1, checkpoint = first) }
            val initial = checkNotNull(editor.outputs.poll(DAP_TIMEOUT_SECONDS, TimeUnit.SECONDS))
            assertTrue(initial.output.contains("translation · attach"))
            provider.report { it.copy(revision = it.revision + 1, checkpoint = first) }
            val second = first.copy(sequence = 2, phase = "completed")
            provider.report { it.copy(revision = it.revision + 1, checkpoint = second) }
            val updated = checkNotNull(editor.outputs.poll(DAP_TIMEOUT_SECONDS, TimeUnit.SECONDS))
            assertTrue(updated.output.contains("translation · completed"))

            provider.report { it.copy(revision = it.revision + 1, sessionId = "other-course-session") }
            val rejected = checkNotNull(editor.outputs.poll(DAP_TIMEOUT_SECONDS, TimeUnit.SECONDS))
            assertTrue(rejected.output.contains("debug.snapshot-mismatch"))
            val response = server.threads().get(DAP_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            assertEquals("Game thread", response.threads.single().name)
            server.disconnect(DisconnectArguments()).get(DAP_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        }

    @Test
    fun reportsObserverIoFailureAndAllowsAnExplicitDetachFromThePausedGame() =
        withCourseObservation(root) { server, editor, provider, _ ->
            provider.closeObservationTransport(ioError = true)
            val notice = checkNotNull(editor.outputs.poll(DAP_TIMEOUT_SECONDS, TimeUnit.SECONDS))
            assertEquals("stderr", notice.category)
            assertTrue(notice.output.contains("The SDK event channel closed."))
            assertTrue(editor.exited.isEmpty())
            server
                .disconnect(
                    DisconnectArguments().apply { terminateDebuggee = false },
                ).get(DAP_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        }

    @Test
    fun rejectsControlsAndExceptionOptionsTheSelectedDebuggerDoesNotAdvertise() =
        withCourseObservation(root) { server, _, _, _ ->
            val thread =
                server
                    .threads()
                    .get(DAP_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                    .threads
                    .single()
                    .id
            val pause = PauseArguments().apply { threadId = thread }
            val stepIn = StepInArguments().apply { threadId = thread }
            val stepOut = StepOutArguments().apply { threadId = thread }
            assertDapFailure("perform pause", server.pause(pause))
            assertDapFailure("perform step-in", server.stepIn(stepIn))
            assertDapFailure("perform step-out", server.stepOut(stepOut))
            stepIn.targetId = 1
            assertDapFailure("eligible step-in targets", server.stepIn(stepIn))
            val lineStep =
                NextArguments().apply {
                    threadId = thread
                    granularity = SteppingGranularity.LINE
                }
            assertDapFailure("requested stepping granularity", server.next(lineStep))

            val filter = ExceptionFilterOptions().apply { filterId = "cpp_throw" }
            val path = ExceptionOptions().apply { breakMode = ExceptionBreakMode.ALWAYS }
            val unsupportedOptions =
                listOf(
                    SetExceptionBreakpointsArguments().apply { filterOptions = arrayOf(filter) },
                    SetExceptionBreakpointsArguments().apply { exceptionOptions = arrayOf(path) },
                )
            for (request in unsupportedOptions) {
                assertDapFailure("supported exception filters", server.setExceptionBreakpoints(request))
            }
            val pauseOnDisconnect = DisconnectArguments().apply { suspendDebuggee = true }
            assertDapFailure("supported disconnect action", server.disconnect(pauseOnDisconnect))
            val stopAttached = DisconnectArguments().apply { terminateDebuggee = true }
            assertDapFailure("supported disconnect action", server.disconnect(stopAttached))
            val cleared =
                SetExceptionBreakpointsArguments().apply {
                    filters = emptyArray()
                    filterOptions = emptyArray()
                    exceptionOptions = emptyArray()
                }
            for (disabled in listOf(SetExceptionBreakpointsArguments(), cleared)) {
                val response = server.setExceptionBreakpoints(disabled).get(DAP_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                assertTrue(response.breakpoints.isEmpty())
            }
            assertEquals(
                "Game thread",
                server
                    .threads()
                    .get(DAP_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                    .threads
                    .single()
                    .name,
            )
        }

    @Test
    fun withdrawsUnavailableNativeControlsAndPreservesStackLabelsWhenSourceIsStale() =
        withCourseObservation(root) { server, editor, provider, authored ->
            val initial = checkNotNull(editor.capabilityChanges.poll(DAP_TIMEOUT_SECONDS, TimeUnit.SECONDS))
            assertTrue(initial.capabilities.supportsConditionalBreakpoints)

            val unavailable = Diagnostic("debug.breakpoint", "warning", "Course source changed.", null, null, null)
            provider.report { current ->
                val stale = SourceSpan(authored.toUri(), null, Range(0, 5), "stale-source-digest")
                current.copy(
                    revision = current.revision + 1,
                    capabilities =
                        current.capabilities.copy(
                            unavailable = mapOf("breakpoints.conditional" to unavailable),
                        ),
                    frames = current.frames.map { it.copy(authored = stale, native = null) },
                )
            }
            val changed = checkNotNull(editor.capabilityChanges.poll(DAP_TIMEOUT_SECONDS, TimeUnit.SECONDS))
            assertEquals(false, changed.capabilities.supportsConditionalBreakpoints)
            val stop = checkNotNull(editor.stops.poll(DAP_TIMEOUT_SECONDS, TimeUnit.SECONDS))
            val stack = StackTraceArguments().apply { threadId = stop.threadId }
            val response = server.stackTrace(stack).get(DAP_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            val frame = response.stackFrames.single()
            assertEquals("Resolve ring contact", frame.name)
            assertNull(frame.source)
            assertEquals(0, frame.line)
            assertEquals(0, frame.column)

            provider.report(terminal = true) { it.copy(mode = "terminated", revision = it.revision + 1) }
            assertTrue(editor.terminated.poll(DAP_TIMEOUT_SECONDS, TimeUnit.SECONDS) == true)
            assertTrue(editor.exited.isEmpty())
        }

    @Test
    fun retriesAttachmentAfterTheSdkClosesEarlyOrReturnsAnotherOperation() =
        withCourseObservation(
            root,
            beforeAttach = { server, editor, provider, request ->
                provider.incompleteAttachments.add(IncompleteAttachment.CLOSED)
                val closed = server.attach(mapOf("sarga" to request))
                assertDapFailure("closed the debugger operation without a result", closed)
                assertTrue(editor.processes.isEmpty())

                provider.incompleteAttachments.add(IncompleteAttachment.WRONG_OPERATION)
                assertDapFailure("event for another operation", server.attach(mapOf("sarga" to request)))
                assertTrue(editor.processes.isEmpty())
            },
        ) { server, editor, _, _ ->
            val process = checkNotNull(editor.processes.poll(DAP_TIMEOUT_SECONDS, TimeUnit.SECONDS))
            assertEquals(ProcessHandle.current().pid().toInt(), process.systemProcessId)
            val attached = server.threads().get(DAP_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            assertEquals("Game thread", attached.threads.single().name)
        }

    @Test
    fun cancelsAnAdmittedAttachmentByProgressIdAndAllowsRetry() =
        withCourseObservation(
            root,
            beforeAttach = { server, editor, provider, request ->
                provider.incompleteAttachments.add(IncompleteAttachment.FINISH_AFTER_CANCEL)
                val pending = server.attach(mapOf("sarga" to request))
                try {
                    val started = checkNotNull(editor.progressStart.poll(DAP_TIMEOUT_SECONDS, TimeUnit.SECONDS))
                    val update = checkNotNull(editor.progressUpdates.poll(DAP_TIMEOUT_SECONDS, TimeUnit.SECONDS))
                    assertEquals("native-attach-ready", update.message)
                    assertEquals(started.progressId, update.progressId)
                    val cancel = CancelArguments().apply { progressId = started.progressId }
                    server.cancel(cancel).get(DAP_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                    assertDapFailure("cancelled", pending)
                    assertEquals(request.run, provider.detached)
                    assertTrue(editor.processes.isEmpty())
                    val ended = checkNotNull(editor.progressEnd.poll(DAP_TIMEOUT_SECONDS, TimeUnit.SECONDS))
                    assertEquals(started.progressId, ended.progressId)
                } finally {
                    provider.attachmentCompletion.countDown()
                }
            },
        ) { server, editor, _, _ ->
            val process = checkNotNull(editor.processes.poll(DAP_TIMEOUT_SECONDS, TimeUnit.SECONDS))
            assertEquals(ProcessHandle.current().pid().toInt(), process.systemProcessId)
            val attached = server.threads().get(DAP_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            assertEquals("Game thread", attached.threads.single().name)
        }

    private fun assertCourseThreadTransition(
        server: IDebugProtocolServer,
        editor: DebugEditor,
        provider: NativeDebugFixture,
        previousThread: Int,
        authored: Path,
    ) {
        provider.report {
            it.copy(
                mode = "running",
                revision = it.revision + 1,
                frames = emptyList(),
                stoppedThreadId = null,
                stopReason = null,
                allThreadsStopped = false,
            )
        }
        assertEquals(previousThread, editor.continued.poll(DAP_TIMEOUT_SECONDS, TimeUnit.SECONDS)?.threadId)
        val running = StackTraceArguments().apply { threadId = previousThread }
        val stackWhileRunning = server.stackTrace(running).get(DAP_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        assertTrue(stackWhileRunning.stackFrames.isEmpty())
        reportStreamedCourse(provider, authored)
        val streaming = checkNotNull(editor.threads.poll(DAP_TIMEOUT_SECONDS, TimeUnit.SECONDS))
        assertEquals("started", streaming.reason)
        val stopped = checkNotNull(editor.stops.poll(DAP_TIMEOUT_SECONDS, TimeUnit.SECONDS))
        assertEquals("pause", stopped.reason)
        assertEquals(streaming.threadId, stopped.threadId)
        val stack = StackTraceArguments().apply { threadId = streaming.threadId }
        val frame =
            server
                .stackTrace(stack)
                .get(DAP_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .stackFrames
                .single()
        assertEquals("Resume streamed course (BP_CourseGate)", frame.name)
        assertEquals(authored.toUri().toString(), frame.source.path)
        val scopes = ScopesArguments().apply { frameId = frame.id }
        assertTrue(
            server
                .scopes(scopes)
                .get(DAP_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .scopes
                .isEmpty(),
        )

        provider.report { it.copy(mode = "running", frames = emptyList(), stoppedThreadId = null) }
        provider.report { it.copy(revision = it.revision + 1, threads = it.threads.dropLast(1)) }
        val invalidated = checkNotNull(editor.invalidated.poll(DAP_TIMEOUT_SECONDS, TimeUnit.SECONDS))
        assertEquals(listOf("stacks", "variables"), invalidated.areas.toList())
        val exited = checkNotNull(editor.threads.poll(DAP_TIMEOUT_SECONDS, TimeUnit.SECONDS))
        assertEquals("exited", exited.reason)
        assertEquals(streaming.threadId, exited.threadId)
        provider.report(
            terminal = true,
        ) { it.copy(mode = "exited", revision = it.revision + 1, exitCode = COURSE_EXIT_CODE) }
        assertEquals(COURSE_EXIT_CODE, editor.exited.poll(DAP_TIMEOUT_SECONDS, TimeUnit.SECONDS)?.exitCode)
        assertTrue(editor.terminated.poll(DAP_TIMEOUT_SECONDS, TimeUnit.SECONDS) == true)
        assertDapFailure("active Sarga run", server.threads())
        val newAttach = server.attach(mapOf("sarga" to provider.request))
        assertDapFailure("Initialize the adapter and select one debugging session", newAttach)
    }
}

internal fun withCourseObservation(
    root: Path,
    additionalControls: ((DebugSnapshot, DebugCommand) -> DebugSnapshot)? = null,
    beforeAttach: (IDebugProtocolServer, DebugEditor, NativeDebugFixture, DebugRequest) -> Unit = { _, _, _, _ -> },
    action: (IDebugProtocolServer, DebugEditor, NativeDebugFixture, Path) -> Unit,
) {
    val workspace = WorkspaceRef("course-editor", root.toRealPath().toUri(), 1)
    val sdk = checkNotNull(System.getenv("SARGA_SDK_EXECUTABLE"))
    val target = TargetRef(workspace, ":", "main", sdk, "reviewed-graph", SourceDialect.KOTLIN)
    val authored = Files.writeString(root.resolve("Course.sarga"), "startPractice()\n")
    val span = SourceSpan(authored.toUri(), null, Range(0, 5))
    val ref =
        ArtefactRef(root.resolve("course.plan").toUri(), "plan-archive", "reviewed-course", target, null, null)
    val run = RunRef("course-role", ref, "local-desktop", "main", ProcessHandle.current().pid().toString())
    val grant =
        ActionGrant(workspace, "debug.attach", true, target.graphFingerprint, "Review the Course debug session")
    val request = DebugRequest(run, null, ref.identity, grant)
    val provider = NativeDebugFixture(request, span, additionalControls)
    session(target, provider) { server, editor ->
        val options =
            initialize().apply {
                pathFormat = "uri"
                supportsInvalidatedEvent = true
                supportsProgressReporting = true
            }
        server.initialize(options).get(DAP_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        beforeAttach(server, editor, provider, request)
        server.attach(mapOf("sarga" to request)).get(ATTACH_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        server.configurationDone(ConfigurationDoneArguments()).get(DAP_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        assertEquals("entry", editor.stops.poll(DAP_TIMEOUT_SECONDS, TimeUnit.SECONDS)?.reason)
        assertTrue(provider.watching.await(DAP_TIMEOUT_SECONDS, TimeUnit.SECONDS))
        action(server, editor, provider, authored)
    }
}

private fun reportStreamedCourse(
    provider: NativeDebugFixture,
    source: Path,
) {
    val streaming = DebugThread("content-streaming", "Course streaming")
    val proof = DebugSourceEvidence("unreal.blueprint", "BP_CourseGate", null, 1, 1, null, null, null)
    val authored = SourceSpan(source.toUri(), null, Range(0, 5))
    val frame =
        DebugFrame(
            streaming.id,
            "open-streamed-zone",
            "Resume streamed course",
            null,
            authored,
            emptyList(),
            sourceEvidence = proof,
        )
    provider.report {
        it.copy(
            mode = "paused",
            revision = it.revision + 1,
            threads = it.threads + streaming,
            frames = listOf(frame),
            stoppedThreadId = streaming.id,
            allThreadsStopped = true,
        )
    }
}

private const val COURSE_EXIT_CODE = 7
