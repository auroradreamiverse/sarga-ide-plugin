package aurora.dreamiverse.sarga.ide.client.execution

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactPort
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildAction
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildOutput
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildPort
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildRunRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CapabilitySet
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugCommand
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugLaunchRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugSessionAdoption
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugSessionRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebuggerPort
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.LaunchPlan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.LaunchRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationEvent
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Page
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunDestination
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunDestinationQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunPort
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunSession
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkRunReview
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkRuntimeBinding
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.net.URI
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.stream.Stream

@Timeout(15)
class LaunchBoundaryTest {
    private val workspace = WorkspaceRef("course", URI.create("file:///course"), 1)
    private val target = TargetRef(workspace, ":game", "client", "sarga", "graph", SourceDialect.KOTLIN)
    private val build =
        BuildRequest(target, "editor", "main", "macos", "arm64", null, "plan-archive", approval("plan-archive"))
    private val output =
        ArtefactRef(URI.create("file:///course/course.zip"), "zip", "course-digest", target, "compile", null)
    private val destination =
        RunDestination(
            "local-desktop",
            "macos",
            "native",
            "desktop",
            "arm64",
            CapabilitySet(setOf("run"), emptyMap(), "devices-v1"),
        )
    private val choice =
        LaunchRequest(
            target,
            null,
            destination.id,
            build.variant,
            ":play",
            null,
            emptyList(),
            listOf("main"),
            false,
            approval("run"),
        )
    private val request = BuildRunRequest(build, choice, approval("debug.attach"))
    private val review = SdkRunReview("owner", "host-1", "sdk", "graph", "plan", "plan-revision", output.identity)
    private val role =
        RunRef("client-run", output, destination.id, "main", "process", "native-run", "operation", ":play", review)

    @Test
    fun usesTheReviewedDesktopDestinationForLaunchAndSavedDebug() {
        val desktop = destination.copy(id = "desktop-packaged", launchFormats = listOf("sarga.artifact.uri"))
        val primary = output.copy(format = "sarga.artifact.uri", receiptId = "course-package")
        val selection =
            build.copy(
                action = "unreal-package-course",
                profile = "unreal-editor",
                grant = approval("unreal-package-course"),
                destinationId = desktop.id,
            )
        val launch = choice.copy(destinationId = desktop.id)
        val manifest =
            output.copy(
                uri = URI.create("file:///course/build-manifest.json"),
                format = "json",
                receiptId = "course-manifest",
            )
        val replies =
            BoundaryReplies(
                opened = primary,
                primary = primary,
                produced = listOf(manifest, primary),
                previewDestination = desktop,
            )

        success(flow(replies).buildAndRun(BuildRunRequest(selection, launch)))

        assertEquals(selection, replies.built.get())
        assertEquals(launch.copy(build = primary), replies.launched.get())

        val saved = DebugLaunchRequest(launch.copy(build = primary), approval("debug.launch"))
        val existing = BoundaryReplies(opened = primary, updatedDestination = desktop)
        val accepted = success(DebugAttachFlow(flow(existing), existing).startExisting(saved))
        assertEquals(primary, accepted.run.build)
        assertEquals(desktop.id, accepted.run.destinationId)
        assertEquals(saved.copy(launch = saved.launch.copy(debug = true)), existing.debugged.get())
        assertNull(existing.built.get())
        assertNull(existing.launched.get())
        assertNull(existing.attached.get())

        val stale = BoundaryReplies(opened = output.copy(identity = "previous-build"))
        assertEquals("execution.run-selection", failure(DebugAttachFlow(flow(stale), stale).startExisting(saved)))
        assertNull(stale.debugged.get())

        val changed = BoundaryReplies(opened = primary, updatedDestination = desktop.copy(id = "tablet"))
        val wrongDestination = DebugAttachFlow(flow(changed), changed)
        assertEquals("execution.destination-changed", failure(wrongDestination.startExisting(saved)))
        assertNull(changed.debugged.get())
    }

