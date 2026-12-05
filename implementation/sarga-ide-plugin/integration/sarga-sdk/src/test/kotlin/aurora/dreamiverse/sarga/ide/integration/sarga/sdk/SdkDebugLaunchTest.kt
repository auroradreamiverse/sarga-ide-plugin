package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugLaunchRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.LaunchRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationEvent
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunSession
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.ObjectNode
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertInstanceOf
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path

/** Replays the installed SDK’s Course launch to exercise invalid replies. */
@EnabledOnOs(OS.LINUX, OS.MAC)
class SdkDebugLaunchTest {
    @TempDir
    lateinit var root: Path

    private lateinit var replay: SdkRequestReplay
    private lateinit var debugger: SdkNativeDebugger
    private lateinit var fixture: JsonNode
    private lateinit var request: DebugLaunchRequest
    private lateinit var stop: ObjectNode
    private lateinit var session: ObjectNode
    private lateinit var declarations: Path

    @BeforeEach
    fun selectTheRecordedCourseArchiveAndNativeConfigurationStop() {
        fixture =
            checkNotNull(javaClass.getResourceAsStream("/sdk-runtime-replies/course-debug-launch.json")).use {
                sdkIdeJson.readTree(it)
            }
        stop = record("configurationStop")
        session = stop.required("result") as ObjectNode
        replay = SdkRequestReplay(root, "course")
        replay.announceSession(session.sdkText("ownerGeneration"))
        declarations =
            Files.writeString(replay.scope.root.resolve("sarga.project.json"), """{"targets":[{"id":":course"}]}""")
        debugger = SdkNativeDebugger(replay.channel)
        val archived = fixture.required("archive").required("receipt")
        val build =
            ArtefactRef(
                URI(archived.sdkText("uri")),
                archived.sdkText("format"),
                archived.sdkText("digest"),
                replay.target,
                null,
                null,
                archived.sdkText("receiptId"),
            )
        val reviewed = fixture.required("review").required("selection")
        val launch =
            LaunchRequest(
                replay.target,
                build,
                reviewed.sdkText("destinationId"),
                reviewed.sdkText("variantId"),
                reviewed.sdkText("entryId"),
                null,
                emptyList(),
                listOf(reviewed.sdkText("roleId")),
                true,
                grant("run"),
            )
        request = DebugLaunchRequest(launch, grant("debug.launch"))
    }

    @AfterEach
    fun closeWorkspaceSession() = replay.close()

    @ParameterizedTest
    @ValueSource(strings = ["destination", "mode", "capability", "empty stop", "missing process"])
    fun stopsOnlyTheOwnedRunWhenItCannotAdoptAConfigurationStop(reason: String) {
        val binding = session.required("binding") as ObjectNode
        when (reason) {
            "destination" -> binding.put("destinationId", "desktop-editor-play")
            "mode" -> session.put("mode", "observe")
            "capability" -> (session.required("capabilities") as ObjectNode).put("configurationStop", false)
            "empty stop" -> session.putNull("snapshot")
            "missing process" -> binding.remove("processRef")
        }
        queuePlanAndAdmission()
        replay.records("operation.observe", listOf(stop), 0)
        replay.respond("run.control", record("stop"))

        val events = launch()

        assertFailure(events, OperationPhase.FAILED, "sdk.operation")
        assertEquals(5L, replay.requestCount())
        val cleanup = replay.payload(4)
        assertEquals(binding.sdkText("runId"), cleanup.sdkText("runId"))
        assertEquals(request.launch.roles.single(), cleanup.sdkText("roleId"))
        assertEquals("stop", cleanup.sdkText("action"))
        assertTrue(
            replay
                .payload(2)
                .required("review")
                .sdkText("authorizationRef")
                .isNotBlank(),
        )
        assertEquals("interactive", replay.payload(1).sdkText("debugMode"))
    }

    @Test
    fun refusesToSendRunControlForAConfigurationStopOwnedByAnotherSdkHost() {
        session.put("ownerGeneration", "expired-sdk-generation")
        queuePlanAndAdmission()
        replay.records("operation.observe", listOf(stop), 0)

        val events = launch()

        val error = assertInstanceOf<Result.Failure>(events.last().terminal).diagnostics.single()
        assertTrue(error.message.contains("different SDK owner"))
        assertEquals(4L, replay.requestCount())
    }

    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun preservesTheRejectedStopAndReportsAFailedOrUnrelatedCleanup(denied: Boolean) {
        session.put("mode", "observe")
        queuePlanAndAdmission()
        replay.records("operation.observe", listOf(stop), 0)
        if (denied) {
            replay.fail("run.control", "RUN_CONTROL_STALE")
        } else {
            replay.respond("run.control", record("stop").put("runId", "different-run"))
        }

        val events = launch()

        val failed = assertInstanceOf<Result.Failure>(events.last().terminal).diagnostics.single()
        assertTrue(failed.message.contains("configuration stop"))
        val reported = events.single { it.stage == "configuration" && it.diagnostics.isNotEmpty() }
        assertEquals(if (denied) "RUN_CONTROL_STALE" else "sdk.debug-launch-stop", reported.diagnostics.single().code)
    }

