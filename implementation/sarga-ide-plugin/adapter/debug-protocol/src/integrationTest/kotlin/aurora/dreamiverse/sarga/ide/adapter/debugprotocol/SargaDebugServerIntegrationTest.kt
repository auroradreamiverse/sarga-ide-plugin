package aurora.dreamiverse.sarga.ide.adapter.debugprotocol

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BreakpointBinding
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BreakpointSpec
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildRunRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CapabilitySet
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugCommand
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugFrame
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugLaunchRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugSessionAdoption
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugSessionRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugThread
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.InspectionValue
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.LaunchRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationEvent
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Range
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkDebugAccess
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceSpan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import aurora.dreamiverse.sarga.ide.integration.gradle.GradleAdapter
import aurora.dreamiverse.sarga.ide.integration.sarga.sdk.SargaSdkAdapter
import org.eclipse.lsp4j.debug.CancelArguments
import org.eclipse.lsp4j.debug.CapabilitiesEventArguments
import org.eclipse.lsp4j.debug.ConfigurationDoneArguments
import org.eclipse.lsp4j.debug.ContinueArguments
import org.eclipse.lsp4j.debug.ContinuedEventArguments
import org.eclipse.lsp4j.debug.DisconnectArguments
import org.eclipse.lsp4j.debug.EvaluateArguments
import org.eclipse.lsp4j.debug.ExitedEventArguments
import org.eclipse.lsp4j.debug.InitializeRequestArguments
import org.eclipse.lsp4j.debug.InvalidatedEventArguments
import org.eclipse.lsp4j.debug.NextArguments
import org.eclipse.lsp4j.debug.OutputEventArguments
import org.eclipse.lsp4j.debug.PauseArguments
import org.eclipse.lsp4j.debug.ProcessEventArguments
import org.eclipse.lsp4j.debug.ProcessEventArgumentsStartMethod
import org.eclipse.lsp4j.debug.ProgressEndEventArguments
import org.eclipse.lsp4j.debug.ProgressStartEventArguments
import org.eclipse.lsp4j.debug.ProgressUpdateEventArguments
import org.eclipse.lsp4j.debug.ScopesArguments
import org.eclipse.lsp4j.debug.SetBreakpointsArguments
import org.eclipse.lsp4j.debug.SetExceptionBreakpointsArguments
import org.eclipse.lsp4j.debug.Source
import org.eclipse.lsp4j.debug.SourceBreakpoint
import org.eclipse.lsp4j.debug.StackFrame
import org.eclipse.lsp4j.debug.StackTraceArguments
import org.eclipse.lsp4j.debug.StepInArguments
import org.eclipse.lsp4j.debug.SteppingGranularity
import org.eclipse.lsp4j.debug.StoppedEventArguments
import org.eclipse.lsp4j.debug.TerminateArguments
import org.eclipse.lsp4j.debug.TerminatedEventArguments
import org.eclipse.lsp4j.debug.ThreadEventArguments
import org.eclipse.lsp4j.debug.VariablesArguments
import org.eclipse.lsp4j.debug.VariablesArgumentsFilter
import org.eclipse.lsp4j.debug.launch.DSPLauncher
import org.eclipse.lsp4j.debug.services.IDebugProtocolClient
import org.eclipse.lsp4j.debug.services.IDebugProtocolServer
import org.eclipse.lsp4j.jsonrpc.ResponseErrorException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.function.Function
import java.util.stream.Stream

private const val COURSE_TIMEOUT_SECONDS = 180L
internal const val ATTACH_TIMEOUT_SECONDS = 25L
internal const val DAP_TIMEOUT_SECONDS = 10L

@EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
class SargaDebugServerIntegrationTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun `reports the installed SDK capability failure without building an unsupported debug destination`() {
        val target = target()
        session(target) { server, editor ->
            val options =
                initialize().apply {
                    pathFormat = null
                    supportsProgressReporting = true
                    supportsInvalidatedEvent = false
                    supportsVariableType = false
                }
            val capabilities = server.initialize(options).get(DAP_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            assertTrue(capabilities.supportsConfigurationDoneRequest)
            assertFalse(capabilities.supportsConditionalBreakpoints)
            assertFalse(capabilities.supportsEvaluateForHovers)

            val build = BuildRequest(target, "main", "client", "jvm", "any", null, "compile", grant(target, "compile"))
            val launch = LaunchRequest(target, null, "local", "main", null, null, emptyList(),
                listOf("client"), true, grant(target, "run"))
            val request = BuildRunRequest(build, launch, grant(target, "debug.attach"))
            val failed = assertThrows(ExecutionException::class.java) {
                server.launch(mapOf("sarga" to DapLaunchSelection(request, "client"))).get(25, TimeUnit.SECONDS)
            }
            val reason = failed.cause?.message.orEmpty()
            assertTrue(reason.contains("sdk.unsupported"), reason)
            val started = checkNotNull(editor.progressStart.poll(DAP_TIMEOUT_SECONDS, TimeUnit.SECONDS))
            val ended = checkNotNull(editor.progressEnd.poll(DAP_TIMEOUT_SECONDS, TimeUnit.SECONDS))
            assertEquals("Launch Sarga game", started.title)
            assertEquals(started.progressId, ended.progressId)
            assertTrue(editor.initialized.isEmpty())
            assertFalse(Files.exists(root.resolve("build")))
            server.disconnect(DisconnectArguments()).get(10, TimeUnit.SECONDS)
        }
    }

