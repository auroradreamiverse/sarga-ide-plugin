package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.intellij.execution.executors.DefaultDebugExecutor
import com.intellij.execution.impl.ConsoleViewImpl
import com.intellij.execution.ui.RunContentManager
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.WriteAction
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.util.PathUtil
import com.intellij.xdebugger.XDebugProcess
import com.intellij.xdebugger.XDebugProcessStarter
import com.intellij.xdebugger.XDebugSession
import com.intellij.xdebugger.XDebuggerManager
import com.intellij.xdebugger.breakpoints.XBreakpointType
import com.intellij.xdebugger.breakpoints.XLineBreakpoint
import com.intellij.xdebugger.impl.XDebugSessionImpl
import com.intellij.xdebugger.impl.ui.XDebugSessionTab
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.IOException
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

internal class IntellijDebuggerTransportTest : IntellijSdkPlatformTestCase() {
    fun testAttachingUsesUriPositionsAndRoutesControlsToTheSuspendedThread() =
        withDebugger { fixture ->
            val state = AtomicReference<IntellijDebuggerUpdate>()
            val session = open(fixture, report = { if (it.state != null) state.set(it) })
            val initialized = fixture.awaitCommand("initialize").getAsJsonObject("arguments")
            assertEquals("sarga", initialized.get("adapterID").asString)
            assertEquals("uri", initialized.get("pathFormat").asString)
            assertTrue(initialized.get("linesStartAt1").asBoolean)
            assertTrue(initialized.get("columnsStartAt1").asBoolean)
            val attach = fixture.awaitCommand("attach").getAsJsonObject("arguments").getAsJsonObject("run")
            assertEquals(fixture.run.id, attach.get("id").asString)
            assertEquals(fixture.run.role, attach.get("role").asString)
            fixture.awaitCommand("configurationDone")
            await("output from both protocol and stderr") {
                val text = consoleText(session)
                "Debugger configured." in text && "Debugger peer stderr." in text
            }

            withContext(Dispatchers.EDT) { session.debugProcess.startPausing() }
            assertEquals(2, fixture.threadFor("pause"))
            await("the stopped runtime frame") {
                withContext(Dispatchers.EDT) {
                    session.isSuspended && session.currentPosition?.line == 1
                }
            }
            assertEquals(fixture.run, state.get()?.run)
            assertEquals("Paused", state.get()?.state)
            assertTrue(
                state
                    .get()
                    ?.detail
                    .orEmpty()
                    .contains("renderStep"),
            )
            withContext(Dispatchers.EDT) {
                val active = session.suspendContext?.activeExecutionStack as SargaExecutionStack
                assertEquals(7, active.threadId)
                assertEquals(fixture.source, session.currentPosition?.file)
                assertEquals(
                    listOf(2, 7),
                    session.suspendContext?.executionStacks?.map { (it as SargaExecutionStack).threadId },
                )
                session.debugProcess.startStepOver(session.suspendContext)
            }
            assertEquals(7, fixture.threadFor("next"))
            withContext(Dispatchers.EDT) { session.debugProcess.startStepInto(session.suspendContext) }
            assertEquals(7, fixture.threadFor("stepIn"))
            withContext(Dispatchers.EDT) { session.debugProcess.startStepOut(session.suspendContext) }
            assertEquals(7, fixture.threadFor("stepOut"))
            withContext(Dispatchers.EDT) { session.debugProcess.resume(session.suspendContext) }
            assertEquals(7, fixture.threadFor("continue"))
            await("the editor to resume") { withContext(Dispatchers.EDT) { !session.isSuspended } }
            withContext(Dispatchers.EDT) { session.stop() }
            assertFalse(fixture.terminatesDebuggee())
            assertEquals("Disconnected", state.get()?.state)
            assertTrue(state.get()?.finished == true)
        }

