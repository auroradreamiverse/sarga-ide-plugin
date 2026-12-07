package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugCommand
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugSessionAdoption
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugSessionRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkRunReview
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkRuntimeBinding
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.ObjectNode
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import java.nio.file.Files
import java.nio.file.Path

/** Uses the recorded Course stop and timeline to exercise old, duplicate and malformed SDK session replies. */
@EnabledOnOs(OS.LINUX, OS.MAC)
class SdkDebugSessionLifecycleTest {
    @TempDir
    lateinit var root: Path

    private lateinit var replay: SdkRequestReplay
    private lateinit var debugger: SdkNativeDebugger
    private lateinit var run: RunRef
    private lateinit var native: ObjectNode
    private lateinit var binding: SdkRunBinding
    private lateinit var timeline: List<ObjectNode>

    @BeforeEach
    fun bindTheRecordedCourseSessionToTheWorkspace() {
        replay = SdkRequestReplay(root, "course")
        debugger = SdkNativeDebugger(replay.channel)
        native = fixture("course-debug-launch.json").required("configurationStop").required("result") as ObjectNode
        val owner = native.required("binding") as ObjectNode
        val declarations =
            Files.writeString(replay.scope.root.resolve("sarga.project.json"), """{"targets":[{"id":":course"}]}""")
        val digest = artefactDigest(declarations)
        val world = "/Game/Course"
        owner.put("worldId", world)
        val build =
            ArtefactRef(
                replay.scope.root
                    .resolve("Course.uproject")
                    .toUri(),
                "sarga.artifact.uri",
                digest,
                replay.target,
                null,
                null,
            )
        run =
            RunRef(
                "course-run",
                build,
                sdkIdeText(owner, "destinationId"),
                sdkIdeText(owner, "roleId"),
                sdkIdeText(owner, "processRef"),
                nativeRunId = sdkIdeText(owner, "runId"),
                sdkReview =
                    SdkRunReview(
                        "vinyasa-57bae163-a8be-4e15-918e-dc8cc2c661b1",
                        sdkIdeText(native, "ownerGeneration"),
                        "recorded-sdk",
                        digest,
                        "course-launch-review",
                        "course-launch-revision",
                        sdkIdeText(owner, "buildFingerprint"),
                    ),
                nativeBinding =
                    SdkRuntimeBinding(
                        sdkIdeText(owner, "buildFingerprint"),
                        sdkIdeText(owner, "destinationId"),
                        sdkIdeText(owner, "roleId"),
                        world,
                    ),
            )
        binding = SdkRunBinding(replay.channel, run, world)
        timeline =
            fixture("course-debug-checkpoints.json").map {
                (it as ObjectNode)
                    .put("runId", run.nativeRunId)
                    .put("sessionId", sdkIdeText(native, "sessionId"))
                    .put("processRef", run.processId)
            }
    }

    @AfterEach
    fun closeWorkspaceBinding() = replay.close()

    @Test
    fun refusesUnapprovedBuildOrRunBeforeConsultingTheSdk() {
        val request = request()
        for (invalid in listOf(
            request.copy(grant = request.grant.copy(trusted = false)),
            request.copy(expectedBuild = "previous-build"),
            request.copy(run = run.copy(build = run.build.copy(target = null))),
        )) {
            assertEquals("sdk.unapproved", failure(debugger.attach(invalid)).diagnostics.single().code)
        }
        assertEquals(
            "sdk.unsupported",
            failure(debugger.attach(request.copy(run = run.copy(sdkReview = null)))).diagnostics.single().code,
        )
        assertEquals(0L, replay.requestCount())
    }

    @ParameterizedTest
    @CsvSource(
        "different mode,Sarga attached in a different debugger mode than the approved review.",
        "different owner,'Sarga attached to a different run, process or SDK owner.'",
        "different process,'Sarga attached to a different run, process or SDK owner.'",
    )
    fun rejectsAnAttachmentThatDoesNotMatchTheSdkReview(
        scenario: String,
        message: String,
    ) {
        queueAttachPlan()
        val admission = native.deepCopy()
        when (scenario) {
            "different mode" -> admission.put("mode", "observe")
            "different owner" -> admission.put("ownerGeneration", "other-owner")
            else -> (admission.required("binding") as ObjectNode).put("processRef", "other-process")
        }
        queueAttachment(admission)
        val rejected = failure(debugger.attach(request()))
        assertEquals(message, rejected.diagnostics.single().message)
        assertEquals("sdk.debug-stale", failure(debugger.observe(reference())).diagnostics.single().code)
        assertEquals(3L, replay.requestCount())
    }

