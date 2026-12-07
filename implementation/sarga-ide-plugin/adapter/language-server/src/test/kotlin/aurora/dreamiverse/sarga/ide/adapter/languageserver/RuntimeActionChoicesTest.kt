package aurora.dreamiverse.sarga.ide.adapter.languageserver

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CapabilitySet
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugSessionRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ExecutionClientApi
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.InspectionQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.LaunchPlan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.LaunchRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunDestination
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunSession
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RuntimeCaptureOption
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RuntimeObservation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkRunReview
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkRuntimeBinding
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetModel
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

class RuntimeActionChoicesTest {
    @TempDir
    lateinit var workspace: Path

    @Test
    fun keepsResultsOnTheirExactRoleAndLeavesSharedLogsUnassigned() {
        val course = CourseRuntime(workspace)
        val clientOutput = course.output("client-frame.png", course.client)
        val serverOutput = course.output("server-checkpoint.json", course.server)
        val shared =
            course
                .session(
                    listOf(course.client, course.server),
                ).copy(outputs = listOf(clientOutput, serverOutput))
        val choices = course.actions(course.client, Result.success(shared))

        val evidence = checkNotNull(choices.workflow("run.results").runResults)
        assertEquals(course.client.nativeOperationId, evidence.operationId)
        assertEquals(listOf(clientOutput), evidence.outputs)
        assertTrue(evidence.logs.isEmpty() && evidence.liveLogs.isEmpty())
        assertTrue(evidence.sharedLogs)
        val logs = choices.workflow("run.logs")
        assertEquals(shared.logs, logs.artefacts)
        assertEquals(shared.liveLogs, logs.logUris)

        val linked = course.server.copy(nativeOperationId = course.client.nativeOperationId)
        val ambiguous = shared.copy(roles = listOf(course.client, linked))
        val sharedChoices = course.actions(course.client, Result.success(ambiguous))
        val ambiguousEvidence = checkNotNull(sharedChoices.workflow("run.results").runResults)
        assertNull(ambiguousEvidence.operationId)
        assertTrue(ambiguousEvidence.outputs.isEmpty())
    }

    @Test
    fun usesTheProviderReviewForEachLiveCaptureAndShowsTheExactDebuggerBinding() {
        val course = CourseRuntime(workspace)
        val unavailable = workspaceFailure("RUNTIME_TRACE_DISABLED", "Enable the Unreal Insights trace channel.")
        val blocked = unavailable.diagnostics.single()
        val trace =
            RuntimeCaptureOption("trace", "sarga-runtime-trace", "live", "supported", "trace-review-7", emptyList())
        val frame = RuntimeCaptureOption("frame", "image/png", "live", "unavailable", null, listOf(blocked))
        val observation = course.observation.copy(captureOptions = listOf(trace, frame))
        val attached = DebugSessionRef(course.client, "course-client-debug")
        val session = course.session(listOf(course.client))
        val choices =
            course.actions(
                course.client,
                Result.success(session),
                Result.success(observation),
                Result.success(attached),
            )

        val capture = choices.getValue("run.capture")
        val candidates = capture.candidates.associateBy { it.label }
        assertNull(capture.diagnostic)
        assertEquals(trace, candidates.getValue("trace").workflow?.capture)
        assertNull(candidates.getValue("trace").diagnostic)
        assertEquals(blocked, candidates.getValue("frame").diagnostic)
        assertEquals(attached, choices.workflow("run.detach").debugger)
        assertFalse("run.attach" in choices)
        assertEquals(course.client, choices.workflow("run.stop").run)
        assertEquals(observation, choices.workflow("run.inspect").runtime)

        val evidence = checkNotNull(choices.workflow("run.results").runResults)
        assertEquals(session.logs, evidence.logs)
        assertEquals(session.liveLogs, evidence.liveLogs)
        assertFalse(evidence.sharedLogs)
    }