    @Test
    @Timeout(COURSE_TIMEOUT_SECONDS)
    @EnabledIfEnvironmentVariable(named = "SARGA_UNREAL_MULTIPLAYER_COURSE_PROJECT", matches = ".+")
    fun publishesLiveCourseNativeRoleThroughDap() {
        val target = courseTarget("SARGA_UNREAL_MULTIPLAYER_COURSE_PROJECT")
        SargaSdkAdapter().use { sdk ->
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
            val result = sdk.build(build).events().use { it.toList().last().terminal }
            check(result is Result.Success) { result.toString() }
            val receipt = checkNotNull(result.value.primary)
            withCourseRole(sdk, target, receipt, "server") { dedicatedServer ->
                withCourseRole(sdk, target, receipt, "client") { client ->
                    verifyCourseProcess(target, dedicatedServer, "server")
                    verifyCourseProcess(target, client, "client")
                }
            }
        }
    }

    @Test
    @Timeout(COURSE_TIMEOUT_SECONDS)
    @EnabledIfEnvironmentVariable(named = "SARGA_UNREAL_DAP_COURSE_PROJECT", matches = ".+")
    fun terminatesTheExactOwnedCourseGameAfterConfiguration() {
        val target = courseTarget("SARGA_UNREAL_DAP_COURSE_PROJECT")
        val selected = courseDebugLaunch(target)
        session(target) { server, editor ->
            val options = initialize().apply { supportsProgressReporting = true }
            server.initialize(options).get(DAP_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            cancelCourseStartup(server, editor, selected)
            server.launch(mapOf("sarga" to selected)).get(COURSE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            val process = checkNotNull(editor.processes.poll(DAP_TIMEOUT_SECONDS, TimeUnit.SECONDS))
            assertEquals("game", process.name)
            assertEquals(ProcessEventArgumentsStartMethod.LAUNCH, process.startMethod)
            val running = ProcessHandle.of(process.systemProcessId.toLong()).orElseThrow()
            assertTrue(running.isAlive)
            server.configurationDone(ConfigurationDoneArguments()).get(DAP_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            val unsupported = DisconnectArguments().apply { suspendDebuggee = true }
            val rejected =
                assertThrows(ExecutionException::class.java) {
                    server.disconnect(unsupported).get(DAP_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                }
            assertTrue(
                rejected.cause
                    ?.message
                    .orEmpty()
                    .contains("supported disconnect action"),
            )
            val detach = DisconnectArguments().apply { terminateDebuggee = false }
            val detached =
                assertThrows(ExecutionException::class.java) {
                    server.disconnect(detach).get(DAP_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                }
            assertTrue(
                detached.cause
                    ?.message
                    .orEmpty()
                    .contains("run managed by the editor"),
            )
            assertTrue(running.isAlive)
            server.configurationDone(ConfigurationDoneArguments()).get(DAP_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            val restart = TerminateArguments().apply { restart = true }
            assertDapFailure("own launch", server.terminate(restart))
            assertTrue(running.isAlive)
            server.terminate(TerminateArguments()).get(ATTACH_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            running.onExit().get(ATTACH_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            assertFalse(running.isAlive)
        }
    }

    @Test
    @Timeout(COURSE_TIMEOUT_SECONDS)
    @EnabledIfEnvironmentVariable(named = "SARGA_UNREAL_PACKAGED_COURSE_PROJECT", matches = ".+")
    fun bindsPackagedCppAndLeavesTheEditorOwnedGameRunningAfterTransportCloses() {
        val target = courseTarget("SARGA_UNREAL_PACKAGED_COURSE_PROJECT")
        val source = Path.of(target.workspace.root).resolve("native/Source/Course/Course.cpp").toRealPath()
        val line = Files.readAllLines(source).indexOfFirst { "Course beacon charge:" in it } + 1
        assertTrue(line > 0)
        val request = courseDebugLaunch(target).request
        SargaSdkAdapter().use { owner ->
            val providers = nativeResult(owner.bind(target))
            val build =
                owner.build(request.build).events().use {
                    nativeResult(checkNotNull(it.toList().last().terminal))
                }
            val launch = request.launch.copy(build = checkNotNull(build.primary), destinationId = "desktop-packaged")
            val grant = grant(target, "debug.launch")
            val configured =
                providers.debug.launch(DebugLaunchRequest(launch, grant)).events().use {
                    nativeResult(checkNotNull(it.toList().last().terminal))
                }
            val running = ProcessHandle.of(configured.run.processId.toLong()).orElseThrow()
            try {
                session(target) { server, editor ->
                    val options = initialize().apply { supportsVariableType = false }
                    server.initialize(options).get(DAP_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                    val adoption = DebugSessionAdoption(configured, grant)
                    val wrongTarget = target.copy(graphFingerprint = "previous-course")
                    val wrongBuild = configured.run.build.copy(target = wrongTarget)
                    val wrongRun = configured.run.copy(build = wrongBuild)
                    val changed = adoption.copy(snapshot = configured.copy(run = wrongRun))
                    assertDapFailure("reviewed configuration stop", server.launch(mapOf("sarga" to changed)))
                    server.launch(mapOf("sarga" to adoption)).get(COURSE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                    val points =
                        SetBreakpointsArguments().apply {
                            this.source = Source().apply { path = source.toString() }
                            breakpoints = arrayOf(SourceBreakpoint().apply { this.line = line })
                        }
                    val response = server.setBreakpoints(points).get(DAP_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                    assertTrue(response.breakpoints.single().isVerified)
                    server.configurationDone(ConfigurationDoneArguments()).get(DAP_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                    verifyPackagedBreakpoint(server, editor, source, line)
                }
                assertTrue(running.isAlive)
            } finally {
                nativeResult(owner.stop(configured.run))
                running.onExit().get(ATTACH_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            }
            CourseDapControl.terminateEditorOwned(target, owner, providers.debug, launch, grant)
        }
    }

    @Test
    fun `projects a collision breakpoint and changes frame handles after an observed native stop`() {
        val target = target()
        val source = Files.writeString(root.resolve("Ring.sarga"), "scene()\ncontact()\n").toRealPath()
        val ref = ArtefactRef(root.resolve("ring-preview.jar").toUri(), "jar", "reviewed-ring", target, "compile", null)
        val run = RunRef("client-run", ref, "local", "client", ProcessHandle.current().pid().toString())
        val request = DebugRequest(run, "ring-preview", ref.identity, grant(target, "debug.attach"))
        // The supplied SDK snapshots make this authored collision stop and its exact values repeatable.
        val provider = NativeDebugFixture(request, SourceSpan(source.toUri(), null, Range(8, 15)))
        session(target, provider) { server, editor ->
            server.initialize(initialize()).get(10, TimeUnit.SECONDS)
            server.attach(mapOf("sarga" to request)).get(25, TimeUnit.SECONDS)
            assertTrue(editor.initialized.poll(10, TimeUnit.SECONDS) == true)
            assertEquals(run.role, editor.processes.poll(DAP_TIMEOUT_SECONDS, TimeUnit.SECONDS)?.name)

            val point = SourceBreakpoint().apply { line = 2; condition = "contactDepth > 0.1" }
            val points = SetBreakpointsArguments().apply {
                this.source = Source().apply { path = source.toString() }
                breakpoints = arrayOf(point)
            }
            val installed = server.setBreakpoints(points).get(10, TimeUnit.SECONDS).breakpoints.single()
            assertTrue(installed.isVerified)
            assertEquals(2, installed.line)
            assertEquals("contactDepth > 0.1", provider.replacements.single().single().condition)
            server.configurationDone(ConfigurationDoneArguments()).get(10, TimeUnit.SECONDS)
            assertEquals("entry", editor.stops.poll(10, TimeUnit.SECONDS)?.reason)
            assertTrue(provider.watching.await(10, TimeUnit.SECONDS))
            val thread = server.threads().get(10, TimeUnit.SECONDS).threads.single()
            assertEquals("Game thread", thread.name)
            val stackRequest = StackTraceArguments().apply { threadId = thread.id }
            val before = server.stackTrace(stackRequest).get(10, TimeUnit.SECONDS).stackFrames.single()
            assertEquals(2, before.line)
            val oldScope = server.scopes(ScopesArguments().apply { frameId = before.id })
                .get(10, TimeUnit.SECONDS).scopes.single().variablesReference
            val oldValues = VariablesArguments().apply { variablesReference = oldScope }
            assertEquals("0.05", server.variables(oldValues).get(10, TimeUnit.SECONDS).variables.single().value)
            assertFrameQueries(server, thread.id, oldScope)
            assertUnsupportedControls(server, thread.id, before.id)

            val continued = server.continue_(ContinueArguments().apply { threadId = thread.id })
            assertTrue(continued.get(DAP_TIMEOUT_SECONDS, TimeUnit.SECONDS).allThreadsContinued)
            val running = server.stackTrace(stackRequest).get(DAP_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            assertEquals(0, running.totalFrames)
            assertTrue(running.stackFrames.isEmpty())
            provider.reportStoppedContact("0.22")
            assertEquals("breakpoint", editor.stops.poll(10, TimeUnit.SECONDS)?.reason)
            val stale = assertThrows(ExecutionException::class.java) { server.variables(oldValues).get(10, TimeUnit.SECONDS) }
            assertTrue(stale.cause?.message.orEmpty().contains("stale"))
            val current = server.stackTrace(stackRequest).get(10, TimeUnit.SECONDS).stackFrames.single()
            assertNotEquals(before.id, current.id)
            val scope = server.scopes(ScopesArguments().apply { frameId = current.id })
                .get(10, TimeUnit.SECONDS).scopes.single().variablesReference
            val values = server.variables(VariablesArguments().apply { variablesReference = scope }).get(10, TimeUnit.SECONDS)
            assertEquals("0.22", values.variables.single().value)

            points.breakpoints = emptyArray()
            assertTrue(server.setBreakpoints(points).get(10, TimeUnit.SECONDS).breakpoints.isEmpty())
            assertTrue(provider.replacements.last().isEmpty())
            server.disconnect(DisconnectArguments()).get(10, TimeUnit.SECONDS)
            assertEquals(run, provider.detached)
        }
    }

    @Test
    fun keepsAnUnstartedAdapterUsableAfterTheEditorSendsInvalidRequests() {
        val target = target()
        val path = Files.writeString(root.resolve("Course.sarga"), "startPractice()")
        val request =
            SetBreakpointsArguments().apply {
                source = Source().apply { this.path = path.toString() }
                lines = intArrayOf(1)
            }
        session(target) { server, editor ->
            assertDapFailure("Initialize the adapter", server.attach(emptyMap()))
            assertDapFailure("Initialize the adapter", server.setBreakpoints(request))
            val nonlocal = initialize().apply { pathFormat = "vscode-remote" }
            assertDapFailure("local source paths", server.initialize(nonlocal))
            val uri = initialize().apply { pathFormat = "uri" }
            server.initialize(uri).get(DAP_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            assertDapFailure("already initialized", server.initialize(uri))
            assertDapFailure("active Sarga run", server.configurationDone(ConfigurationDoneArguments()))
            assertDapFailure("active Sarga run", server.threads())
            assertDapFailure("active Sarga run", server.stackTrace(StackTraceArguments()))
            val filters = SetExceptionBreakpointsArguments().apply { filters = arrayOf("cpp_throw") }
            assertDapFailure("supported exception filters", server.setExceptionBreakpoints(filters))
            assertDapFailure("requires a Sarga selection", server.launch(emptyMap()))
            assertDapFailure("requires a Sarga selection", server.attach(emptyMap()))
            val ignored = CancelArguments().apply { progressId = "already-finished" }
            server.cancel(ignored).get(DAP_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            val breakpoint =
                server
                    .setBreakpoints(
                        request,
                    ).get(DAP_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                    .breakpoints
                    .single()
            assertFalse(breakpoint.isVerified)
            assertTrue(breakpoint.message.contains("cannot replace"))
            assertTrue(editor.processes.isEmpty())
            server.disconnect(DisconnectArguments()).get(DAP_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            assertDapFailure("already initialized or closed", server.initialize(uri))
            assertDapFailure("Initialize the adapter", server.attach(emptyMap()))
        }
    }

    private fun courseDebugLaunch(target: TargetRef): DapLaunchSelection {
        val action =
            SargaSdkAdapter().use { sdk ->
                val result = sdk.actions(target)
                check(result is Result.Success) { result.toString() }
                result.value.single { it.id == "plan-archive" }
            }
        val build =
            BuildRequest(
                target,
                action.variant,
                action.roles.single(),
                action.platform,
                action.architecture,
                action.profile,
                action.id,
                grant(target, action.id).copy(selectionFingerprint = action.selectionFingerprint),
                action,
            )
        val launch =
            LaunchRequest(
                target,
                null,
                "local-desktop",
                action.variant,
                ":course-play",
                null,
                emptyList(),
                listOf("main"),
                true,
                grant(target, "run"),
            )
        return DapLaunchSelection(BuildRunRequest(build, launch, grant(target, "debug.attach")), "main")
    }

    private fun withCourseRole(
        sdk: SargaSdkAdapter,
        target: TargetRef,
        receipt: ArtefactRef,
        nativeRole: String,
        action: (RunRef) -> Unit,
    ) {
        val launch =
            LaunchRequest(
                target,
                receipt,
                "local-desktop",
                "jvm",
                ":course-$nativeRole",
                null,
                emptyList(),
                listOf("main"),
                false,
                grant(target, "run"),
            )
        val resolved = sdk.resolve(launch)
        check(resolved is Result.Success) { resolved.toString() }
        val operation = sdk.launch(resolved.value, launch.grant)
        try {
            val ready =
                operation.events().use { events ->
                    events.iterator().asSequence().firstNotNullOfOrNull { event ->
                        val failure = event.terminal as? Result.Failure
                        check(failure == null) {
                            failure?.diagnostics.orEmpty().joinToString { "${it.code}: ${it.message}" }
                        }
                        event.snapshot?.takeIf { it.readiness == "ready" }
                    }
                }
            action(checkNotNull(ready) { "Course $nativeRole ended before the SDK reported readiness." }.roles.single())
        } finally {
            operation.cancel()
            operation.events().use { it.toList() }
        }
    }

    private fun verifyCourseProcess(
        target: TargetRef,
        run: RunRef,
        nativeRole: String,
    ) {
        assertEquals("main", run.role)
        assertEquals(nativeRole, run.nativeBinding?.roleId)
        session(target) { server, editor ->
            server.initialize(initialize()).get(DAP_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            val request = DebugRequest(run, null, run.build.identity, grant(target, "debug.attach"))
            server.attach(mapOf("sarga" to request)).get(ATTACH_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            val process = checkNotNull(editor.processes.poll(DAP_TIMEOUT_SECONDS, TimeUnit.SECONDS))
            assertEquals(nativeRole, process.name)
            assertEquals(run.processId.toInt(), process.systemProcessId)
            assertEquals(ProcessEventArgumentsStartMethod.ATTACH, process.startMethod)
            val detach = DisconnectArguments().apply { terminateDebuggee = false }
            server.disconnect(detach).get(DAP_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        }
        assertTrue(ProcessHandle.of(run.processId.toLong()).orElseThrow().isAlive)
    }

    private fun target() = TargetRef(WorkspaceRef("ring-preview", root.toRealPath().toUri(), 1), ":", "main",
        System.getenv("SARGA_SDK_EXECUTABLE"), "reviewed-graph", SourceDialect.KOTLIN)

    private fun grant(target: TargetRef, action: String) =
        ActionGrant(target.workspace, action, true, target.graphFingerprint, "approved ring preview")
}

private fun cancelCourseStartup(
    server: IDebugProtocolServer,
    editor: DebugEditor,
    selection: DapLaunchSelection,
) {
    val arguments = mapOf("sarga" to selection)
    val starting = server.launch(arguments)
    val opened = checkNotNull(editor.progressStart.poll(ATTACH_TIMEOUT_SECONDS, TimeUnit.SECONDS))
    assertEquals("Launch Sarga game", opened.title)
    assertTrue(opened.cancellable)
    assertDapFailure("select one debugging session", server.launch(arguments))
    val unrelated =
        CancelArguments().apply {
            progressId = "previous-course-launch"
            requestId = 0
        }
    server.cancel(unrelated).get(DAP_TIMEOUT_SECONDS, TimeUnit.SECONDS)
    assertFalse(starting.isDone)
    val cancel = CancelArguments().apply { requestId = checkNotNull(opened.requestId) }
    server.cancel(cancel).get(DAP_TIMEOUT_SECONDS, TimeUnit.SECONDS)
    assertDapFailure("cancelled", starting)
    val closed = checkNotNull(editor.progressEnd.poll(ATTACH_TIMEOUT_SECONDS, TimeUnit.SECONDS))
    assertEquals(opened.progressId, closed.progressId)
    assertTrue(editor.processes.isEmpty())
}

private fun verifyPackagedBreakpoint(
    server: IDebugProtocolServer,
    editor: DebugEditor,
    source: Path,
    line: Int,
) {
    val firstStop = checkNotNull(editor.stops.poll(ATTACH_TIMEOUT_SECONDS, TimeUnit.SECONDS))
    val stack =
        StackTraceArguments().apply {
            threadId = firstStop.threadId
            levels = 1
        }
    val first =
        server
            .stackTrace(stack)
            .get(DAP_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .stackFrames
            .first()
    if (first.line != line || first.source?.path != source.toString()) {
        val resume = ContinueArguments().apply { threadId = firstStop.threadId }
        server.continue_(resume).get(DAP_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        stack.threadId = checkNotNull(editor.stops.poll(ATTACH_TIMEOUT_SECONDS, TimeUnit.SECONDS)).threadId
    }
    val stopped =
        server
            .stackTrace(stack)
            .get(DAP_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .stackFrames
            .first()
    assertEquals(source.toString(), stopped.source.path)
    assertEquals(line, stopped.line)
    val watch =
        EvaluateArguments().apply {
            expression = "BeaconCharge"
            frameId = stopped.id
        }
    val watched = server.evaluate(watch).get(DAP_TIMEOUT_SECONDS, TimeUnit.SECONDS)
    assertEquals("41", watched.result)
    assertNull(watched.type)
    watch.context = "hover"
    assertEquals("41", server.evaluate(watch).get(DAP_TIMEOUT_SECONDS, TimeUnit.SECONDS).result)
    watch.frameId = null
    watch.context = "watch"
    assertEquals("41", server.evaluate(watch).get(DAP_TIMEOUT_SECONDS, TimeUnit.SECONDS).result)
    watch.frameId = Int.MAX_VALUE
    assertDapFailure("stale", server.evaluate(watch))
    val locals = assertBeaconLocals(server, stopped)
    val thread = assertCourseStep(server, editor, stack.threadId, locals)
    CourseDapControl.resumeAndPause(server, editor, source, thread)
}

private fun assertBeaconLocals(
    server: IDebugProtocolServer,
    frame: StackFrame,
): Int {
    val scopes = ScopesArguments().apply { frameId = frame.id }
    val response = server.scopes(scopes).get(DAP_TIMEOUT_SECONDS, TimeUnit.SECONDS)
    val localScope = response.scopes.single { it.presentationHint == "locals" }
    val variables = VariablesArguments().apply { variablesReference = localScope.variablesReference }
    val values = server.variables(variables).get(DAP_TIMEOUT_SECONDS, TimeUnit.SECONDS).variables
    val index = values.indexOfFirst { it.name == "BeaconCharge" }
    assertTrue(index >= 0)
    assertEquals("41", values[index].value)
    assertNull(values[index].type)
    variables.start = index
    variables.count = 1
    val page = server.variables(variables).get(DAP_TIMEOUT_SECONDS, TimeUnit.SECONDS).variables
    assertEquals("BeaconCharge", page.single().name)
    variables.count = -1
    assertDapFailure("valid debugger result range", server.variables(variables))
    return localScope.variablesReference
}

private fun assertCourseStep(
    server: IDebugProtocolServer,
    editor: DebugEditor,
    thread: Int,
    oldScope: Int,
): Int {
    val step =
        NextArguments().apply {
            threadId = thread
            granularity = SteppingGranularity.STATEMENT
        }
    server.next(step).get(DAP_TIMEOUT_SECONDS, TimeUnit.SECONDS)
    val stopped = checkNotNull(editor.stops.poll(ATTACH_TIMEOUT_SECONDS, TimeUnit.SECONDS))
    assertEquals("step", stopped.reason)
    val stale = VariablesArguments().apply { variablesReference = oldScope }
    assertDapFailure("stale", server.variables(stale))
    return stopped.threadId
}

private object CourseDapControl {
    fun resumeAndPause(
        server: IDebugProtocolServer,
        editor: DebugEditor,
        source: Path,
        thread: Int,
    ) {
        val clear =
            SetBreakpointsArguments().apply {
                this.source = Source().apply { path = source.toString() }
                breakpoints = emptyArray()
            }
        val cleared = server.setBreakpoints(clear).get(DAP_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        assertTrue(cleared.breakpoints.isEmpty())
        val resume =
            ContinueArguments().apply {
                threadId = thread
                singleThread = false
            }
        assertTrue(server.continue_(resume).get(DAP_TIMEOUT_SECONDS, TimeUnit.SECONDS).allThreadsContinued)
        val pause = PauseArguments().apply { threadId = thread }
        server.pause(pause).get(DAP_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        val stopped = checkNotNull(editor.stops.poll(ATTACH_TIMEOUT_SECONDS, TimeUnit.SECONDS))
        val threads = server.threads().get(DAP_TIMEOUT_SECONDS, TimeUnit.SECONDS).threads
        assertTrue(threads.any { it.id == stopped.threadId })
    }

    fun terminateEditorOwned(
        target: TargetRef,
        owner: SargaSdkAdapter,
        debugger: SdkDebugAccess,
        launch: LaunchRequest,
        approval: ActionGrant,
    ) {
        val configured =
            debugger.launch(DebugLaunchRequest(launch, approval)).events().use {
                nativeResult(checkNotNull(it.toList().last().terminal))
            }
        val running = ProcessHandle.of(configured.run.processId.toLong()).orElseThrow()
        try {
            DapTestTransport.withServer(target) { backend, executor, adapter ->
                DapTestTransport.connect(backend, executor) { server, editor ->
                    server.initialize(initialize()).get(DAP_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                    val unverified = assertInstanceOf(Result.Failure::class.java, adapter.stop(configured.run))
                    assertEquals("sdk.run-review", unverified.diagnostics.single().code)

                    val adoption = DebugSessionAdoption(configured, approval)
                    server.launch(mapOf("sarga" to adoption)).get(COURSE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                    val process = checkNotNull(editor.processes.poll(DAP_TIMEOUT_SECONDS, TimeUnit.SECONDS))
                    assertEquals(configured.run.processId.toInt(), process.systemProcessId)
                    val wrongRun = configured.run.copy(role = "server")
                    val wrongRole = assertInstanceOf(Result.Failure::class.java, adapter.stop(wrongRun))
                    assertEquals("sdk.run-review", wrongRole.diagnostics.single().code)
                    assertTrue(running.isAlive)

                    server.configurationDone(ConfigurationDoneArguments()).get(DAP_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                    server.terminate(TerminateArguments()).get(ATTACH_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                    running.onExit().get(ATTACH_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                    assertFalse(running.isAlive)
                }
            }
        } finally {
            if (running.isAlive) nativeResult(owner.stop(configured.run))
        }
    }
}

private fun <T> nativeResult(result: Result<T>): T {
    check(result is Result.Success) { result.toString() }
    return result.value
}

internal fun session(
    target: TargetRef,
    native: SdkDebugAccess? = null,
    action: (IDebugProtocolServer, DebugEditor) -> Unit,
) {
    DapTestTransport.withServer(target, native) { server, executor, _ ->
        DapTestTransport.connect(server, executor, action)
    }
}

internal object DapTestTransport {
    fun withServer(
        target: TargetRef,
        native: SdkDebugAccess? = null,
        action: (SargaDebugServer, ExecutorService, SargaSdkAdapter) -> Unit,
    ) {
        Executors.newVirtualThreadPerTaskExecutor().use { executor ->
            SargaSdkAdapter().use { sdk ->
                GradleAdapter().use { gradle ->
                    val configuration = DapConfiguration(target)
                    DebugAdapterMain.create(configuration, sdk, gradle, executor, native ?: sdk).use { server ->
                        action(server, executor, sdk)
                    }
                }
            }
        }
    }

    fun connect(
        server: SargaDebugServer,
        executor: ExecutorService,
        action: (IDebugProtocolServer, DebugEditor) -> Unit,
    ) {
        val loopback = InetAddress.getLoopbackAddress()
        ServerSocket(0, 1, loopback).use { listener ->
            Socket(loopback, listener.localPort).use { clientSocket ->
                listener.accept().use { serverSocket ->
                    val editor = DebugEditor()
                    val backend =
                        DebugAdapterMain.launch(
                            server,
                            serverSocket.getInputStream(),
                            serverSocket.getOutputStream(),
                            executor,
                        )
                    val client =
                        DSPLauncher.createClientLauncher(
                            editor,
                            clientSocket.getInputStream(),
                            clientSocket.getOutputStream(),
                            executor,
                            Function.identity(),
                        )
                    backend.startListening()
                    client.startListening()
                    action(client.remoteProxy, editor)
                }
            }
        }
    }
}

internal fun initialize() =
    InitializeRequestArguments().apply {
        adapterID = "sarga"
        linesStartAt1 = true
        columnsStartAt1 = true
        pathFormat = "path"
        supportsVariableType = true
    }

private fun assertFrameQueries(
    server: IDebugProtocolServer,
    thread: Int,
    scope: Int,
) {
    val page =
        StackTraceArguments().apply {
            threadId = thread
            startFrame = 1
            levels = 1
        }
    val beyond = server.stackTrace(page).get(DAP_TIMEOUT_SECONDS, TimeUnit.SECONDS)
    assertEquals(1, beyond.totalFrames)
    assertTrue(beyond.stackFrames.isEmpty())
    page.startFrame = -1
    assertDapFailure("valid debugger result range", server.stackTrace(page))
    page.threadId = -1
    assertDapFailure("current runtime thread", server.stackTrace(page))
    val variables =
        VariablesArguments().apply {
            variablesReference = scope
            filter = VariablesArgumentsFilter.INDEXED
        }
    assertTrue(
        server
            .variables(variables)
            .get(DAP_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .variables
            .isEmpty(),
    )
}

private fun assertUnsupportedControls(
    server: IDebugProtocolServer,
    thread: Int,
    frame: Int,
) {
    val stepping =
        StepInArguments().apply {
            threadId = thread
            targetId = 1
        }
    assertDapFailure("eligible step-in targets", server.stepIn(stepping))
    val instruction =
        NextArguments().apply {
            threadId = thread
            granularity = SteppingGranularity.INSTRUCTION
        }
    assertDapFailure("requested stepping granularity", server.next(instruction))
    val isolated =
        ContinueArguments().apply {
            threadId = thread
            singleThread = true
        }
    assertDapFailure("isolated thread control", server.continue_(isolated))
    val stale =
        EvaluateArguments().apply {
            frameId = -1
            expression = "contactDepth"
        }
    assertDapFailure("reference is stale", server.evaluate(stale))
    val hover =
        EvaluateArguments().apply {
            frameId = frame
            expression = "contactDepth"
            context = "hover"
        }
    assertDapFailure("evaluate", server.evaluate(hover))
}

internal fun assertDapFailure(
    message: String,
    reply: CompletableFuture<*>,
) {
    val failure = assertThrows(ExecutionException::class.java) { reply.get(DAP_TIMEOUT_SECONDS, TimeUnit.SECONDS) }
    val protocol = assertInstanceOf(ResponseErrorException::class.java, failure.cause)
    assertTrue(protocol.responseError.message.contains(message), protocol.responseError.message)
}

// Records the DAP listener callbacks delivered to an editor over the test connection.
@Suppress("TooManyFunctions")
internal class DebugEditor : IDebugProtocolClient {
    val initialized = LinkedBlockingQueue<Boolean>()
    val capabilityChanges = LinkedBlockingQueue<CapabilitiesEventArguments>()
    val stops = LinkedBlockingQueue<StoppedEventArguments>()
    val processes = LinkedBlockingQueue<ProcessEventArguments>()
    val progressStart = LinkedBlockingQueue<ProgressStartEventArguments>()
    val progressUpdates = LinkedBlockingQueue<ProgressUpdateEventArguments>()
    val progressEnd = LinkedBlockingQueue<ProgressEndEventArguments>()
    val continued = LinkedBlockingQueue<ContinuedEventArguments>()
    val invalidated = LinkedBlockingQueue<InvalidatedEventArguments>()
    val threads = LinkedBlockingQueue<ThreadEventArguments>()
    val exited = LinkedBlockingQueue<ExitedEventArguments>()
    val terminated = LinkedBlockingQueue<Boolean>()
    val outputs = LinkedBlockingQueue<OutputEventArguments>()

    override fun capabilities(args: CapabilitiesEventArguments) {
        capabilityChanges.add(args)
    }

    override fun continued(args: ContinuedEventArguments) {
        continued.add(args)
    }

    override fun invalidated(args: InvalidatedEventArguments) {
        invalidated.add(args)
    }

    override fun thread(args: ThreadEventArguments) {
        threads.add(args)
    }

    override fun exited(args: ExitedEventArguments) {
        exited.add(args)
    }

    override fun terminated(args: TerminatedEventArguments) {
        terminated.add(true)
    }

    override fun output(args: OutputEventArguments) {
        outputs.add(args)
    }

    override fun progressStart(args: ProgressStartEventArguments) {
        progressStart.add(args)
    }

    override fun progressUpdate(args: ProgressUpdateEventArguments) {
        progressUpdates.add(args)
    }

    override fun progressEnd(args: ProgressEndEventArguments) {
        progressEnd.add(args)
    }

    override fun process(args: ProcessEventArguments) {
        processes.add(args)
    }

    override fun initialized() {
        initialized.add(true)
    }

    override fun stopped(args: StoppedEventArguments) {
        stops.add(args)
    }
}

private fun courseTarget(environment: String): TargetRef {
    val course = Path.of(checkNotNull(System.getenv(environment))).toRealPath()
    val project = Files.readAllBytes(course.resolve("sarga.project.json"))
    val graph = MessageDigest.getInstance("SHA-256").digest(project)
    return TargetRef(
        WorkspaceRef("course-role", course.toUri(), 1),
        ":",
        "course",
        checkNotNull(System.getenv("SARGA_SDK_EXECUTABLE")),
        HexFormat.of().formatHex(graph),
        SourceDialect.KOTLIN,
    )
}

internal enum class IncompleteAttachment {
    CLOSED,
    WRONG_OPERATION,
    FINISH_AFTER_CANCEL,
}

internal class NativeDebugFixture(
    val request: DebugRequest,
    private val location: SourceSpan,
    private val additionalControls: ((DebugSnapshot, DebugCommand) -> DebugSnapshot)? = null,
) : SdkDebugAccess {
    val watching = CountDownLatch(1)
    val replacements = mutableListOf<List<BreakpointSpec>>()
    val incompleteAttachments = LinkedBlockingQueue<IncompleteAttachment>()
    val attachmentCompletion = CountDownLatch(1)
    private val sequence = AtomicLong()
    private val reports = LinkedBlockingQueue<OperationEvent<DebugSnapshot>>()
    private val capabilities = CapabilitySet(setOf("breakpoints.replace", "breakpoints.conditional", "resume", "debug.observe"),
        emptyMap(), "fixture-sdk")
    private val thread = DebugThread("engine-game-thread", "Game thread")
    @Volatile
    private var current = paused(0, "0.05", "entry")

    @Volatile
    var detached: RunRef? = null
        private set

    override fun checkManagedAttach(
        target: TargetRef,
        destinationId: String,
    ): Result<Unit> = error("This fixture exercises attachment to a run that already exists.")

    override fun adopt(request: DebugSessionAdoption): Operation<DebugSnapshot> =
        error("Use the installed SDK configuration-stop fixture for session adoption.")

    override fun launch(request: DebugLaunchRequest): Operation<DebugSnapshot> =
        error("Use the installed SDK configuration-stop fixture for direct launch.")

    override fun attach(request: DebugRequest): Operation<DebugSnapshot> {
        assertEquals(this.request, request)
        return object : Operation<DebugSnapshot> {
            override val id = "debug-attach"

            override fun events(): Stream<OperationEvent<DebugSnapshot>> {
                val incomplete = incompleteAttachments.poll()
                if (incomplete == IncompleteAttachment.CLOSED) return Stream.empty()
                val reportedId = if (incomplete == IncompleteAttachment.WRONG_OPERATION) "another-attachment" else id
                val terminal =
                    OperationEvent(
                        reportedId,
                        0,
                        "attach",
                        OperationPhase.COMPLETED,
                        null,
                        emptyList(),
                        emptyList(),
                        Result.success(current),
                    )
                return if (incomplete == IncompleteAttachment.FINISH_AFTER_CANCEL) {
                    val partial =
                        terminal.copy(
                            stage = "native-attach-ready",
                            phase = OperationPhase.RUNNING,
                            terminal = null,
                            snapshot = current,
                        )
                    val completion =
                        Stream.of(terminal.copy(sequence = 1)).map { event ->
                            check(attachmentCompletion.await(ATTACH_TIMEOUT_SECONDS, TimeUnit.SECONDS))
                            event
                        }
                    Stream.concat(Stream.of(partial), completion)
                } else {
                    Stream.of(terminal)
                }
            }

            override fun cancel(): Result<Unit> {
                attachmentCompletion.countDown()
                return Result.success(Unit)
            }
        }
    }

    override fun observe(session: DebugSessionRef): Operation<DebugSnapshot> {
        assertEquals(DebugSessionRef(request.run, current.sessionId), session)
        watching.countDown()
        return object : Operation<DebugSnapshot> {
            override val id = "debug-observe"

            override fun events(): Stream<OperationEvent<DebugSnapshot>> =
                Stream.generate { reports.take() }.takeWhile { event ->
                    if (event.stage == "transport-io-error") throw java.io.IOException("The SDK event channel closed.")
                    event.stage != "transport-closed"
                }

            override fun cancel(): Result<Unit> {
                val why = Diagnostic("fixture.cancelled", "info", "Stopped listening.", null, null, null)
                reports.offer(OperationEvent(id, sequence.getAndIncrement(), "observe", OperationPhase.CANCELLED, null,
                    emptyList(), emptyList(), Result.Failure(listOf(why))))
                return Result.success(Unit)
            }
        }
    }

    @Synchronized
    override fun command(command: DebugCommand): Result<DebugSnapshot> {
        assertEquals(current.sessionId, command.sessionId)
        assertEquals(current.revision, command.scopeRevision)
        when (command.action) {
            "breakpoints.replace" -> {
                val selected = checkNotNull(command.breakpointUpdate)
                assertEquals(location.uri, selected.source)
                replacements += listOf(selected.breakpoints)
                current = current.copy(bindings = selected.breakpoints.map { BreakpointBinding(it, "bound", it.location, null) })
            }
            "resume" -> {
                assertEquals(thread.id, command.threadId)
                current = current.copy(mode = "running", revision = current.revision + 1, frames = emptyList(),
                    stoppedThreadId = null, stopReason = null, allThreadsStopped = false)
            }

            else -> {
                val control = checkNotNull(additionalControls) { "Unexpected native command ${command.action}" }
                current = control(current, command)
            }
        }
        return Result.success(current)
    }

    @Synchronized
    fun reportStoppedContact(depth: String) {
        current = paused(current.revision + 1, depth, "breakpoint").copy(bindings = current.bindings)
        reports.offer(OperationEvent("debug-observe", sequence.getAndIncrement(), "collision", OperationPhase.RUNNING, null,
            emptyList(), emptyList(), null, current))
    }

    @Synchronized
    fun report(
        terminal: Boolean = false,
        update: (DebugSnapshot) -> DebugSnapshot,
    ) {
        current = update(current)
        val phase = if (terminal) OperationPhase.COMPLETED else OperationPhase.RUNNING
        reports.offer(
            OperationEvent(
                "debug-observe",
                sequence.getAndIncrement(),
                "course-role",
                phase,
                null,
                emptyList(),
                emptyList(),
                Result.success(current).takeIf { terminal },
                current.takeUnless { terminal },
            ),
        )
    }

    fun closeObservationTransport(
        failure: Diagnostic? = null,
        ioError: Boolean = false,
    ) {
        val stage =
            when {
                ioError -> "transport-io-error"
                failure != null -> "observer-error"
                else -> "transport-closed"
            }
        val terminal = failure?.let { Result.Failure(listOf(it)) }
        reports.offer(
            OperationEvent(
                "debug-observe",
                sequence.getAndIncrement(),
                stage,
                if (terminal == null) OperationPhase.RUNNING else OperationPhase.FAILED,
                null,
                emptyList(),
                emptyList(),
                terminal,
            ),
        )
    }

    override fun detach(run: RunRef): Result<Unit> {
        detached = run
        return Result.success(Unit)
    }

    private fun paused(revision: Long, depth: String, reason: String) = DebugSnapshot(
        request.run, "paused", revision, capabilities,
        listOf(DebugFrame(thread.id, "contact-frame", "Resolve ring contact", null, location,
            listOf(InspectionValue("contactDepth", "Float", depth, location)))),
        emptyList(), emptyList(), emptyList(), "native-debug", request.world, listOf(thread),
        stoppedThreadId = thread.id, stopReason = reason, allThreadsStopped = true,
    )
}