    fun testLaunchRegistersConditionalBreakpointsBeforeConfiguringAndKeepsMutingInSync() =
        withDebugger { fixture ->
            val manager = XDebuggerManager.getInstance(project).breakpointManager
            val type = checkNotNull(XBreakpointType.EXTENSION_POINT_NAME.findExtension(SargaBreakpointType::class.java))
            val breakpoint =
                withContext(Dispatchers.EDT) {
                    WriteAction.compute<XLineBreakpoint<SargaBreakpointProperties>, RuntimeException> {
                        manager.addLineBreakpoint(type, fixture.source.url, 1, SargaBreakpointProperties()).also {
                            it.setCondition("visible")
                            it.setLogExpression("frameName")
                        }
                    }
                }
            try {
                val session = open(fixture, ownsRun = true)
                fixture.awaitCommand("launch")
                val args = fixture.awaitCommand("setBreakpoints").getAsJsonObject("arguments")
                assertEquals(fixture.file, Path.of(URI(args.getAsJsonObject("source").get("path").asString)))
                val installed = args.getAsJsonArray("breakpoints").single().asJsonObject
                assertEquals(2, installed.get("line").asInt)
                assertEquals("visible", installed.get("condition").asString)
                assertEquals("frameName", installed.get("logMessage").asString)
                fixture.awaitCommand("configurationDone")
                val initial = fixture.commands()
                assertTrue(initial.indexOf("setBreakpoints") < initial.indexOf("configurationDone"))

                withContext(Dispatchers.EDT) { session.setBreakpointMuted(true) }
                fixture.awaitBreakpoints { it.isEmpty }
                withContext(Dispatchers.EDT) { session.setBreakpointMuted(false) }
                fixture.awaitBreakpoints { !it.isEmpty }
                withContext(Dispatchers.EDT) {
                    WriteAction.run<RuntimeException> { manager.removeBreakpoint(breakpoint) }
                }
                fixture.awaitBreakpoints { it.isEmpty }
                withContext(Dispatchers.EDT) { session.stop() }
                assertTrue(fixture.terminatesDebuggee())
            } finally {
                withContext(NonCancellable + Dispatchers.EDT) {
                    WriteAction.run<RuntimeException> {
                        if (breakpoint in manager.allBreakpoints) manager.removeBreakpoint(breakpoint)
                    }
                }
            }
        }

    fun testOwnedRunDetachesOnlyForTheExactReceiptAndProcess() =
        withDebugger { fixture ->
            val session = open(fixture, ownsRun = true)
            fixture.awaitCommand("configurationDone")
            assertFalse(SargaDebugProcess.detach(project, fixture.run.copy(id = "other-run")))
            assertFalse(SargaDebugProcess.detach(project, fixture.run.copy(role = "server")))
            assertFalse(SargaDebugProcess.detach(project, fixture.run.copy(processId = "42")))
            assertFalse(
                SargaDebugProcess.detach(project, fixture.run.copy(build = fixture.run.build.copy(identity = "new"))),
            )
            assertFalse(fixture.commands().contains("disconnect"))
            assertTrue(withContext(Dispatchers.EDT) { session in XDebuggerManager.getInstance(project).debugSessions })
            assertTrue(SargaDebugProcess.detach(project, fixture.run))
            assertFalse(fixture.terminatesDebuggee())
            await("the detached session to close") { !isActive(session) }
            assertFalse(SargaDebugProcess.detach(project, fixture.run))
        }

    fun testStoppedEventForAnUnknownThreadLoadsTheFirstAvailableStack() =
        withDebugger("fallback") { fixture ->
            val session = open(fixture)
            fixture.awaitCommand("configurationDone")
            withContext(Dispatchers.EDT) { session.debugProcess.startPausing() }
            assertEquals(2, fixture.threadFor("stackTrace"))
            await("the fallback stack to be presented") { withContext(Dispatchers.EDT) { session.isSuspended } }
            assertEquals(
                2,
                withContext(Dispatchers.EDT) {
                    (session.suspendContext?.activeExecutionStack as SargaExecutionStack).threadId
                },
            )
        }