    @Test
    fun retainsCompletedOutputsWhenTheRuntimeProviderCannotInspectTheRole() {
        val course = CourseRuntime(workspace)
        val output = course.output("client-frame.png", course.client)
        val session = course.session(listOf(course.client))
        val finished = session.copy(phase = OperationPhase.COMPLETED, outputs = listOf(output))
        val unavailable = workspaceFailure("RUNTIME_OBSERVATION_STALE", "The Course client has stopped.")
        val choices = course.actions(course.client, Result.success(finished), unavailable)

        assertEquals(unavailable.diagnostics.single(), choices.getValue("run.inspect").diagnostic)
        val evidence = checkNotNull(choices.workflow("run.results").runResults)
        assertEquals(OperationPhase.COMPLETED, evidence.phase)
        assertEquals(listOf(output), evidence.outputs)
        assertTrue("run.restart" in choices)
        assertTrue(listOf("run.stop", "run.attach", "run.detach", "run.capture").none(choices::containsKey))
    }

    @Test
    fun offersLiveControlsForAnExternallyOwnedRoleAndHonorsCaptureCapability() {
        val course = CourseRuntime(workspace)
        val live = course.observation.copy(captureKinds = listOf("trace"))
        val missing = workspaceFailure("CAPTURE_PROFILE_REQUIRED", "Select an installed capture profile.")
        val diagnostic = missing.diagnostics.single()
        val capabilities = course.target.capabilities
        val revised =
            capabilities.copy(
                available = capabilities.available - "runtime.capture",
                unavailable = mapOf("runtime.capture" to diagnostic),
            )
        val target = course.target.copy(capabilities = revised)
        val detached = workspaceFailure("run.unknown", "Use the owning editor.")
        val choices = course.actions(course.client, detached, Result.success(live), target = target)

        assertEquals(diagnostic, choices.getValue("run.capture").diagnostic)
        assertEquals(course.client, choices.workflow("run.attach").run)
        assertTrue("run.stop" in choices)
        assertNull(choices.workflow("run.results").runResults?.phase)
    }

    @Test
    fun keepsOnlyRecordedResultsWhenTheRoleCannotBeInspected() {
        val course = CourseRuntime(workspace)
        val missing = workspaceFailure("run.unknown", "The owning editor closed.")
        val unavailable = workspaceFailure("RUNTIME_PROFILE_REQUIRED", "Install the reviewed runtime profile.")
        val capabilities = course.target.capabilities
        val target =
            course.target.copy(
                capabilities =
                    capabilities.copy(
                        available = capabilities.available - "runtime.inspect",
                        unavailable = mapOf("runtime.inspect" to unavailable.diagnostics.single()),
                    ),
            )
        val choices = course.actions(course.client, missing, Result.success(course.observation), target = target)
        assertEquals(setOf("run.results"), choices.keys)
        val retained = checkNotNull(choices.workflow("run.results").runResults)
        assertEquals(course.client.nativeOperationId, retained.operationId)
        assertTrue(retained.outputs.isEmpty() && retained.logs.isEmpty() && retained.liveLogs.isEmpty())

        val withoutReview = course.client.copy(sdkReview = null)
        val unreviewed = course.actions(withoutReview, missing, Result.success(course.observation))
        assertEquals(setOf("run.results"), unreviewed.keys)
        assertEquals(withoutReview, unreviewed.workflow("run.results").run)
    }

    @Test
    fun preservesTheRunningRoleWhenItsCaptureAndAttachPrerequisitesAreMissing() {
        val course = CourseRuntime(workspace)
        val blocked = workspaceFailure("DEBUGGER_PROFILE_REQUIRED", "Register the Course debugger.")
        val capability = course.target.capabilities
        val target =
            course.target.copy(
                capabilities =
                    capability.copy(
                        available = capability.available - "debug.attach",
                        unavailable = mapOf("debug.attach" to blocked.diagnostics.single()),
                    ),
            )
        val option = RuntimeCaptureOption("trace", "sarga-runtime-trace", "live", "unavailable", null, emptyList())
        val observation = course.observation.copy(captureOptions = listOf(option))
        val session = course.session(listOf(course.client))
        val choices =
            course.actions(
                course.client,
                Result.success(session),
                Result.success(observation),
                target = target,
            )
        assertEquals(blocked.diagnostics.single(), choices.getValue("run.attach").diagnostic)
        assertEquals("actions.prerequisite", choices.getValue("run.capture").diagnostic?.code)
        assertEquals(option, choices.workflow("run.capture").capture)
        assertEquals(course.client, choices.workflow("run.stop").run)
    }