    @Test
    fun refusesLaunchWhenBuildSelectionOrResolvedEvidenceChanges() {
        val flow = flow(BoundaryReplies())
        val invalids =
            listOf(
                request.copy(build = build.copy(target = target.copy(target = "preview"))),
                request.copy(build = build.copy(variant = "another-build")),
                request.copy(launch = choice.copy(build = output)),
            )
        for (invalid in invalids) {
            assertEquals("execution.build-selection", failure(flow.buildAndRun(invalid)))
        }
        val mismatched = BoundaryReplies()
        val wrongDestination = request.copy(build = build.copy(destinationId = "android:emulator:sarga-tablet"))
        assertEquals(
            "execution.build-destination",
            failure(flow(mismatched).buildAndRun(wrongDestination)),
        )
        assertNull(mismatched.built.get())
        assertNull(mismatched.launched.get())
        assertEquals("run.build-required", failure(flow.exact(choice)))
        val exact = choice.copy(build = output)
        val foreign = BoundaryReplies(opened = output.copy(identity = "prior"))
        assertEquals("execution.run-selection", failure(flow(foreign).exact(exact)))
        val missing = BoundaryReplies(primary = null)
        assertEquals("execution.build-output", failure(flow(missing).buildAndRun(request)))
        val changed = BoundaryReplies(updatedDestination = destination.copy(version = "updated"))
        assertEquals("execution.destination-changed", failure(flow(changed).buildAndRun(request)))
        val blocker =
            Diagnostic("engine.missing", "ERROR", "The selected target has no installed engine.", null, null, null)
        val blocked = BoundaryReplies(prerequisites = listOf(blocker))
        assertEquals(listOf(blocker), failureResult(flow(blocked).exact(exact)).diagnostics)
    }

    @Test
    fun reopensTheOriginalRunInputsBeforeRequestingARestart() {
        val original = choice.copy(build = output)
        val invalid =
            listOf(
                original.copy(build = output.copy(identity = "previous")),
                original.copy(destinationId = "other-device"),
                original.copy(target = target.copy(target = "archive")),
            )
        for (changed in invalid) {
            assertEquals(
                "execution.run-selection",
                failure(flow(BoundaryReplies(saved = changed)).rerun(role, approval("run"))),
            )
        }
        val provider = BoundaryReplies(saved = original)
        success(flow(provider).rerun(role, approval("run")))
        assertEquals(role, provider.launched.get()?.restartOf)
        success(flow(provider).rerun(role.copy(nativeRunId = null), approval("run")))
        assertNull(provider.launched.get()?.restartOf)
    }

    @Test
    fun waitsForAnOwnedReadyRoleAndKeepsThatRunAfterAttachment() {
        val replies = BoundaryReplies()
        val debugger = DebugAttachFlow(flow(replies), replies)
        val accepted = success(debugger.start(request, "main"))
        assertEquals(role, accepted.run)
        assertEquals(role, replies.attached.get()?.run)
        assertEquals(output.identity, replies.attached.get()?.expectedBuild)
        assertFalse(replies.cancelled.get())
        assertFalse(replies.launched.get()?.debug ?: true)

        assertEquals("execution.debug-role", failure(debugger.start(request, "")))
        assertEquals(
            "execution.debug-role",
            failure(debugger.runForAttach(request.copy(launch = choice.copy(roles = emptyList())))),
        )
        val emptyRoles = request.copy(launch = choice.copy(roles = emptyList(), debug = true))
        success(debugger.start(emptyRoles, "main"))
        assertEquals(listOf("main"), replies.launched.get()?.roles)
        success(debugger.runForAttach(request.copy(launch = choice.copy(debug = true))))
        assertFalse(replies.launched.get()?.debug ?: true)
    }

    @Test
    fun usesTheNativeWorldEvenWhenReadinessIsUnavailable() {
        val world = "/Game/Course"
        val binding = SdkRuntimeBinding(output.identity, destination.id, role.role, world)
        val active = role.copy(nativeBinding = binding)
        val replies = BoundaryReplies(activeRoles = listOf(active), readiness = "unavailable")
        val debugger = DebugAttachFlow(flow(replies), replies)
        assertEquals(active, success(debugger.start(request, "main")).run)
        assertEquals(world, replies.attached.get()?.world)
    }