    fun testEmptyThreadListExplainsWhyPauseCannotBeSent() =
        withDebugger("empty") { fixture ->
            val session = open(fixture)
            fixture.awaitCommand("configurationDone")
            withContext(Dispatchers.EDT) { session.debugProcess.startPausing() }
            fixture.awaitCommand("threads")
            await("the missing thread diagnostic") { "No runtime thread is available." in consoleText(session) }
            assertFalse(fixture.commands().contains("pause"))
            assertFalse(withContext(Dispatchers.EDT) { session.isSuspended })
        }

    fun testRejectedAttachClosesTheAdapterWithoutTerminatingTheRuntime() =
        withDebugger("reject") { fixture ->
            val session = open(fixture)
            fixture.awaitCommand("attach")
            assertFalse(fixture.terminatesDebuggee())
            await("the rejected session to close") { !isActive(session) }
            assertFalse(fixture.commands().contains("configurationDone"))
        }

    fun testAdapterExitClosesTheSessionWithoutSubmittingDisconnectToAClosedPeer() =
        withDebugger("exit") { fixture ->
            val session = open(fixture)
            fixture.awaitCommand("configurationDone")
            await("the process exit to close the debug session") { !isActive(session) }
            assertEquals(17, fixture.child.get()?.exitValue())
            assertFalse(fixture.commands().contains("disconnect"))
        }

    fun testFailureToStartTheAdapterRemovesTheInitialSession() =
        withDebugger { fixture ->
            val session = open(fixture, starter = { throw IOException("The debug adapter cannot be started.") })
            await("the failed session to be removed") { !isActive(session) }
            assertTrue(fixture.commands().isEmpty())
        }

    fun testRejectedInitializeNeverAttachesToTheSelectedRuntime() =
        withDebugger("reject-initialize") { fixture ->
            val session = open(fixture)
            fixture.awaitCommand("initialize")
            await("the initialization failure to close its session") { !isActive(session) }
            assertFalse("attach" in fixture.commands())
            assertFalse("launch" in fixture.commands())
            assertFalse(fixture.terminatesDebuggee())
        }

    fun testRejectedConfigurationClosesOnlyTheExternalAttach() =
        withDebugger("reject-configuration") { fixture ->
            val session = open(fixture)
            fixture.awaitCommand("configurationDone")
            await("the rejected configuration to stop its session") { !isActive(session) }
            assertFalse(fixture.terminatesDebuggee())
        }

    fun testRejectedConfigurationShutsDownOnlyTheDebuggeeTheSessionOwns() =
        withDebugger("reject-configuration") { fixture ->
            val session = open(fixture, ownsRun = true)
            fixture.awaitCommand("launch")
            fixture.awaitCommand("configurationDone")
            await("the rejected launch to close its debugger") { !isActive(session) }
            assertTrue(fixture.terminatesDebuggee())
        }

    fun testTerminatedRuntimeClosesTheAdapterWithoutTerminatingAnAttachedRunAgain() =
        withDebugger("terminated") { fixture ->
            val session = open(fixture)
            fixture.awaitCommand("attach")
            await("DAP termination to close the external attach") { !isActive(session) }
            assertFalse(fixture.terminatesDebuggee())
        }

    fun testSuccessfulAdapterExitDoesNotPostADisconnectToTheClosedPeer() =
        withDebugger("clean-exit") { fixture ->
            val session = open(fixture)
            fixture.awaitCommand("configurationDone")
            await("the successful adapter exit to close the session") { !isActive(session) }
            assertEquals(0, checkNotNull(fixture.child.get()).exitValue())
            assertFalse("disconnect" in fixture.commands())
        }

    fun testStderrProtocolEventRemainsVisibleAlongsideStandardAdapterOutput() =
        withDebugger("stderr-event") { fixture ->
            val session = open(fixture)
            fixture.awaitCommand("configurationDone")
            await("both DAP output channels") {
                val text = consoleText(session)
                text.contains("Debugger configured.") && text.contains("Native breakpoint condition failed.")
            }
            assertTrue(isActive(session))
        }

    fun testStoppedWithoutThreadsNeverCreatesAFictionalStackFrame() =
        withDebugger("stopped-empty") { fixture ->
            val session = open(fixture)
            fixture.awaitCommand("threads")
            assertFalse("stackTrace" in fixture.commands())
            withContext(Dispatchers.EDT) {
                assertNull(session.currentPosition)
                assertFalse(session.isSuspended)
            }
        }