    @Test
    fun reportsInspectionFailureOnlyWhenTheUnresolvedRunHasAnInspectableIdentity() {
        val course = CourseRuntime(workspace)
        val local = workspaceFailure("run.unknown", "The owning editor closed.")
        val inspection = workspaceFailure("RUNTIME_OBSERVATION_STALE", "The SDK stopped retaining the observation.")
        val withoutNativeRun = course.client.copy(nativeRunId = null)
        assertEquals(local, course.resolve(withoutNativeRun, local, inspection))

        val withoutOperation = course.client.copy(nativeOperationId = null)
        assertEquals(inspection, course.resolve(withoutOperation, local, inspection))

        val observed = course.observation.copy(run = withoutOperation, availability = "recorded")
        val archived = course.actions(withoutOperation, local, Result.success(observed))
        assertEquals(observed, archived.workflow("run.inspect").runtime)
        assertTrue(listOf("run.attach", "run.stop", "run.logs").none(archived::containsKey))
        assertNull(archived.workflow("run.results").runResults?.operationId)
    }

    @Test
    fun leavesSharedLiveLogsUnassignedAndKeepsSdkCapturePrerequisites() {
        val course = CourseRuntime(workspace)
        val client = course.client.copy(nativeOperationId = null)
        val output = course.output("server-frame.png", course.server)
        val running = course.session(listOf(client, course.server)).copy(logs = emptyList(), outputs = listOf(output))
        val profile = workspaceFailure("CAPTURE_PROFILE_REQUIRED", "Select an installed capture profile.")
        val capability = course.target.capabilities
        val target =
            course.target.copy(
                capabilities =
                    capability.copy(
                        available = capability.available - "runtime.capture",
                        unavailable = mapOf("runtime.capture" to profile.diagnostics.single()),
                    ),
            )
        val review = RuntimeCaptureOption("trace", "sarga-runtime-trace", "live", "supported", "reviewed", emptyList())
        val observation = course.observation.copy(run = client, captureOptions = listOf(review))
        val choices = course.actions(client, Result.success(running), Result.success(observation), target = target)
        val results = checkNotNull(choices.workflow("run.results").runResults)
        assertTrue(results.sharedLogs)
        assertTrue(results.outputs.isEmpty() && results.liveLogs.isEmpty())
        assertEquals(running.liveLogs, choices.workflow("run.logs").logUris)
        assertEquals(profile.diagnostics.single(), choices.getValue("run.capture").diagnostic)
        assertEquals(review, choices.workflow("run.capture").capture)
    }

    @Test
    fun keepsManagedRunLogsAndControlsWhenNoNativeObservationExists() {
        val course = CourseRuntime(workspace)
        val local = course.client.copy(nativeOperationId = null, nativeRunId = null, sdkReview = null)
        val log = course.session(listOf(local)).copy(liveLogs = emptyList())
        val choices = course.actions(local, Result.success(log))
        assertEquals("actions.prerequisite", choices.getValue("run.inspect").diagnostic?.code)
        assertEquals(log.logs, choices.workflow("run.logs").artefacts)
        assertEquals(log.logs, choices.workflow("run.results").runResults?.logs)
        assertEquals(local, choices.workflow("run.attach").run)
        assertEquals(local, choices.workflow("run.stop").run)
        assertFalse("run.capture" in choices)
    }

    @Test
    fun keepsSupportedCaptureKindsWhenTheSdkHasNoPerKindReviewOptions() {
        val course = CourseRuntime(workspace)
        val observation = course.observation.copy(captureKinds = listOf("trace"))
        val snapshot = course.session(listOf(course.client)).copy(logs = emptyList(), liveLogs = emptyList())
        val choices = course.actions(course.client, Result.success(snapshot), Result.success(observation))
        val capture = choices.getValue("run.capture").candidates.single()
        assertNull(capture.diagnostic)
        assertNull(capture.workflow?.capture)
        assertEquals(observation, capture.workflow?.runtime)
        assertEquals(course.client, capture.workflow?.run)
        assertFalse("run.logs" in choices)
    }

    private fun Map<String, ContextualAction>.workflow(id: String): ContextualWorkflowChoice =
        checkNotNull(getValue(id).candidates.single().workflow)