    @ParameterizedTest
    @ValueSource(strings = ["cancelled", "cancelled with no diagnostic", "failed", "failed with no diagnostic"])
    fun keepsTheNativeTerminalPhaseAfterRecordingTheOwnedLaunchOutcome(outcome: String) {
        val status = outcome.substringBefore(' ')
        val native = if (status == "cancelled") "CANCELLED" else "LIVE_DEBUG_UNAVAILABLE"
        stop.put("status", status).remove("result")
        val diagnostics = stop.putArray("diagnostics")
        if (outcome ==
            status
        ) {
            diagnostics.addObject().put("code", native).put("message", "The debugger stopped before entry.")
        }
        queuePlanAndAdmission()
        replay.records("operation.observe", listOf(stop), if (status == "cancelled") 130 else 1)

        val events = launch()

        val code =
            when {
                outcome == status -> native
                status == "cancelled" -> SDK_CANCELLED_CODE
                else -> "sdk.debug-launch"
            }
        val phase = if (status == "cancelled") OperationPhase.CANCELLED else OperationPhase.FAILED
        assertFailure(events, phase, code)
        assertEquals(4L, replay.requestCount())
    }

    @ParameterizedTest
    @ValueSource(strings = ["debug approval", "run approval", "ordinary launch", "restart"])
    fun requiresApprovalForAnExactNewInteractiveLaunch(reason: String) {
        val launch = request.launch
        val build = checkNotNull(launch.build)
        val invalid =
            when (reason) {
                "debug approval" -> {
                    request.copy(grant = grant("debug.attach"))
                }

                "run approval" -> {
                    request.copy(launch = launch.copy(grant = launch.grant.copy(trusted = false)))
                }

                "ordinary launch" -> {
                    request.copy(launch = launch.copy(debug = false))
                }

                else -> {
                    request.copy(
                        launch =
                            launch.copy(
                                restartOf = RunRef("previous", build, launch.destinationId, "main", "141"),
                            ),
                    )
                }
            }

        assertFailure(launch(invalid), OperationPhase.FAILED, "sdk.unapproved")
        assertEquals(0L, replay.requestCount())
    }

    @ParameterizedTest
    @ValueSource(strings = ["prerequisite", "stderr rejection"])
    fun preservesNativeLaunchDenialsWithoutAdoptingARun(reason: String) {
        val reviewed = record("review")
        if (reason == "prerequisite") {
            reviewed
                .putArray("prerequisites")
                .addObject()
                .put("code", "LIVE_DEBUG_UNAVAILABLE")
                .put("message", "The standalone debugger is missing.")
                .put("severity", "error")
        }
        replay.respond("receipts.open", record("archive"))
        replay.respond("run.plan", reviewed)
        if (reason == "stderr rejection") replay.fail("debug.launch", "LIVE_DEBUG_UNAVAILABLE")

        assertFailure(launch(), OperationPhase.FAILED, "LIVE_DEBUG_UNAVAILABLE")
        assertEquals(if (reason == "prerequisite") 2L else 3L, replay.requestCount())
    }

    @ParameterizedTest
    @ValueSource(strings = ["missing prerequisite", "incorrect scope", "rejected"])
    fun preservesManagedAttachAvailabilityFromTheSelectedTarget(reason: String) {
        val capability = record("attachCapability")
        val facts = capability.required("projectFacts") as ObjectNode
        val graph = artefactDigest(declarations)
        val item = capability.items("items").single() as ObjectNode
        val scope = item.required("effectiveScope") as ObjectNode
        facts.put("graphRevision", graph)
        scope
            .put(
                "graphRevision",
                graph,
            ).put(
                "workspaceUri",
                replay.scope.root
                    .toUri()
                    .toASCIIString(),
            ).put("sdkRevision", "recorded-sdk")
        val expected =
            when (reason) {
                "missing prerequisite" -> {
                    item
                        .put("state", "missingPrerequisites")
                        .putArray("prerequisites")
                        .addObject()
                        .put("code", "LIVE_DEBUG_UNAVAILABLE")
                        .put("message", "The debugger provider is missing.")
                    "LIVE_DEBUG_UNAVAILABLE"
                }

                "incorrect scope" -> {
                    scope.put("targetId", ":other-course")
                    "sdk.debug-capabilities"
                }

                else -> {
                    "OWNER_EXPIRED"
                }
            }
        if (reason ==
            "rejected"
        ) {
            replay.fail("capabilities.list", expected)
        } else {
            replay.respond("capabilities.list", capability)
        }

        val outcome = debugger.checkManagedAttach(replay.target, request.launch.destinationId)

        assertEquals(expected, assertInstanceOf<Result.Failure>(outcome).diagnostics.single().code)
        assertEquals(listOf("debug.attach"), replay.payload(0).strings("operationIds"))
    }