    @Test
    fun preservesTheNativeAttachmentDenialBeforeStartingADebugger() {
        replay.fail("run.plan", "DEBUG_BINDING_STALE")
        val first = failure(debugger.attach(request()))
        assertEquals("DEBUG_BINDING_STALE", first.diagnostics.single().code)
        queueAttachPlan()
        replay.fail("debug.attach", "OWNER_EXPIRED")
        val second = failure(debugger.attach(request()))
        assertEquals("OWNER_EXPIRED", second.diagnostics.single().code)
        assertEquals(3L, replay.requestCount())
    }

    @Test
    fun cancelDuringReviewPreventsTheDebugAttachRequest() {
        queueAttachPlan()
        val operation =
            replay.pauseReply(0).use {
                debugger.attach(request()).also { selected ->
                    replay.awaitRequest(0)
                    assertTrue(selected.cancel() is Result.Success)
                }
            }

        assertEquals(SDK_CANCELLED_CODE, failure(operation).diagnostics.single().code)
        assertEquals(1L, replay.requestCount())
        assertEquals("sdk.debug-stale", (debugger.detach(run) as Result.Failure).diagnostics.single().code)
    }

    @Test
    fun detachesAnSdkSessionThatArrivesAfterCancellationOfItsAttachment() {
        queueAttachPlan()
        queueAttachment(native)
        replay.respond(
            "operation.cancel",
            sdkIdeJson
                .createObjectNode()
                .put(
                    "operationId",
                    "course-attach-operation",
                ).put("cancellationRequested", true),
        )
        val owner = sdkIdeText(native, "sessionId")
        replay.respond("debug.control", detachReply(owner))
        val operation =
            replay.pauseReply(2).use {
                debugger.attach(request()).also { selected ->
                    replay.awaitRequest(2)
                    assertTrue(selected.cancel() is Result.Success)
                }
            }

        val terminal = operation.events().use { it.toList().last() }
        assertEquals(OperationPhase.CANCELLED, terminal.phase)
        assertEquals(SDK_CANCELLED_CODE, (terminal.terminal as Result.Failure).diagnostics.single().code)
        assertEquals("course-attach-operation", sdkIdeText(replay.payload(3).required("operation"), "operationId"))
        assertEquals(owner, sdkIdeText(replay.payload(4), "sessionId"))
        assertEquals("detach", sdkIdeText(replay.payload(4), "action"))
        assertEquals("sdk.debug-stale", (debugger.detach(run) as Result.Failure).diagnostics.single().code)
        assertEquals(5L, replay.requestCount())
    }

    @Test
    fun removesTheDebugOwnerOnlyAfterTheExactDetachCommandSucceeds() {
        queueAttachPlan()
        queueAttachment(native)
        val attached = (result(debugger.attach(request())) as Result.Success).value
        val detach = DebugCommand(run, "detach", null, null, null, null, attached.sessionId)
        replay.respond("debug.control", detachReply(attached.sessionId).put("state", "paused"))
        val refused = debugger.command(detach) as Result.Failure
        assertEquals("sdk.debug-control", refused.diagnostics.single().code)
        assertEquals("Sarga did not acknowledge the requested debugger state.", refused.diagnostics.single().message)

        replay.respond("debug.control", detachReply(attached.sessionId))
        val released = (debugger.command(detach) as Result.Success).value
        assertEquals("terminated", released.mode)
        assertEquals(attached.sessionId, sdkIdeText(replay.payload(3), "sessionId"))
        assertEquals(attached.sessionId, sdkIdeText(replay.payload(4), "sessionId"))
        assertEquals("sdk.debug-stale", failure(debugger.observe(reference())).diagnostics.single().code)
        assertEquals(5L, replay.requestCount())
    }

    @ParameterizedTest
    @CsvSource("cancelled,sdk.cancelled", "failed,sdk.debug-attach", "rejected,sdk.debug-attach")
    fun rejectsAnAttachmentThatTerminatesWithoutAControlOwner(
        status: String,
        diagnostic: String,
    ) {
        queueAttachPlan()
        queueAttachment(native, terminalStatus = status)
        val events = debugger.attach(request()).events().use { it.toList() }
        val terminal = events.last()
        assertEquals(diagnostic, (terminal.terminal as Result.Failure).diagnostics.single().code)
        assertEquals(if (status == "cancelled") OperationPhase.CANCELLED else OperationPhase.FAILED, terminal.phase)
        assertTrue(events.all { it.snapshot == null })
        assertEquals("sdk.debug-stale", (debugger.detach(run) as Result.Failure).diagnostics.single().code)
        assertEquals(3L, replay.requestCount())
    }