    private class CourseRuntime(
        root: Path,
    ) {
        private val ref =
            TargetRef(
                WorkspaceRef("course", root.toUri(), 1),
                ":",
                "course",
                "sarga",
                "course-graph",
                SourceDialect.KOTLIN,
            )
        private val capabilities =
            CapabilitySet(setOf("runtime.inspect", "runtime.capture", "debug.attach"), emptyMap(), "course-profile")
        val target = TargetModel(ref, emptyList(), emptyList(), emptyList(), emptyList(), capabilities)
        private val build =
            ArtefactRef(root.resolve("Course.pkg").toUri(), "sarga-unreal-package", "course-build", ref, null, null)
        private val plan =
            LaunchPlan(
                LaunchRequest(
                    ref,
                    build,
                    "desktop-packaged",
                    "desktop",
                    ":course-play",
                    null,
                    emptyList(),
                    listOf("client", "server"),
                    false,
                    ActionGrant(ref.workspace, "run", true, ref.graphFingerprint, "Run Course"),
                ),
                RunDestination("desktop-packaged", "macos", "desktop", "1", "arm64", capabilities),
                build,
                emptyList(),
            )
        val client = role("client", "launch-client")
        val server = role("server", "launch-server")
        val observation = RuntimeObservation(client, "course-world", "live", 7, emptyList(), availability = "live")

        private fun role(
            id: String,
            operation: String,
        ) = RunRef(
            "run-$id",
            build,
            plan.destination.id,
            id,
            "process-$id",
            "native-$id",
            operation,
            ":course-play",
            SdkRunReview(
                "course-ide",
                "owner",
                "sdk",
                ref.graphFingerprint,
                "course-plan",
                "launch-review",
                build.identity,
            ),
            SdkRuntimeBinding(build.identity, plan.destination.id, id, "course-world"),
        )

        fun output(
            name: String,
            role: RunRef,
        ): ArtefactRef =
            ArtefactRef(
                ref.workspace.root.resolve(name),
                "sarga-run-output",
                name,
                ref,
                role.nativeOperationId,
                null,
                nativeOperationId = role.nativeOperationId,
            )

        fun session(roles: List<RunRef>): RunSession =
            RunSession(
                "course-session",
                plan,
                roles,
                OperationPhase.RUNNING,
                listOf(
                    ArtefactRef(
                        ref.workspace.root.resolve("course.log"),
                        "sarga-run-log",
                        "course-log",
                        ref,
                        null,
                        null,
                    ),
                ),
                listOf(ref.workspace.root.resolve("course-live.log")),
            )

        fun actions(
            run: RunRef,
            status: Result<RunSession>,
            observation: Result<RuntimeObservation> =
                workspaceFailure("runtime.unavailable", "No observation was reported."),
            debugger: Result<DebugSessionRef> = workspaceFailure("debug.not-attached", "The role has no debugger."),
            target: TargetModel = this.target,
        ): Map<String, ContextualAction> =
            (resolve(run, status, observation, debugger, target) as Result.Success)
                .value
                .associateBy(ContextualAction::id)

        fun resolve(
            run: RunRef,
            status: Result<RunSession>,
            observation: Result<RuntimeObservation> =
                workspaceFailure("runtime.unavailable", "No observation was reported."),
            debugger: Result<DebugSessionRef> = workspaceFailure("debug.not-attached", "The role has no debugger."),
            target: TargetModel = this.target,
        ): Result<List<ContextualAction>> =
            SargaClientComposition().use { clients ->
                // Replay simultaneous role snapshots without launching a native game for a menu test.
                val selected = run
                val sdk =
                    object : ExecutionClientApi by clients.execution {
                        override fun runStatus(run: RunRef): Result<RunSession> {
                            assertEquals(selected, run)
                            return status
                        }

                        override fun inspect(query: InspectionQuery): Result<RuntimeObservation> {
                            assertEquals(run, query.run)
                            assertEquals(run.nativeBinding?.worldId, query.world)
                            return observation
                        }

                        override fun debugSession(run: RunRef): Result<DebugSessionRef> = debugger
                    }
                RuntimeActionChoices(sdk).resolve(run, target)
            }
    }
}