    @Test
    fun keepsTheNativeInstallDenialBeforeStartingTheLaunchedRole() {
        val planned = record("review").put("installRequired", true)
        planned.required("selection").let { (it as ObjectNode).remove("debugMode") }
        replay.respond("receipts.open", record("archive"))
        replay.respond("run.plan", planned)
        val selected =
            assertInstanceOf<Result.Success<SdkReviewedRun>>(
                SdkRunPlanning(replay.channel).preview(request.launch.copy(debug = false)),
            ).value
        val review =
            mapOf(
                "planId" to selected.review.planId,
                "planRevision" to selected.review.planRevision,
                "authorizationRef" to "authorized-install",
            )
        replay.records("run.install", listOf(record("unsupportedInstall")), 2)
        val operation =
            SdkOperation<RunSession>("run") {
                when (val install = SdkRunInstallation(selected).prepare(review, this)) {
                    is Result.Failure -> install
                    is Result.Success -> error("The SDK did not reject the requested installation.")
                }
            }

        val events = operation.events().use { it.toList() }

        assertFailure(events, OperationPhase.FAILED, "INSTALL_UNAVAILABLE")
        assertEquals(
            review,
            replay.payload(2).required("review").properties().associate {
                it.key to
                    it.value.textValue()
            },
        )
        assertEquals(3L, replay.requestCount())
        assertFalse(events.any { it.stage == "installed" })
    }

    @ParameterizedTest
    @ValueSource(strings = ["desktop-standalone", "local-desktop"])
    fun admitsTheCourseConfigurationStopUnderTheReviewedDesktopDestination(destination: String) {
        val reviewed = record("review")
        (reviewed.required("selection") as ObjectNode).put("destinationId", destination)
        (reviewed.required("destination") as ObjectNode).put("destinationId", destination)
        replay.respond("receipts.open", record("archive"))
        replay.respond("run.plan", reviewed)
        replay.records("debug.launch", listOf(record("admission")), 0)
        val progress =
            sdkIdeJson
                .createObjectNode()
                .put("type", "event")
                .put("operationId", sdkIdeText(stop, "operationId"))
                .put("sequence", 1)
        replay.records("operation.observe", listOf(progress, stop), 0)

        val selected = request.copy(launch = request.launch.copy(destinationId = destination))
        val events = launch(selected)
        val end = events.last()
        val snapshot = assertInstanceOf<Result.Success<DebugSnapshot>>(end.terminal).value

        assertEquals(OperationPhase.COMPLETED, end.phase)
        assertEquals(OperationPhase.RUNNING, events.single { it.stage == "configuration" }.phase)
        assertEquals("paused", snapshot.mode)
        assertEquals(destination, snapshot.run.destinationId)
        assertEquals("desktop-standalone", snapshot.run.nativeBinding?.destinationId)
        assertEquals(sdkIdeText(session, "sessionId"), snapshot.sessionId)
        assertTrue(replay.channel.nativeRuns.inputs(snapshot.run) is Result.Success)
        val released =
            sdkIdeJson
                .createObjectNode()
                .put("action", "detach")
                .put("state", "detached")
                .put("sessionId", snapshot.sessionId)
        replay.respond("debug.control", released)
        assertTrue(debugger.detach(snapshot.run) is Result.Success)
        assertEquals(snapshot.sessionId, sdkIdeText(replay.payload(4), "sessionId"))
    }

    @ParameterizedTest
    @ValueSource(strings = ["unavailable build", "unavailable review"])
    fun preservesTheNativeReasonBeforeStartingAnInteractiveCourseRun(reason: String) {
        val expected =
            if (reason == "unavailable build") {
                replay.fail("receipts.open", "RECEIPT_NOT_FOUND")
                "RECEIPT_NOT_FOUND"
            } else {
                replay.respond("receipts.open", record("archive"))
                replay.fail("run.plan", "RUN_PLAN_UNAVAILABLE")
                "RUN_PLAN_UNAVAILABLE"
            }

        assertFailure(launch(), OperationPhase.FAILED, expected)

        assertEquals(if (reason == "unavailable build") 1L else 2L, replay.requestCount())
    }

    private fun queuePlanAndAdmission() {
        replay.respond("receipts.open", record("archive"))
        replay.respond("run.plan", record("review"))
        replay.records("debug.launch", listOf(record("admission")), 0)
    }

    private fun assertFailure(
        events: List<OperationEvent<*>>,
        phase: OperationPhase,
        code: String,
    ) {
        val last = events.last()
        assertEquals(phase, last.phase)
        assertEquals(code, assertInstanceOf<Result.Failure>(last.terminal).diagnostics.single().code)
    }

    private fun launch(selected: DebugLaunchRequest = request): List<OperationEvent<DebugSnapshot>> =
        debugger.launch(selected).events().use { it.toList() }

    private fun grant(action: String): ActionGrant =
        ActionGrant(replay.target.workspace, action, true, replay.target.graphFingerprint, "Course standalone")

    private fun record(name: String): ObjectNode = fixture.required(name).deepCopy<ObjectNode>()
}