    @Test
    fun detachesOnlyASecondAdmittedSessionAndKeepsTheOriginalControlOwner() {
        queueAttachPlan()
        queueAttachment(native)
        val accepted = (result(debugger.attach(request())) as Result.Success).value
        queueAttachPlan()
        val duplicate = native.deepCopy().put("sessionId", "duplicate-course-session")
        queueAttachment(duplicate)
        replay.respond("debug.control", detachReply("duplicate-course-session"))
        assertEquals("sdk.debug-active", failure(debugger.attach(request())).diagnostics.single().code)
        assertEquals("duplicate-course-session", sdkIdeText(replay.payload(6), "sessionId"))
        assertEquals("detach", sdkIdeText(replay.payload(6), "action"))

        val wrong = DebugCommand(run, "detach", null, null, null, null, "other-session")
        val rejected = debugger.command(wrong) as Result.Failure
        assertEquals("sdk.debug-stale", rejected.diagnostics.single().code)
        replay.respond("debug.control", detachReply(accepted.sessionId))
        val detached = debugger.command(wrong.copy(sessionId = accepted.sessionId)) as Result.Success
        assertEquals("terminated", detached.value.mode)
        assertEquals(accepted.sessionId, sdkIdeText(replay.payload(7), "sessionId"))
        assertEquals("sdk.debug-stale", (debugger.detach(run) as Result.Failure).diagnostics.single().code)
    }

    @Test
    fun retiresTheObservedSessionAfterItsLastNativeCheckpoint() {
        queueAttachPlan()
        queueAttachment(native)
        val attached = (result(debugger.attach(request())) as Result.Success).value
        replay.records("debug.observe", listOf(page(0, false)), 0)
        replay.records("debug.observe", timeline.take(2) + listOf(page(2, false)), 0)
        val exit =
            timeline
                .last()
                .deepCopy()
                .put("kind", "terminated")
                .put("sequence", 4)
                .put("exitCode", 0)
        exit.remove("snapshot")
        replay.records("debug.observe", listOf(timeline.last(), exit, page(4, true)), 0)
        val operation = debugger.observe(DebugSessionRef(run, attached.sessionId))
        val events = operation.events().use { it.toList() }
        val completed = events.last()
        val final = (completed.terminal as Result.Success).value
        assertEquals(OperationPhase.COMPLETED, completed.phase)
        assertEquals(
            listOf(1L, 2L, 3L),
            events.filter { it.stage == "checkpoint" }.map { it.snapshot?.checkpoint?.sequence },
        )
        assertEquals("terminated", final.mode)
        assertEquals(0, final.exitCode)
        assertEquals(4L, final.checkpoint?.sequence)
        assertEquals(listOf(0L, 0L, 2L), (3..5).map { replay.payload(it).debugLong("afterSequence") })
        assertEquals("sdk.debug-stale", failure(debugger.observe(reference())).diagnostics.single().code)
    }

    @Test
    fun checksTheOriginalStopThreadBeforeAdoptingTheSession() {
        val initial = SdkDebugSession(binding, native).initial
        val approved = DebugSessionAdoption(initial, grant("debug.launch"))
        val row = fixture("course-debug.json").required("stack") as ObjectNode
        row.put("sessionId", initial.sessionId).put("stopRevision", initial.revision)
        row.items("frames").forEach {
            (it as ObjectNode)
                .put("sessionId", initial.sessionId)
                .put("stopRevision", initial.revision)
                .put("threadId", initial.stoppedThreadId)
        }
        val unrelatedStack = row.deepCopy()
        (unrelatedStack.items("frames").first() as ObjectNode).put("threadId", "different-course-thread")
        replay.respond("debug.control", unrelatedStack)
        val rejected = failure(debugger.adopt(approved))
        assertTrue(
            rejected.diagnostics
                .single()
                .message
                .contains("thread"),
        )

        replay.respond("debug.control", row)
        val adopted = (result(debugger.adopt(approved)) as Result.Success).value
        assertEquals(initial.stoppedThreadId, sdkIdeText(replay.payload(1).required("arguments"), "threadId"))
        assertEquals(initial.sessionId, adopted.sessionId)
        assertEquals(initial.revision, adopted.revision)
        assertEquals(initial.stoppedThreadId, adopted.frames.first().threadId)

        replay.respond("debug.control", row)
        assertEquals("sdk.debug-active", failure(debugger.adopt(approved)).diagnostics.single().code)
        val invalid =
            listOf(
                approved.copy(snapshot = initial.copy(mode = "running")),
                approved.copy(snapshot = initial.copy(stoppedThreadId = null)),
                approved.copy(snapshot = initial.copy(run = run.copy(sdkReview = null))),
                approved.copy(grant = grant("debug.attach")),
            )
        for (request in invalid) {
            assertEquals("sdk.unapproved", failure(debugger.adopt(request)).diagnostics.single().code)
        }
        assertEquals(3L, replay.requestCount())
    }