    fun testFailureToReadTheStoppedStackReportsThePeerReasonWithoutDisplayingAFrame() =
        withDebugger("reject-stack") { fixture ->
            val session = open(fixture)
            fixture.awaitCommand("configurationDone")
            withContext(Dispatchers.EDT) { session.debugProcess.startPausing() }
            fixture.awaitCommand("stackTrace")
            await("the rejected stack diagnostic") { consoleText(session).contains("The stopped frame expired.") }
            withContext(Dispatchers.EDT) { assertNull(session.currentPosition) }
            assertTrue(isActive(session))
        }

    fun testUnavailablePauseDoesNotMoveTheCursorOrCloseTheDebugger() =
        withDebugger("reject-control") { fixture ->
            val session = open(fixture)
            fixture.awaitCommand("configurationDone")
            withContext(Dispatchers.EDT) { session.debugProcess.startPausing() }
            assertEquals(2, fixture.threadFor("pause"))
            await("the runtime's pause diagnostic") { consoleText(session).contains("This runtime cannot pause") }
            assertFalse("stackTrace" in fixture.commands())
            assertTrue(isActive(session))
        }

    fun testControlsAfterDetachCannotSendRequestsForAnOldThread() =
        withDebugger { fixture ->
            val session = open(fixture)
            fixture.awaitCommand("configurationDone")
            withContext(Dispatchers.EDT) { session.stop() }
            assertFalse(fixture.terminatesDebuggee())
            withContext(Dispatchers.EDT) {
                session.debugProcess.startPausing()
                session.debugProcess.resume(null)
            }
            assertFalse("pause" in fixture.commands())
            assertFalse("continue" in fixture.commands())
        }

    fun testEmptyStackKeepsTheStoppedThreadAvailableToResume() =
        withDebugger("empty-stack") { fixture ->
            val session = open(fixture)
            fixture.awaitCommand("configurationDone")
            withContext(Dispatchers.EDT) { session.debugProcess.startPausing() }
            fixture.awaitCommand("stackTrace")
            await("the stopped thread without a frame") {
                withContext(Dispatchers.EDT) { session.isSuspended }
            }
            withContext(Dispatchers.EDT) {
                val current = session.suspendContext?.activeExecutionStack as SargaExecutionStack
                assertEquals(7, current.threadId)
                assertNull(session.currentStackFrame)
                assertNull(session.currentPosition)
                session.debugProcess.resume(session.suspendContext)
            }
            assertEquals(7, fixture.threadFor("continue"))
            await("the frame-less runtime to resume") { withContext(Dispatchers.EDT) { !session.isSuspended } }
        }

    fun testFrameWithoutASourceLocationKeepsItsRuntimeIdentity() =
        withDebugger("source-unavailable") { fixture ->
            val session = open(fixture)
            fixture.awaitCommand("configurationDone")
            withContext(Dispatchers.EDT) { session.debugProcess.startPausing() }
            await("the stack frame without an authored location") {
                withContext(Dispatchers.EDT) { session.currentStackFrame != null }
            }
            withContext(Dispatchers.EDT) {
                val frame = session.currentStackFrame as SargaStackFrame
                assertEquals(7, frame.threadId)
                assertNull(frame.getSourcePosition())
                session.debugProcess.startStepOver(session.suspendContext)
            }
            assertEquals(7, fixture.threadFor("next"))
        }

    fun testFrameFromAnUnavailableFileDoesNotOpenAnyLocalEditor() =
        withDebugger("source-moved") { fixture ->
            val session = open(fixture)
            fixture.awaitCommand("configurationDone")
            withContext(Dispatchers.EDT) { session.debugProcess.startPausing() }
            await("a stack frame whose source moved") {
                withContext(Dispatchers.EDT) { session.currentStackFrame != null }
            }
            withContext(Dispatchers.EDT) {
                assertNull(session.currentPosition)
                assertEmpty(
                    com.intellij.openapi.fileEditor.FileEditorManager
                        .getInstance(project)
                        .openFiles
                        .toList(),
                )
            }
            assertTrue(isActive(session))
        }