    @Test
    fun cancelsTheStartedRunWhenTheReviewedRoleOrDebuggerDisappears() {
        val noOwner = BoundaryReplies(activeRoles = listOf(role.copy(sdkReview = null)))
        val vanished = DebugAttachFlow(flow(noOwner), noOwner)
        assertEquals("execution.debug-role", failure(vanished.start(request, "main")))
        assertNull(noOwner.attached.get())

        val refusal =
            Result.Failure(
                listOf(Diagnostic("DEBUG_ATTACH_REFUSED", "error", "The process ended.", null, null, null)),
            )
        val attach = BoundaryReplies(attachFailure = refusal)
        val refused = DebugAttachFlow(flow(attach), attach)
        assertEquals("DEBUG_ATTACH_REFUSED", failure(refused.start(request, "main")))
        assertTrue(attach.cancelled.get())
    }

    private fun approval(action: String) = ActionGrant(workspace, action, true, target.graphFingerprint, "selected")

    private fun flow(provider: BoundaryReplies) = GameLaunchFlow(provider, provider, provider)

    private fun failure(operation: Operation<*>): String = failureResult(operation).diagnostics.single().code

    private fun failureResult(operation: Operation<*>): Result.Failure =
        assertInstanceOf(Result.Failure::class.java, operation.events().use { it.toList().last().terminal })

    private fun <T> success(operation: Operation<T>): T {
        val terminal = operation.events().use { it.toList().last().terminal }
        return (terminal as Result.Success).value
    }