    @ParameterizedTest
    @CsvSource(
        "world,Select the world reported by Sarga for this run.",
        "workspace,Select a reviewed SDK run in the active workspace.",
        "foreign session,Select a reviewed SDK run in the active workspace.",
        "changed declaration,The Sarga project declarations changed after launch.",
        "missing declaration,The Sarga project declarations changed after launch.",
    )
    fun refusesToAttachWhenTheOriginalRunCanNoLongerBeProven(
        reason: String,
        message: String,
    ) {
        val declarations = replay.scope.root.resolve("sarga.project.json")
        val edited =
            when (reason) {
                "world" -> {
                    request().copy(world = "/Game/AnotherWorld")
                }

                "workspace" -> {
                    val target = replay.target.copy(workspace = replay.target.workspace.copy(revision = 2))
                    val changed = run.copy(build = run.build.copy(target = target))
                    request().copy(run = changed, grant = request().grant.copy(workspace = target.workspace))
                }

                "foreign session" -> {
                    val changed = run.copy(sdkReview = binding.review.copy(hostSession = "another-host"))
                    request().copy(run = changed)
                }

                "changed declaration" -> {
                    Files.writeString(declarations, """{"targets":[]}""")
                    request()
                }

                else -> {
                    Files.delete(declarations)
                    request()
                }
            }

        val declined = failure(debugger.attach(edited))

        assertEquals(message, declined.diagnostics.single().message)
        assertEquals(0L, replay.requestCount())
    }

    @ParameterizedTest
    @CsvSource("owner", "mode", "binding", "prerequisite")
    fun requiresAValidNativeAttachPlanBeforeSendingDebugAttach(reason: String) {
        val plan = attachmentPlan()
        when (reason) {
            "owner" -> {
                plan.put("ownerGeneration", "other-host")
            }

            "mode" -> {
                plan.put("mode", "observe")
            }

            "binding" -> {
                (plan.required("binding") as ObjectNode).put("processRef", "other-process")
            }

            else -> {
                plan
                    .withArray("prerequisites")
                    .addObject()
                    .put("code", "DEBUG_PROCESS_NOT_READY")
                    .put("message", "The reviewed Course process is not ready.")
            }
        }
        replay.respond("run.plan", plan)

        val declined = failure(debugger.attach(request())).diagnostics.single()

        if (reason == "prerequisite") {
            assertEquals("DEBUG_PROCESS_NOT_READY", declined.code)
        } else {
            assertEquals("Sarga reviewed a different run, process or debugger mode.", declined.message)
        }
        assertEquals(1L, replay.requestCount())
    }

    @Test
    fun usesTheOriginalApprovalWhenTheSdkOnlySupportsLegacyAttachmentReview() {
        replay.fail("run.plan", "INVALID_REQUEST")
        queueAttachment(native)

        val attached = (result(debugger.attach(request())) as Result.Success).value

        assertEquals(sdkIdeText(native, "sessionId"), attached.sessionId)
        val authorization = replay.payload(1).required("review")
        assertEquals(binding.review.planId, sdkIdeText(authorization, "planId"))
        assertEquals(binding.review.planRevision, sdkIdeText(authorization, "planRevision"))
        assertEquals(native.required("binding"), replay.payload(1).required("binding"))
    }

    @ParameterizedTest
    @ValueSource(strings = ["native denial", "foreign session", "unconfirmed detach"])
    fun retainsTheOriginalDebuggerUntilItsDetachIsConfirmed(reason: String) {
        queueAttachPlan()
        queueAttachment(native)
        val active = (result(debugger.attach(request())) as Result.Success).value
        if (reason == "native denial") {
            replay.fail("debug.control", "DEBUG_SESSION_BUSY")
        } else {
            val response =
                if (reason == "foreign session") {
                    detachReply("another-course-session")
                } else {
                    detachReply(active.sessionId).put("state", "active")
                }
            replay.respond("debug.control", response)
        }

        val denied = debugger.detach(run) as Result.Failure

        assertEquals(
            if (reason ==
                "native denial"
            ) {
                "DEBUG_SESSION_BUSY"
            } else {
                "sdk.debug-detach"
            },
            denied.diagnostics.single().code,
        )
        replay.respond("debug.control", detachReply(active.sessionId))
        assertTrue(debugger.detach(run) is Result.Success)
        assertEquals(active.sessionId, sdkIdeText(replay.payload(3), "sessionId"))
        assertEquals(active.sessionId, sdkIdeText(replay.payload(4), "sessionId"))
        assertEquals("sdk.debug-stale", (debugger.detach(run) as Result.Failure).diagnostics.single().code)
    }