    fun testRejectedStepCommandsKeepTheSelectedStackAndReportThePeerDiagnostic() =
        withDebugger("reject-step") { fixture ->
            val session = open(fixture)
            fixture.awaitCommand("configurationDone")
            withContext(Dispatchers.EDT) { session.debugProcess.startPausing() }
            await("the stopped runtime frame") {
                withContext(Dispatchers.EDT) { session.isSuspended && session.currentPosition?.line == 1 }
            }
            withContext(Dispatchers.EDT) {
                session.debugProcess.startStepInto(session.suspendContext)
                session.debugProcess.startStepOut(session.suspendContext)
                session.debugProcess.startStepOver(session.suspendContext)
            }
            for (command in listOf("stepIn", "stepOut", "next")) {
                assertEquals(7, fixture.threadFor(command))
            }
            await("three retained step diagnostics") {
                consoleText(session).lineSequence().count { it.contains("The current checkpoint cannot step.") } >= 3
            }
            withContext(Dispatchers.EDT) {
                assertTrue(session.isSuspended)
                assertEquals(1, session.currentPosition?.line)
            }
        }

    fun testRejectedDisconnectStillClosesTheAdapterWithoutTerminatingAnAttachedRuntime() =
        withDebugger("reject-disconnect") { fixture ->
            val session = open(fixture)
            fixture.awaitCommand("configurationDone")
            withContext(Dispatchers.EDT) { session.debugProcess.stop() }
            assertFalse(fixture.terminatesDebuggee())
            await("the disconnect diagnostic") { "The native role already finished." in consoleText(session) }
            val child = checkNotNull(fixture.child.get())
            assertTrue(withContext(Dispatchers.IO) { child.waitFor(10, TimeUnit.SECONDS) })
            assertEquals(1, fixture.commands().count { it == "disconnect" })
        }

    fun testDisconnectStopsOnlyTheOwnedAdapterEvenIfItNeverExitsAfterAcknowledging() =
        withDebugger("stubborn-disconnect") { fixture ->
            val session = open(fixture, ownsRun = true)
            fixture.awaitCommand("configurationDone")
            withContext(Dispatchers.EDT) {
                session.debugProcess.stop()
                session.debugProcess.stop()
            }
            assertTrue(fixture.terminatesDebuggee())
            val child = checkNotNull(fixture.child.get())
            assertTrue(withContext(Dispatchers.IO) { child.waitFor(12, TimeUnit.SECONDS) })
            assertTrue("The adapter had to be terminated after acknowledging disconnect.", child.exitValue() != 0)
            assertEquals(1, fixture.commands().count { it == "disconnect" })
            assertFalse(SargaDebugProcess.detach(project, fixture.run))
        }

    fun testRemovedBreakpointFileCannotRegisterAnotherNativeBreakpointForTheOldUri() =
        withDebugger { fixture ->
            val manager = XDebuggerManager.getInstance(project).breakpointManager
            val type = checkNotNull(XBreakpointType.EXTENSION_POINT_NAME.findExtension(SargaBreakpointType::class.java))
            val breakpoint =
                withContext(Dispatchers.EDT) {
                    WriteAction.compute<XLineBreakpoint<SargaBreakpointProperties>, RuntimeException> {
                        manager.addLineBreakpoint(type, fixture.source.url, 1, SargaBreakpointProperties())
                    }
                }
            try {
                val session = open(fixture)
                fixture.awaitBreakpoints { packet -> packet.size() == 1 }
                fixture.awaitCommand("configurationDone")
                val count = fixture.commands().count { it == "setBreakpoints" }
                withContext(Dispatchers.EDT) {
                    WriteAction.run<RuntimeException> {
                        fixture.source.delete(this@IntellijDebuggerTransportTest)
                        breakpoint.setCondition("visible")
                    }
                    session.setBreakpointMuted(true)
                    session.setBreakpointMuted(false)
                }
                withContext(Dispatchers.EDT) { session.debugProcess.startPausing() }
                fixture.awaitCommand("pause")
                assertEquals(count, fixture.commands().count { it == "setBreakpoints" })
                withContext(Dispatchers.EDT) { session.stop() }
                assertFalse(fixture.terminatesDebuggee())
            } finally {
                withContext(NonCancellable + Dispatchers.EDT) {
                    WriteAction.run<RuntimeException> {
                        if (breakpoint in manager.allBreakpoints) manager.removeBreakpoint(breakpoint)
                    }
                }
            }
        }

