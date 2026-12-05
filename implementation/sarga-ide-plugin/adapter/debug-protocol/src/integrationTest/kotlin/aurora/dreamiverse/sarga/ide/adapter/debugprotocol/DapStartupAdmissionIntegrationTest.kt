package aurora.dreamiverse.sarga.ide.adapter.debugprotocol

import aurora.dreamiverse.sarga.ide.client.execution.DebugAttachFlow
import aurora.dreamiverse.sarga.ide.client.execution.ExecutionClient
import aurora.dreamiverse.sarga.ide.client.execution.GameLaunchFlow
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildRunRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CapabilitySet
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugSessionRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugThread
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ExecutionClientApi
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.LaunchRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationEvent
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import aurora.dreamiverse.sarga.ide.integration.gradle.GradleAdapter
import aurora.dreamiverse.sarga.ide.integration.sarga.sdk.SargaSdkAdapter
import aurora.dreamiverse.sarga.ide.service.creative.artefacts.ArtefactService
import aurora.dreamiverse.sarga.ide.service.execution.build.BuildService
import aurora.dreamiverse.sarga.ide.service.execution.debugger.DebuggerService
import aurora.dreamiverse.sarga.ide.service.execution.run.RunService
import aurora.dreamiverse.sarga.ide.service.execution.runtime.inspection.RuntimeInspectionService
import org.eclipse.lsp4j.debug.CancelArguments
import org.eclipse.lsp4j.debug.ConfigurationDoneArguments
import org.eclipse.lsp4j.debug.DisconnectArguments
import org.eclipse.lsp4j.debug.TerminateArguments
import org.eclipse.lsp4j.debug.services.IDebugProtocolServer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.stream.Stream

@EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
class DapStartupAdmissionIntegrationTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun neverStopsOrDetachesTheRunFromAForeignTarget() {
        val selected = target()
        val owned = snapshot(selected)
        val foreign = snapshot(selected.copy(graphFingerprint = "unreviewed-revision"))
        withStartupPort(selected, listOf(partial(foreign))) { fixture, server, editor ->
            assertDapFailure("another target", server.launch(arguments(selected)))
            assertTrue(fixture.detached.isEmpty())
            assertTrue(fixture.stopped.isEmpty())
            assertTrue(fixture.cancelled)
            assertTrue(editor.processes.isEmpty())
        }
        withStartupPort(selected, listOf(partial(owned), completed(foreign))) { fixture, server, editor ->
            assertDapFailure("another target", server.launch(arguments(selected)))
            assertEquals(listOf(owned.run), fixture.detached.toList())
            assertEquals(listOf(owned.run), fixture.stopped.toList())
            assertTrue(fixture.cancelled)
            assertTrue(editor.processes.isEmpty())
        }
    }

    @Test
    fun cleansAnOwnedPartialLaunchWhenItsStreamFailsToAdmitTheSession() {
        val selected = target()
        val owned = snapshot(selected)
        val cases =
            listOf(
                (null to "without a debugger snapshot"),
                (completed(owned).copy(operationId = "other-operation") to "different operation"),
                (completed(owned).copy(phase = OperationPhase.CANCELLED, terminal = null) to "cancelled"),
            )
        for ((last, failure) in cases) {
            val events = listOfNotNull(partial(owned), last)
            withStartupPort(selected, events) { fixture, server, editor ->
                assertDapFailure(failure, server.launch(arguments(selected)))
                assertEquals(listOf(owned.run), fixture.detached.toList())
                assertEquals(listOf(owned.run), fixture.stopped.toList())
                assertTrue(fixture.cancelled)
                assertTrue(editor.processes.isEmpty())
            }
        }
    }

    @Test
    fun confirmsTerminationWhenOnlyTheSubsequentDebuggerDetachFails() {
        val selected = target()
        val owned =
            snapshot(selected).copy(
                capabilities =
                    CapabilitySet(
                        setOf("breakpoints.replace", "breakpoints.hit-count", "breakpoints.log"),
                        emptyMap(),
                        "fixture-sdk",
                    ),
            )
        withStartupPort(selected, listOf(completed(owned)), detachFails = true) { fixture, server, editor ->
            server.launch(arguments(selected)).get(DAP_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            val process = checkNotNull(editor.processes.poll(DAP_TIMEOUT_SECONDS, TimeUnit.SECONDS))
            assertNull(process.systemProcessId)
            val features =
                checkNotNull(
                    editor.capabilityChanges.poll(DAP_TIMEOUT_SECONDS, TimeUnit.SECONDS),
                ).capabilities
            assertTrue(features.supportsHitConditionalBreakpoints)
            assertTrue(features.supportsLogPoints)
            server.configurationDone(ConfigurationDoneArguments()).get(DAP_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            assertTrue(editor.stops.poll(DAP_TIMEOUT_SECONDS, TimeUnit.SECONDS)?.reason == "pause")
            val restart = TerminateArguments().apply { this.restart = true }
            assertDapFailure("own launch", server.terminate(restart))
            assertTrue(fixture.stopped.isEmpty())
            server.terminate(TerminateArguments()).get(DAP_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            assertEquals(listOf(owned.run), fixture.stopped.toList())
            assertEquals(listOf(owned.run), fixture.detached.toList())
            val diagnostic = checkNotNull(editor.outputs.poll(DAP_TIMEOUT_SECONDS, TimeUnit.SECONDS))
            assertTrue(diagnostic.output.contains("debug.detach"))
            assertTrue(editor.terminated.poll(DAP_TIMEOUT_SECONDS, TimeUnit.SECONDS) == true)
        }
    }

    @Test
    fun keepsTheCurrentStopWhenAnotherRunOrAnOlderRevisionAppearsInTheStream() {
        val selected = target()
        val owned = observingSnapshot(selected)
        val observation = StartupObservation()
        withStartupPort(selected, listOf(completed(owned)), observation = observation) { fixture, server, editor ->
            configureObservedLaunch(server, editor, selected, observation)
            val foreignRun = owned.run.copy(id = "foreign-course")
            observation.send(owned.copy(run = foreignRun, mode = "terminated"))
            observation.send(owned.copy(sessionId = "foreign-session", mode = "terminated"))
            observation.send(owned.copy(revision = 0, mode = "terminated"))
            val current = owned.copy(revision = owned.revision + 1, stopReason = "breakpoint")
            observation.send(current)
            val stopped = checkNotNull(editor.stops.poll(DAP_TIMEOUT_SECONDS, TimeUnit.SECONDS))
            assertEquals("breakpoint", stopped.reason)
            assertTrue(editor.terminated.isEmpty())
            val threads = server.threads().get(DAP_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            assertEquals("Game thread", threads.threads.single().name)
            assertTrue(fixture.stopped.isEmpty())
            server.disconnect(DisconnectArguments()).get(DAP_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            assertEquals(listOf(owned.run), fixture.stopped.toList())
        }
    }

    @Test
    fun cancelsAMismatchedObservationAndRetainsTheManagedRunForExplicitStop() {
        val selected = target()
        val owned = observingSnapshot(selected)
        val observation = StartupObservation()
        withStartupPort(selected, listOf(completed(owned)), observation = observation) { fixture, server, editor ->
            configureObservedLaunch(server, editor, selected, observation)
            observation.send(owned.copy(mode = "terminated"), operationId = "wrong-stream")
            val diagnostic = checkNotNull(editor.outputs.poll(DAP_TIMEOUT_SECONDS, TimeUnit.SECONDS))
            assertTrue(diagnostic.output.contains("another event stream"))
            assertTrue(observation.cancelled.await(DAP_TIMEOUT_SECONDS, TimeUnit.SECONDS))
            assertTrue(fixture.stopped.isEmpty())
            assertTrue(editor.terminated.isEmpty())
            server.terminate(TerminateArguments()).get(DAP_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            assertEquals(listOf(owned.run), fixture.stopped.toList())
        }
    }

    @Test
    fun repeatedCancellationAfterTheLaunchResultStopsTheOwnedRunOnce() {
        val selected = target()
        val owned = snapshot(selected)
        val gate = StartupCompletion()
        withStartupPort(selected, listOf(completed(owned)), completion = gate) { fixture, server, editor ->
            val launching = server.launch(arguments(selected))
            try {
                assertTrue(gate.consumed.await(DAP_TIMEOUT_SECONDS, TimeUnit.SECONDS))
                val progress = checkNotNull(editor.progressStart.poll(DAP_TIMEOUT_SECONDS, TimeUnit.SECONDS))
                val cancellation = CancelArguments().apply { progressId = progress.progressId }
                repeat(2) { server.cancel(cancellation).get(DAP_TIMEOUT_SECONDS, TimeUnit.SECONDS) }
                assertEquals(1, fixture.cancellations.get())
            } finally {
                gate.release.countDown()
            }
            assertDapFailure("cancelled", launching)
            assertEquals(listOf(owned.run), fixture.detached.toList())
            assertEquals(listOf(owned.run), fixture.stopped.toList())
            assertTrue(editor.processes.isEmpty())
        }
    }

    @Test
    fun disconnectAfterTheAttachResultDetachesWithoutStoppingTheExternalRun() {
        val selected = target()
        val running = snapshot(selected)
        val gate = StartupCompletion()
        withStartupPort(selected, listOf(completed(running)), completion = gate) { fixture, server, editor ->
            val grant =
                ActionGrant(
                    selected.workspace,
                    "debug.attach",
                    true,
                    selected.graphFingerprint,
                    "Review running server",
                )
            val request = DebugRequest(running.run, null, running.run.build.identity, grant)
            val attaching = server.attach(mapOf("sarga" to request))
            try {
                assertTrue(gate.consumed.await(DAP_TIMEOUT_SECONDS, TimeUnit.SECONDS))
                server.disconnect(DisconnectArguments()).get(DAP_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            } finally {
                gate.release.countDown()
            }
            assertDapFailure("cancelled", attaching)
            assertEquals(listOf(running.run), fixture.detached.toList())
            assertTrue(fixture.stopped.isEmpty())
            assertTrue(editor.processes.isEmpty())
        }
    }

    private fun target(): TargetRef {
        val workspace = WorkspaceRef("course-editor", root.toRealPath().toUri(), 1)
        val sdk = checkNotNull(System.getenv("SARGA_SDK_EXECUTABLE"))
        return TargetRef(workspace, ":", "main", sdk, "reviewed-graph", SourceDialect.KOTLIN)
    }
}

/**
 * The SDK service normally filters foreign records and incomplete streams. Script the execution
 * boundary to verify that DAP itself cannot clean up a foreign run when that contract is broken.
 */
private class StartupPort(
    execution: ExecutionClientApi,
    private val records: List<OperationEvent<DebugSnapshot>>,
    private val detachFails: Boolean,
    private val observation: StartupObservation?,
    private val completion: StartupCompletion?,
) : ExecutionClientApi by execution {
    val detached = CopyOnWriteArrayList<RunRef>()
    val stopped = CopyOnWriteArrayList<RunRef>()
    val cancellations = AtomicInteger()

    val cancelled: Boolean get() = cancellations.get() > 0

    override fun debugGame(
        request: BuildRunRequest,
        role: String,
    ): Operation<DebugSnapshot> = startup()

    override fun attach(request: DebugRequest): Operation<DebugSnapshot> = startup()

    private fun startup(): Operation<DebugSnapshot> =
        object : Operation<DebugSnapshot> {
            override val id = STARTUP_OPERATION

            override fun events(): Stream<OperationEvent<DebugSnapshot>> =
                records.stream().onClose { completion?.waitForRelease() }

            override fun cancel(): Result<Unit> {
                cancellations.incrementAndGet()
                return Result.success(Unit)
            }
        }

    override fun observeDebug(session: DebugSessionRef): Operation<DebugSnapshot> =
        checkNotNull(observation) { "Unexpected observation for $session" }

    override fun detach(run: RunRef): Result<Unit> {
        detached += run
        return if (detachFails) {
            Result.failure(
                listOf(Diagnostic("debug.detach", "error", "Debugger session already closed.", null, null, null)),
            )
        } else {
            Result.success(Unit)
        }
    }

    override fun stop(run: RunRef): Result<Unit> {
        stopped += run
        return Result.success(Unit)
    }
}

private fun withStartupPort(
    target: TargetRef,
    records: List<OperationEvent<DebugSnapshot>>,
    detachFails: Boolean = false,
    observation: StartupObservation? = null,
    completion: StartupCompletion? = null,
    exercise: (StartupPort, IDebugProtocolServer, DebugEditor) -> Unit,
) {
    SargaSdkAdapter().use { sdk ->
        GradleAdapter().use { gradle ->
            Executors.newVirtualThreadPerTaskExecutor().use { executor ->
                val providers = sdk.bind(target)
                check(providers is Result.Success) { providers.toString() }
                val build = BuildService(gradle, sdk)
                val runs = RunService(sdk)
                val launch = GameLaunchFlow(ArtefactService(providers.value.artefacts), build, runs)
                val debug = DebugAttachFlow(launch, DebuggerService(sdk))
                val execution = ExecutionClient(build, runs, launch, debug, RuntimeInspectionService(sdk))
                val fixture = StartupPort(execution, records, detachFails, observation, completion)
                val server =
                    SargaDebugServer(DapConfiguration(target), fixture, debug, sdk.capabilities(target), executor)
                server.use {
                    DapTestTransport.connect(it, executor) { client, editor ->
                        val options = initialize().apply { supportsProgressReporting = true }
                        client.initialize(options).get(DAP_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                        exercise(fixture, client, editor)
                    }
                }
            }
        }
    }
}

private class StartupCompletion {
    val consumed = CountDownLatch(1)
    val release = CountDownLatch(1)

    fun waitForRelease() {
        consumed.countDown()
        check(release.await(ATTACH_TIMEOUT_SECONDS, TimeUnit.SECONDS))
    }
}

private class StartupObservation : Operation<DebugSnapshot> {
    override val id = "course-observe"
    val started = CountDownLatch(1)
    val cancelled = CountDownLatch(1)
    private val records = LinkedBlockingQueue<OperationEvent<DebugSnapshot>>()

    override fun events(): Stream<OperationEvent<DebugSnapshot>> {
        started.countDown()
        return Stream.generate { checkNotNull(records.poll(ATTACH_TIMEOUT_SECONDS, TimeUnit.SECONDS)) }
    }

    override fun cancel(): Result<Unit> {
        val diagnostic = Diagnostic("fixture.cancelled", "info", "Observation cancelled.", null, null, null)
        records.add(
            OperationEvent(
                id,
                0,
                "cancel",
                OperationPhase.CANCELLED,
                null,
                emptyList(),
                emptyList(),
                Result.failure(listOf(diagnostic)),
            ),
        )
        cancelled.countDown()
        return Result.success(Unit)
    }

    fun send(
        snapshot: DebugSnapshot,
        operationId: String = id,
    ) {
        records.add(
            OperationEvent(
                operationId,
                snapshot.revision,
                "checkpoint",
                OperationPhase.RUNNING,
                null,
                emptyList(),
                emptyList(),
                null,
                snapshot,
            ),
        )
    }
}

private fun configureObservedLaunch(
    server: IDebugProtocolServer,
    editor: DebugEditor,
    selected: TargetRef,
    observation: StartupObservation,
) {
    server.launch(arguments(selected)).get(DAP_TIMEOUT_SECONDS, TimeUnit.SECONDS)
    server.configurationDone(ConfigurationDoneArguments()).get(DAP_TIMEOUT_SECONDS, TimeUnit.SECONDS)
    assertTrue(observation.started.await(DAP_TIMEOUT_SECONDS, TimeUnit.SECONDS))
    checkNotNull(editor.stops.poll(DAP_TIMEOUT_SECONDS, TimeUnit.SECONDS))
}

private fun observingSnapshot(target: TargetRef): DebugSnapshot =
    snapshot(target).copy(
        capabilities = CapabilitySet(setOf("debug.observe"), emptyMap(), "fixture-sdk"),
        threads = listOf(DebugThread("game-thread", "Game thread")),
        stoppedThreadId = "game-thread",
    )

private fun snapshot(target: TargetRef): DebugSnapshot {
    val receipt =
        ArtefactRef(target.workspace.root.resolve("course.plan"), "plan-archive", "reviewed-build", target, null, null)
    val run = RunRef("course-role", receipt, "local-desktop", "server", "engine:course")
    return DebugSnapshot(
        run,
        "paused",
        1,
        CapabilitySet(emptySet(), emptyMap(), "fixture-sdk"),
        emptyList(),
        emptyList(),
        emptyList(),
        emptyList(),
        "course-native-session",
    )
}

private fun arguments(target: TargetRef): Map<String, Any> {
    val buildGrant = ActionGrant(target.workspace, "plan-archive", true, target.graphFingerprint, "Review build")
    val runGrant = ActionGrant(target.workspace, "run", true, target.graphFingerprint, "Review server")
    val debugGrant = ActionGrant(target.workspace, "debug.attach", true, target.graphFingerprint, "Review debugger")
    val build = BuildRequest(target, "dev", "server", "macos", "aarch64", null, "plan-archive", buildGrant)
    val launch =
        LaunchRequest(
            target,
            null,
            "local-desktop",
            "dev",
            null,
            "PracticeCourse",
            emptyList(),
            listOf("server"),
            true,
            runGrant,
        )
    return mapOf("sarga" to DapLaunchSelection(BuildRunRequest(build, launch, debugGrant), "server"))
}

private fun partial(snapshot: DebugSnapshot): OperationEvent<DebugSnapshot> =
    OperationEvent(
        STARTUP_OPERATION,
        0,
        "partial",
        OperationPhase.RUNNING,
        null,
        emptyList(),
        emptyList(),
        null,
        snapshot,
    )

private fun completed(snapshot: DebugSnapshot): OperationEvent<DebugSnapshot> =
    OperationEvent(
        STARTUP_OPERATION,
        1,
        "completed",
        OperationPhase.COMPLETED,
        null,
        emptyList(),
        emptyList(),
        Result.success(snapshot),
    )

private const val STARTUP_OPERATION = "course-launch"