    // Controlled boundary responses cover ordered transitions and invalid state the live SDK cannot produce on request.
    private inner class BoundaryReplies(
        private val opened: ArtefactRef = output,
        private val primary: ArtefactRef? = output,
        private val produced: List<ArtefactRef> = listOfNotNull(primary),
        private val previewDestination: RunDestination = destination,
        private val updatedDestination: RunDestination = previewDestination,
        private val prerequisites: List<Diagnostic> = emptyList(),
        private val saved: LaunchRequest = choice.copy(build = output),
        private val activeRoles: List<RunRef> = listOf(role),
        private val readiness: String = "ready",
        private val attachFailure: Result.Failure? = null,
    ) : ArtefactPort,
        BuildPort,
        RunPort,
        DebuggerPort {
        val launched = AtomicReference<LaunchRequest>()
        val built = AtomicReference<BuildRequest>()
        val attached = AtomicReference<DebugRequest>()
        val debugged = AtomicReference<DebugLaunchRequest>()
        val cancelled = AtomicBoolean()
        private val stop = CountDownLatch(1)

        override fun open(ref: ArtefactRef) =
            Result.Success(ArtefactView(opened, emptyMap(), emptyList(), emptyList(), null, false, emptyList()))

        override fun browse(query: ArtefactQuery): Result<Page<ArtefactView>> =
            error("No artefact listing was requested.")

        override fun actions(
            target: TargetRef,
            destinationId: String?,
        ): Result<List<BuildAction>> = error("No build actions were requested.")

        override fun validate(request: BuildRequest): Result<List<Diagnostic>> =
            error("No build validation was requested.")

        override fun build(request: BuildRequest): Operation<BuildOutput> {
            built.set(request)
            val output = BuildOutput(request, primary, produced, true, emptyList())
            return completed("build", Result.Success(output))
        }

        override fun destinations(target: TargetRef) = Result.Success(listOf(destination))

        override fun destinationOptions(query: RunDestinationQuery) = destinations(query.target)

        override fun resolve(request: LaunchRequest): Result<LaunchPlan> {
            val matched = if (request.build == null) previewDestination else updatedDestination
            return Result.Success(LaunchPlan(request, matched, request.build, prerequisites))
        }

        override fun launch(
            plan: LaunchPlan,
            grant: ActionGrant,
        ): Operation<RunSession> {
            launched.set(plan.request)
            val state =
                RunSession("launch", plan, activeRoles, OperationPhase.RUNNING, emptyList(), readiness = readiness)
            return object : Operation<RunSession> {
                override val id = "launch"

                override fun events(): Stream<OperationEvent<RunSession>> {
                    val running =
                        Stream.of(
                            OperationEvent(
                                id,
                                0,
                                "started",
                                OperationPhase.RUNNING,
                                null,
                                emptyList(),
                                emptyList(),
                                null,
                                state.copy(roles = listOf(role.copy(role = "server")), readiness = "starting"),
                            ),
                            OperationEvent(
                                id,
                                1,
                                "started",
                                OperationPhase.RUNNING,
                                null,
                                emptyList(),
                                emptyList(),
                                null,
                                state,
                            ),
                        )
                    val terminal =
                        Stream
                            .generate {
                                if (attachFailure != null) check(stop.await(10, TimeUnit.SECONDS))
                                OperationEvent(
                                    id,
                                    2,
                                    "exit",
                                    OperationPhase.COMPLETED,
                                    null,
                                    emptyList(),
                                    emptyList(),
                                    Result.Success(state.copy(phase = OperationPhase.COMPLETED)),
                                )
                            }.limit(1)
                    return Stream.concat(running, terminal)
                }

                override fun cancel(): Result<Unit> {
                    cancelled.set(true)
                    stop.countDown()
                    return Result.Success(Unit)
                }
            }
        }

        override fun status(run: RunRef): Result<RunSession> = error("No run status was requested.")

        override fun stop(run: RunRef): Result<Unit> = error("No stop was requested.")

        override fun resumeInputs(run: RunRef) = Result.Success(saved)

        override fun checkManagedAttach(
            target: TargetRef,
            destinationId: String,
        ) = Result.Success(Unit)

        override fun launch(request: DebugLaunchRequest): Operation<DebugSnapshot> {
            debugged.set(request)
            val saved =
                role.copy(
                    build = checkNotNull(request.launch.build),
                    destinationId = request.launch.destinationId,
                    role = request.launch.roles.single(),
                )
            val snapshot =
                DebugSnapshot(
                    saved,
                    "interactive",
                    1,
                    destination.capabilities,
                    emptyList(),
                    emptyList(),
                    emptyList(),
                    emptyList(),
                    "native-debug",
                )
            return completed("debug-saved", Result.Success(snapshot))
        }

        override fun attach(request: DebugRequest): Operation<DebugSnapshot> {
            attached.set(request)
            val session =
                DebugSnapshot(
                    request.run,
                    "observe",
                    1,
                    destination.capabilities,
                    emptyList(),
                    emptyList(),
                    emptyList(),
                    emptyList(),
                    "attached",
                )
            return completed("attach", attachFailure ?: Result.Success(session))
        }

        override fun observe(session: DebugSessionRef): Operation<DebugSnapshot> =
            error("No observation was requested.")

        override fun adopt(request: DebugSessionAdoption): Operation<DebugSnapshot> =
            error("This boundary fixture does not reattach a session from another host.")

        override fun currentSession(run: RunRef): Result<DebugSessionRef> = error("No debugger status was requested.")

        override fun command(command: DebugCommand): Result<DebugSnapshot> = error("No debug command was requested.")

        override fun detach(run: RunRef): Result<Unit> = error("No detach was requested.")
    }

    private fun <T> completed(
        name: String,
        result: Result<T>,
    ): Operation<T> =
        object : Operation<T> {
            override val id = name

            override fun events(): Stream<OperationEvent<T>> {
                val phase = if (result is Result.Failure) OperationPhase.FAILED else OperationPhase.COMPLETED
                return Stream.of(OperationEvent(id, 0, name, phase, null, emptyList(), emptyList(), result))
            }

            override fun cancel(): Result<Unit> = Result.Success(Unit)
        }
}