    private suspend fun isActive(session: XDebugSession): Boolean =
        withContext(Dispatchers.EDT) { session in XDebuggerManager.getInstance(project).debugSessions }

    private suspend fun consoleText(session: XDebugSession): String =
        withContext(Dispatchers.EDT) {
            val console = session.consoleView as? ConsoleViewImpl ?: return@withContext ""
            console.flushDeferredText()
            console.editor
                ?.document
                ?.text
                .orEmpty()
        }

    fun testInvalidBreakpointReplyDoesNotPreventNativeSessionConfigurationOrLaterUpdates() =
        verifyBreakpointRecovery("reject-breakpoint")

    fun testMissingNativeBreakpointBindingDoesNotPreventLaterExactRegistration() =
        verifyBreakpointRecovery("unreported-breakpoint")

    fun testPackagedDebuggerRejectsAnUnapprovedAttachWithoutKeepingTheOwnedSession() =
        withDebugger { fixture ->
            val selection =
                aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugRequest(
                    fixture.run,
                    null,
                    fixture.run.build.identity,
                    aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant(
                        fixture.target.workspace,
                        "debug.attach",
                        false,
                        fixture.target.graphFingerprint,
                        "declined",
                    ),
                )
            val session =
                openPackaged(fixture) {
                    SargaDebugProcess.start(project, fixture.target, selection)
                }
            await("the native adapter to reject the unapproved attach") {
                consoleText(session).contains("Approve the exact run, build and debugger context.")
            }
            await("the unapproved attach to close") { !isActive(session) }
        }

    fun testPackagedDebuggerAdoptionRejectsAConfigurationWithoutAStoppedThread() =
        withDebugger { fixture ->
            val target = fixture.target
            val stopped =
                aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugSnapshot(
                    fixture.run,
                    "paused",
                    1,
                    aurora.dreamiverse.sarga.ide.contract.shared.contracts.CapabilitySet(
                        emptySet(),
                        emptyMap(),
                        "registered",
                    ),
                    emptyList(),
                    emptyList(),
                    emptyList(),
                    emptyList(),
                    "recorded-debug-session",
                )
            val request =
                aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugSessionAdoption(
                    stopped,
                    aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant(
                        target.workspace,
                        "debug.launch",
                        true,
                        target.graphFingerprint,
                        "reviewed",
                    ),
                )
            val session =
                openPackaged(fixture) {
                    SargaDebugProcess.launch(project, target, request)
                }
            await("the native adapter to reject the missing configuration stop") {
                consoleText(session).contains("Select the approved configuration stop.")
            }
            await("the rejected adoption to close") { !isActive(session) }
        }

    private suspend fun openPackaged(
        fixture: DebuggerFixture,
        start: suspend () -> Unit,
    ): XDebugSession =
        withContext(Dispatchers.EDT) {
            val manager = XDebuggerManager.getInstance(project)
            val before = manager.debugSessions.toSet()
            start()
            val session = manager.debugSessions.single { it !in before }
            fixture.session = session
            (session as XDebugSessionImpl).runWhenTabReady { fixture.tab = it }
            session
        }