    @ParameterizedTest
    @ValueSource(strings = ["provider failure", "terminal without exit"])
    fun keepsTheOriginalDebugSessionAvailableAfterAnUnconfirmedObservationEnd(reason: String) {
        queueAttachPlan()
        queueAttachment(native)
        val attached = (result(debugger.attach(request())) as Result.Success).value
        if (reason == "provider failure") {
            val response = sdkIdeJson.createObjectNode().put("type", "terminal").put("status", "rejected")
            response
                .putArray("diagnostics")
                .addObject()
                .put("code", "DEBUG_CURSOR_EXPIRED")
                .put("message", "The last Course checkpoint expired.")
            replay.records("debug.observe", listOf(response), 2)
        } else {
            replay.records("debug.observe", listOf(page(0, true)), 0)
        }

        val observed = failure(debugger.observe(DebugSessionRef(run, attached.sessionId)))

        assertEquals(
            if (reason == "provider failure") "DEBUG_CURSOR_EXPIRED" else "sdk.operation",
            observed.diagnostics.single().code,
        )
        replay.respond("debug.control", detachReply(attached.sessionId))
        assertTrue(debugger.detach(run) is Result.Success)
        assertEquals(attached.sessionId, sdkIdeText(replay.payload(4), "sessionId"))
    }

    private fun queueAttachPlan() = replay.respond("run.plan", attachmentPlan())

    private fun attachmentPlan(): ObjectNode {
        val plan =
            sdkIdeJson
                .createObjectNode()
                .put("ownerGeneration", binding.review.hostGeneration)
                .put("mode", binding.debuggerMode)
                .put("planId", "course-debug-attach")
                .put("planRevision", "course-debug-attach-review")
        plan.set<JsonNode>("binding", native.required("binding").deepCopy<JsonNode>())
        plan.putArray("prerequisites")
        return plan
    }

    private fun queueAttachment(
        session: ObjectNode,
        terminalStatus: String = "ok",
    ) {
        val nativeId = "course-attach-operation"
        val accepted = sdkIdeJson.createObjectNode().put("status", "accepted").put("operationId", nativeId)
        accepted
            .putObject("result")
            .put("operationId", nativeId)
            .put("hostGeneration", binding.review.hostGeneration)
            .put("admittedRevision", "admitted-course-attachment")
        val end =
            sdkIdeJson
                .createObjectNode()
                .put("type", "terminal")
                .put("status", terminalStatus)
                .put("operationId", nativeId)
        if (terminalStatus == "ok") end.set<JsonNode>("result", session)
        replay.records("debug.attach", listOf(accepted), 0)
        replay.records(
            "operation.observe",
            listOf(end),
            if (terminalStatus ==
                "ok"
            ) {
                0
            } else {
                sdkIdeFailureExit(terminalStatus)
            },
        )
    }

    private fun page(
        after: Long,
        terminal: Boolean,
    ): JsonNode {
        val value = sdkIdeJson.createObjectNode().put("type", "terminal").put("status", "ok")
        value
            .putObject("result")
            .put("sessionId", reference().sessionId)
            .put("afterSequence", after)
            .put("terminal", terminal)
            .putArray("events")
        return value
    }

    private fun detachReply(session: String): ObjectNode =
        sdkIdeJson
            .createObjectNode()
            .put("action", "detach")
            .put("sessionId", session)
            .put("state", "detached")

    private fun reference() = DebugSessionRef(run, sdkIdeText(native, "sessionId"))

    private fun request() = DebugRequest(run, binding.world, run.build.identity, grant("debug.attach"))

    private fun grant(action: String) =
        ActionGrant(
            replay.target.workspace,
            action,
            true,
            replay.target.graphFingerprint,
            "Review Course debug session",
        )

    private fun result(operation: Operation<DebugSnapshot>): Result<DebugSnapshot> =
        operation.events().use { checkNotNull(it.toList().last().terminal) }

    private fun failure(operation: Operation<DebugSnapshot>): Result.Failure = result(operation) as Result.Failure

    private fun fixture(name: String): JsonNode =
        checkNotNull(javaClass.getResourceAsStream("/sdk-runtime-replies/$name")).use { sdkIdeJson.readTree(it) }
}