    private fun verifyBreakpointRecovery(scenario: String) =
        withDebugger(scenario) { fixture ->
            val manager = XDebuggerManager.getInstance(project).breakpointManager
            val type = checkNotNull(XBreakpointType.EXTENSION_POINT_NAME.findExtension(SargaBreakpointType::class.java))
            val breakpoint =
                withContext(Dispatchers.EDT) {
                    WriteAction.compute<XLineBreakpoint<SargaBreakpointProperties>, RuntimeException> {
                        manager.addLineBreakpoint(type, fixture.source.url, 1, SargaBreakpointProperties()).also {
                            it.setCondition("visibility is invalid in this profile")
                        }
                    }
                }
            try {
                val session = open(fixture)
                fixture.awaitBreakpoints { packet ->
                    packet
                        .singleOrNull()
                        ?.asJsonObject
                        ?.get("condition")
                        ?.asString ==
                        "visibility is invalid in this profile"
                }
                fixture.awaitCommand("configurationDone")
                assertTrue(
                    fixture.commands().indexOf("setBreakpoints") < fixture.commands().indexOf("configurationDone"),
                )
                withContext(Dispatchers.EDT) {
                    WriteAction.run<RuntimeException> { breakpoint.setCondition(null) }
                }
                fixture.awaitBreakpoints { packet ->
                    val binding = packet.singleOrNull()?.asJsonObject
                    binding != null && binding.get("line").asInt == 2 && !binding.has("condition")
                }
                withContext(Dispatchers.EDT) {
                    WriteAction.run<RuntimeException> { manager.removeBreakpoint(breakpoint) }
                }
                fixture.awaitBreakpoints { it.isEmpty }
                withContext(Dispatchers.EDT) { session.debugProcess.startPausing() }
                assertEquals(2, fixture.threadFor("pause"))
                await("the stopped runtime frame after refreshing the breakpoint") {
                    withContext(Dispatchers.EDT) { session.isSuspended && session.currentPosition?.line == 1 }
                }
                withContext(Dispatchers.EDT) { session.stop() }
                assertFalse(fixture.terminatesDebuggee())
            } finally {
                withContext(NonCancellable + Dispatchers.EDT) {
                    WriteAction.run<RuntimeException> {
                        if (breakpoint in manager.allBreakpoints) manager.removeBreakpoint(breakpoint)
                    }
                }
            }
        }

    private suspend fun open(
        fixture: DebuggerFixture,
        ownsRun: Boolean = false,
        starter: () -> Process = fixture::startPeer,
        report: IntellijDebuggerObserver? = null,
    ): XDebugSession =
        withContext(Dispatchers.EDT) {
            val name = "Sarga transport · ${fixture.root.fileName}"
            val manager = XDebuggerManager.getInstance(project)
            val session =
                manager
                    .newSessionBuilder(
                        object : XDebugProcessStarter() {
                            override fun start(session: XDebugSession): XDebugProcess =
                                SargaDebugProcess(
                                    session,
                                    fixture.target,
                                    fixture.run,
                                    ownsRun,
                                    startDebugging = { server ->
                                        val arguments = mapOf("run" to fixture.run)
                                        if (ownsRun) server.launch(arguments) else server.attach(arguments)
                                    },
                                    startAdapter = starter,
                                    reportDebugger = report,
                                )
                        },
                    ).sessionName(name)
                    .showTab(true)
                    .startSession()
                    .session
            fixture.session = session
            (session as XDebugSessionImpl).runWhenTabReady { fixture.tab = it }
            session
        }

    private fun withDebugger(
        scenario: String = "default",
        exercise: suspend (DebuggerFixture) -> Unit,
    ) {
        val root = Files.createTempDirectory("sarga-debugger-transport-").toRealPath()
        try {
            val file = Files.writeString(root.resolve("Course.sarga"), "fun renderStep() {\n    println(42)\n}\n")
            val fixture = DebuggerFixture(root, file, checkNotNull(VfsUtil.findFile(file, true)), scenario)
            interact(30_000) {
                try {
                    exercise(fixture)
                } catch (failure: Throwable) {
                    fixture.session?.let { session ->
                        val output = consoleText(session)
                        val child =
                            fixture.child.get()?.let {
                                if (it.isAlive) "running" else "exited ${it.exitValue()}"
                            }
                        failure.addSuppressed(
                            AssertionError("Debugger peer: $child. Requests: ${fixture.commands()}.\n$output"),
                        )
                    }
                    throw failure
                } finally {
                    withContext(NonCancellable) {
                        withContext(Dispatchers.EDT) {
                            val session = fixture.session
                            if (session != null) {
                                if (session in XDebuggerManager.getInstance(project).debugSessions) session.stop()
                            }
                            fixture.tab?.let { tab ->
                                val removed =
                                    tab.runContentDescriptor?.let {
                                        RunContentManager
                                            .getInstance(project)
                                            .removeRunContent(DefaultDebugExecutor.getDebugExecutorInstance(), it)
                                    }
                                if (removed != true) Disposer.dispose(tab)
                            }
                            val console = fixture.session?.consoleView as? ConsoleViewImpl
                            if (console?.editor != null) Disposer.dispose(console)
                        }
                        withContext(Dispatchers.IO) {
                            fixture.child.get()?.let { child ->
                                if (!child.waitFor(5, TimeUnit.SECONDS)) {
                                    child.destroyForcibly()
                                    child.waitFor(5, TimeUnit.SECONDS)
                                }
                            }
                        }
                    }
                }
            }
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    private class DebuggerFixture(
        val root: Path,
        val file: Path,
        val source: VirtualFile,
        private val scenario: String,
    ) {
        private val transcript = root.resolve("dap-requests.jsonl")
        val child = AtomicReference<Process>()
        var session: XDebugSession? = null
        var tab: XDebugSessionTab? = null
        val target =
            TargetRef(WorkspaceRef("course", root.toUri(), 1), ":app", "course", "sdk", "graph", SourceDialect.KOTLIN)
        private val build =
            ArtefactRef(
                root.resolve("Course.app").toUri(),
                "unreal.game.archive",
                "course-build",
                target,
                "Course",
                null,
                receiptId = "course-package",
            )
        val run = RunRef("course-run", build, "desktop-packaged", "editor", "37")
        private var breakpointRequestCount = 0

        fun startPeer(): Process {
            val java = Path.of(System.getProperty("java.home"), "bin", "java").toString()
            val classpath =
                listOf(IntellijDebuggerPeer::class.java, Gson::class.java, Unit::class.java)
                    .map(PathUtil::getJarPathForClass)
                    .distinct()
                    .joinToString(File.pathSeparator)
            return ProcessBuilder(
                java,
                "-cp",
                classpath,
                IntellijDebuggerPeer::class.java.name,
                transcript.toString(),
                file.toUri().toASCIIString(),
                scenario,
            ).start().also(child::set)
        }

        fun commands(): List<String> = requests().map { it.get("command").asString }

        suspend fun terminatesDebuggee(): Boolean =
            awaitCommand("disconnect").getAsJsonObject("arguments").get("terminateDebuggee").asBoolean

        suspend fun threadFor(command: String): Int =
            awaitCommand(command).getAsJsonObject("arguments").get("threadId").asInt

        suspend fun awaitCommand(command: String): JsonObject {
            await("the $command request") { command in commands() }
            return requests().first { it.get("command").asString == command }
        }

        suspend fun awaitBreakpoints(match: (com.google.gson.JsonArray) -> Boolean) {
            await("updated breakpoint selection") {
                val packets = requests().filter { it.get("command").asString == "setBreakpoints" }
                val next =
                    packets.drop(breakpointRequestCount).indexOfFirst {
                        match(it.getAsJsonObject("arguments").getAsJsonArray("breakpoints"))
                    }
                if (next >= 0) breakpointRequestCount += next + 1
                next >= 0
            }
        }

        private fun requests(): List<JsonObject> {
            if (!Files.exists(transcript)) return emptyList()
            return Files
                .readString(transcript)
                .substringBeforeLast('\n', "")
                .lineSequence()
                .filter(String::isNotBlank)
                .map { JsonParser.parseString(it).asJsonObject }
                .toList()
        }
    }

    private companion object {
        suspend fun await(
            label: String,
            condition: suspend () -> Boolean,
        ) {
            val observed =
                withTimeoutOrNull(8_000) {
                    while (!condition()) delay(20)
                    true
                }
            assertTrue("Expected $label.", observed == true)
        }
    }
}
