package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.InstallReceipt
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.LaunchPlan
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
import org.junit.jupiter.api.Assertions.assertNull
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

@EnabledOnOs(OS.LINUX, OS.MAC)
class SdkRunEventsTest {
    @TempDir
    lateinit var root: Path

    private lateinit var replay: SdkRequestReplay
    private lateinit var records: List<ObjectNode>
    private lateinit var reviewed: SdkReviewedRun
    private lateinit var output: Path
    private lateinit var stderr: Path
    private lateinit var reference: SdkIdeOperation

    @BeforeEach
    fun loadTheRecordedCourseRunAndItsSavedFiles() {
        records = sdkObservationFixture("course-run-events.json").map { it as ObjectNode }
        val selection = sdkObservationFixture("course-run-plan.json")
        val admission = records.first().required("result").required("operation")
        val generation = sdkIdeText(admission, "hostGeneration")
        replay = SdkRequestReplay(root, "course", generation)
        val project = replay.scope.root
        val logs = Files.createDirectory(project.resolve("logs"))
        output = materialize("course-run.json", logs.resolve("course-run.json"))
        stderr = materialize("course-stderr.log", logs.resolve("stderr.log"))
        for (envelope in records) {
            val result = snapshot(envelope)
            val named = result.strings("logReferences")
            if (named.isNotEmpty()) result.putArray("logReferences").add(stderr.toUri().toString())
            for (record in result.items("receipts")) {
                (record as ObjectNode).put("uri", output.toUri().toString())
            }
        }
        val target = replay.target
        val nativeSelection = selection.required("selection")
        val launch = selection.required("launchReceipt")
        val destination = sdkDestination(selection.required("destination"))
        val archive =
            ArtefactRef(
                project.resolve("plan.jar").toUri(),
                sdkIdeText(launch, "format"),
                sdkIdeText(launch, "digest"),
                target,
                null,
                null,
                sdkIdeText(launch, "receiptId"),
            )
        val entry = sdkIdeText(nativeSelection, "entryId")
        val role = sdkIdeText(nativeSelection, "roleId")
        val grant = ActionGrant(target.workspace, "run", true, target.graphFingerprint, "Launch Course")
        val request =
            LaunchRequest(target, archive, destination.id, "jvm", entry, null, emptyList(), listOf(role), false, grant)
        val sdkReview =
            replay.requests.runReview(
                sdkIdeText(selection, "planId"),
                sdkIdeText(selection, "planRevision"),
                sdkIdeText(launch, "buildFingerprint"),
            )
        reviewed =
            SdkReviewedRun(
                replay.requests,
                replay.scope,
                LaunchPlan(request, destination, archive, emptyList()),
                sdkReview,
                entry,
                role,
            )
        reference = replay.requests.bindOperation(admission)
    }

    @AfterEach
    fun closeWorkspaceBinding() = replay.close()

    @Test
    fun retainsTheRoleThroughReadinessAndPublishesTheOriginalFilesOnCancellation() {
        val observation = observe(records, 130)
        val first = observation.roles.first()
        val ready = observation.roles.last()
        assertEquals(2, observation.roles.size)
        assertEquals(ready.processId, first.processId)
        assertNull(first.nativeBinding?.worldId)
        assertEquals("/Game/Course", ready.nativeBinding?.worldId)
        val published = observation.events.single { it.stage == "ready" }.snapshot
        assertEquals(listOf(stderr.toUri()), published?.liveLogs)
        assertTrue(checkNotNull(published).logs.isEmpty())
        val terminal = observation.events.last()
        assertEquals(OperationPhase.CANCELLED, terminal.phase)
        assertEquals(setOf(stderr.toUri(), output.toUri()), terminal.outputs.map { it.uri }.toSet())
        assertEquals("RUN_LAUNCH", (terminal.terminal as Result.Failure).diagnostics.single().code)
        assertEquals(reference.id, sdkIdeText(replay.payload(0).required("operation"), "operationId"))
    }

    @Test
    fun updatesTheTrackedRunAfterReadinessWithoutReplacingItsCompanionRole() {
        val roles = observe(records, 130).roles
        val started = roles.first()
        val ready = roles.last()
        val companion =
            ready.copy(
                role = "server",
                processId = "server-process",
                nativeBinding = ready.nativeBinding?.copy(roleId = "server"),
            )
        val companionPlan = reviewed.copy(role = companion.role)
        val tracked = SdkNativeRunTracker()
        tracked.record(started, reviewed)
        tracked.record(companion, companionPlan)
        assertEquals(reviewed, tracked.find(started))

        tracked.record(ready, reviewed)

        assertNull(tracked.find(started))
        assertEquals(reviewed, tracked.find(ready))
        assertEquals(companionPlan, tracked.find(companion))
        tracked.clear()
        assertNull(tracked.find(ready))
        assertNull(tracked.find(companion))
    }

    @Test
    fun allowsTheNativeProcessAndWorldToBecomeKnownAtTheReadyTransition() {
        val first = snapshot(records.first())
        first.remove("debugBinding")
        first.put("processRef", "1")
        val observation = observe(records, 130)
        assertEquals("1", observation.roles.first().processId)
        assertNull(observation.roles.first().nativeBinding)
        assertEquals(
            "/Game/Course",
            observation.roles
                .last()
                .nativeBinding
                ?.worldId,
        )
        assertEquals(OperationPhase.CANCELLED, observation.events.last().phase)
    }

    @Test
    fun keepsNativeReadinessWhenProgressOmitsItsSnapshotOrOptionalEvidence() {
        val first = snapshot(records.first())
        first.putNull("installation")
        val binding = first.required("debugBinding") as ObjectNode
        binding.putNull("worldId")
        val ready = snapshot(records[1])
        ready.putNull("installation")
        val progress = records[1].deepCopy().put("state", "waiting-for-native-readiness")
        progress.putNull("result")
        val sequence = records[1].required("sequence").longValue()
        progress.put("sequence", sequence)
        records[1].put("sequence", sequence + 1)

        val observed = observe(listOf(records.first(), progress) + records.drop(1), 130)

        assertNull(observed.events.single { it.stage == "waiting-for-native-readiness" }.snapshot)
        assertNull(
            observed.roles
                .first()
                .nativeBinding
                ?.worldId,
        )
        assertEquals(
            "/Game/Course",
            observed.roles
                .last()
                .nativeBinding
                ?.worldId,
        )
        assertEquals(OperationPhase.CANCELLED, observed.events.last().phase)
    }

    @Test
    fun retainsTheProvenBindingAndNativeDiagnosticWhenFinalEvidenceIsNull() {
        val terminal = records.last().putNull("result")
        snapshot(records[1]).putNull("debugBinding")
        val observed = observe(records.dropLast(1) + listOf(terminal), 130)

        val initial = observed.roles.first()
        assertEquals(initial, observed.roles.single())
        assertEquals(OperationPhase.CANCELLED, observed.events.last().phase)
        assertEquals("RUN_LAUNCH", (observed.events.last().terminal as Result.Failure).diagnostics.single().code)
    }

    @ParameterizedTest
    @ValueSource(strings = ["buildReceiptId", "inputDigest", "destinationId", "entryId", "roleId", "operationId"])
    fun refusesAResponseForAnotherLaunchSelection(field: String) {
        val event = snapshot(records.first())
        if (field == "operationId") {
            (event.required("operation") as ObjectNode).put(field, "different")
        } else {
            event.put(field, "different")
        }
        val observation = observe(records, 130)
        assertTrue(observation.roles.isEmpty())
        assertFailure(observation, "Sarga returned a run for a different launch selection.")
    }

    @ParameterizedTest
    @ValueSource(strings = ["runId", "processRef"])
    fun refusesNativeBindingEvidenceFromADifferentRunOrProcess(field: String) {
        val binding = snapshot(records.first()).required("debugBinding") as ObjectNode
        binding.put(field, "foreign")
        val observation = observe(records, 130)
        assertTrue(observation.roles.isEmpty())
        assertFailure(observation, "Sarga reported runtime binding evidence for a different run or process.")
    }

    @Test
    fun rejectsAnIdentityChangeAfterTheRoleIsReady() {
        val terminal = snapshot(records.last())
        terminal.put("processRef", "other")
        (terminal.required("debugBinding") as ObjectNode).put("processRef", "other")
        assertFailure(observe(records, 130), "Sarga changed the identity of the launched role.")
    }

    @ParameterizedTest
    @ValueSource(strings = ["operationId", "targetId", "dependencyReceiptIds", "digest"])
    fun refusesToPublishAnUnrelatedOrChangedRunOutput(field: String) {
        val receipt = snapshot(records.last()).items("receipts").single() as ObjectNode
        if (field == "dependencyReceiptIds") receipt.putArray(field).add("foreign") else receipt.put(field, "foreign")
        val intended =
            if (field == "digest") {
                "A run output no longer matches its SDK receipt."
            } else {
                "Sarga returned a receipt for a different run."
            }
        val observation = observe(records, 130)
        assertFailure(observation, intended)
        assertTrue(
            observation.events
                .last()
                .outputs
                .isEmpty(),
        )
    }

    @Test
    fun refusesToOpenAnOutputPathFromAnotherProject() {
        val sibling =
            Files.writeString(
                root.toRealPath().parent.resolve(root.fileName.toString() + "-foreign.log"),
                "foreign",
            )
        try {
            val event = snapshot(records[1])
            event.putArray("logReferences").add(sibling.toUri().toString())
            assertFailure(observe(records, 130), "The SDK run output is outside the selected Sarga project.")
        } finally {
            Files.deleteIfExists(sibling)
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["ok", "failed"])
    fun rejectsAnIncompleteTerminalOutcome(status: String) {
        val terminal = records.last().put("status", status)
        terminal.remove("result")
        terminal.putArray("diagnostics")
        val expected =
            if (status == "ok") {
                "Sarga ended without returning the launched role."
            } else {
                "Sarga ended the run without a diagnostic."
            }
        assertFailure(observe(listOf(terminal), if (status == "ok") 0 else 1), expected)
    }

    @Test
    fun keepsACompletedLaunchAndItsFinalSnapshot() {
        val terminal = records.last().put("status", "ok")
        terminal.putArray("diagnostics")
        val observed = observe(records, 0)
        val outcome = observed.events.last().terminal as Result.Success
        assertEquals(OperationPhase.COMPLETED, observed.events.last().phase)
        assertEquals(OperationPhase.COMPLETED, outcome.value.phase)
        assertEquals(observed.roles.last(), outcome.value.roles.single())
        assertEquals(
            output.toUri(),
            outcome.value.outputs
                .single()
                .uri,
        )
    }

    @Test
    fun keepsTheInlineInstallationBeforeAnyRoleExistsAndAcrossIdOnlyUpdates() {
        val installed = snapshot(records.first())
        installed.put("state", "installed").put("readiness", "pending")
        installed.remove("processRef")
        installed.remove("debugBinding")
        val evidence = installEvidence()
        installed.set<ObjectNode>("installation", evidence)
        records.first().put("state", "installed")
        snapshot(records[1]).put("installReceiptId", sdkIdeText(evidence, "receiptId"))
        snapshot(records.last()).putNull("installReceiptId")

        val observation = observe(records, 130)
        val checkpoint = checkNotNull(observation.events.single { it.stage == "installed" }.snapshot)
        val receipt = checkNotNull(checkpoint.installation)
        assertTrue(checkpoint.roles.isEmpty())
        assertEquals("pending", checkpoint.readiness)
        assertEquals(reviewed.plan.resolvedBuild?.receiptId, receipt.buildReceiptId)
        assertEquals("dev.aurora.course", receipt.applicationId)
        assertEquals("course-test-device", receipt.nativeDeviceId)
        assertEquals(receipt.receiptId, checkpoint.installReceiptId)
        assertEquals(
            receipt,
            observation.events
                .single { it.stage == "ready" }
                .snapshot
                ?.installation,
        )
        assertEquals(
            receipt,
            observation.events
                .last { it.snapshot != null }
                .snapshot
                ?.installation,
        )
        assertEquals(1, observation.roles.size)
    }

    @Test
    fun retainsTheInstallerReceiptWhenTheLaunchReportsTheIdAndLaterRepeatsItsEvidence() {
        val evidence = installEvidence()
        evidence.remove("applicationId")
        evidence.putNull("nativeDeviceId")
        val pinned = SdkRunInstallation(reviewed).decode(evidence)
        snapshot(records.first()).put("installReceiptId", pinned.receiptId)
        snapshot(records[1]).set<ObjectNode>("installation", evidence)
        snapshot(records.last()).remove("installation")
        val observation = observe(records, 130, pinned)
        assertEquals(2, observation.roles.size)
        val snapshots = observation.events.mapNotNull { it.snapshot }
        assertTrue(snapshots.isNotEmpty())
        assertTrue(snapshots.all { it.installation == pinned && it.installReceiptId == pinned.receiptId })
        assertNull(pinned.applicationId)
        assertNull(pinned.nativeDeviceId)
    }

    @ParameterizedTest
    @CsvSource(
        "foreign id,Sarga changed the install receipt of the launched role.",
        "conflicting id,Sarga changed the installed build or native device during launch.",
        "changed device,Sarga changed the installed build or native device during launch.",
        "blank id,Sarga did not return installReceiptId.",
        "number id,Sarga did not return installReceiptId.",
        "number device,Sarga did not return nativeDeviceId.",
        "blank application,Sarga did not return applicationId.",
    )
    fun rejectsMalformedOrSwappedInstallationEvidenceBeforePublishingAReadyRole(
        scenario: String,
        message: String,
    ) {
        val evidence = installEvidence()
        val initial = snapshot(records.first())
        val ready = snapshot(records[1])
        val receiptId = sdkIdeText(evidence, "receiptId")
        initial.set<ObjectNode>("installation", evidence)
        val second = evidence.deepCopy()
        when (scenario) {
            "foreign id" -> {
                ready.put("installReceiptId", "another-install")
            }

            "conflicting id" -> {
                ready.put("installReceiptId", receiptId)
                second.put("receiptId", "another-install")
            }

            "changed device" -> {
                second.put("nativeDeviceId", "another-device")
            }

            "blank id" -> {
                ready.put("installReceiptId", " ")
            }

            "number id" -> {
                ready.put("installReceiptId", 42)
            }

            "number device" -> {
                second.put("nativeDeviceId", 42)
            }

            else -> {
                second.put("applicationId", " ")
            }
        }
        ready.set<ObjectNode>("installation", second)
        val observed = observe(records, 130)
        assertFailure(observed, message)
        assertEquals(1, observed.roles.size)
        assertNull(
            observed.roles
                .single()
                .nativeBinding
                ?.worldId,
        )
    }

    @ParameterizedTest
    @ValueSource(strings = ["buildReceiptId", "inputDigest", "destinationId", "entryId", "roleId"])
    fun refusesAnInlineInstallationForADifferentSelection(field: String) {
        val receipt = installEvidence().put(field, "different")
        snapshot(records.first()).set<ObjectNode>("installation", receipt)
        val observed = observe(records, 130)
        assertTrue(observed.roles.isEmpty())
        assertFailure(observed, "Sarga installed a different build, entry, role or destination.")
    }

    @Test
    fun doesNotRegisterEitherARoleOrAReceiptFromAnInvalidFirstSnapshot() {
        val first = snapshot(records.first())
        val outputReceipt = snapshot(records.last()).items("receipts").single().deepCopy<ObjectNode>()
        val invalid = outputReceipt.deepCopy().put("digest", "0".repeat(64))
        first.putArray("receipts").add(outputReceipt).add(invalid)
        val observation = observe(records, 130)
        assertFailure(observation, "A run output no longer matches its SDK receipt.")
        assertTrue(observation.roles.isEmpty())
        assertTrue(observation.events.all { it.outputs.isEmpty() })
    }

    @Test
    fun preservesTheNativeFailureAndVerifiedOutputFromAFailedRun() {
        records.last().put("status", "failed")
        val observed = observe(records, 1)
        val terminal = observed.events.last()
        assertEquals(OperationPhase.FAILED, terminal.phase)
        assertEquals("RUN_LAUNCH", (terminal.terminal as Result.Failure).diagnostics.single().code)
        assertEquals(setOf(stderr.toUri(), output.toUri()), terminal.outputs.map { it.uri }.toSet())
    }

    @Test
    fun preparesTheReviewedInstallAndPreservesTheAdmissionUsedToObserveIt() {
        val evidence = installEvidence()
        val admission = records.first().required("result").required("operation")
        val acknowledgement =
            sdkIdeJson
                .createObjectNode()
                .put("status", "accepted")
                .put("operationId", reference.id)
                .set<ObjectNode>("result", admission)
        val event = records.first().deepCopy().put("state", "installing")
        event.putNull("result")
        val completed = records.last().deepCopy().put("status", "ok")
        completed.set<ObjectNode>("result", evidence)
        completed.putArray("diagnostics")
        replay.records("run.install", listOf(acknowledgement), 0)
        replay.records("operation.observe", listOf(event, completed), 0)

        val review =
            mapOf(
                "planId" to reviewed.review.planId,
                "planRevision" to reviewed.review.planRevision,
                "authorizationRef" to "observed-install-review",
            )
        val requiresInstall = reviewed.copy(plan = reviewed.plan.copy(installRequired = true))
        val operation =
            SdkOperation<RunSession>("run") {
                when (val installer = SdkRunInstallation(requiresInstall).prepare(review, this)) {
                    is Result.Failure -> {
                        installer
                    }

                    is Result.Success -> {
                        Result.success(
                            RunSession(
                                id,
                                reviewed.plan,
                                emptyList(),
                                OperationPhase.COMPLETED,
                                emptyList(),
                                installation = checkNotNull(installer.value),
                            ),
                        )
                    }
                }
            }
        val events = operation.events().use { it.toList() }
        val checkpoint = checkNotNull(events.single { it.stage == "installed" }.snapshot)
        val final = (events.last().terminal as Result.Success).value
        assertEquals(final.installation, checkpoint.installation)
        assertEquals(sdkIdeText(evidence, "receiptId"), checkpoint.installReceiptId)
        assertTrue(checkpoint.roles.isEmpty())
        assertEquals(OperationPhase.RUNNING, events.single { it.stage == "install" }.phase)
        assertEquals(sdkIdeJson.valueToTree<JsonNode>(review), replay.payload(0).required("review"))
        assertEquals(admission, replay.payload(1).required("operation"))
    }

    @Test
    fun preservesTheSdkInstallerRejectionBeforePublishingAnyInstalledRole() {
        val rejected = sdkIdeJson.createObjectNode().put("status", "rejected")
        rejected
            .putArray("diagnostics")
            .addObject()
            .put("code", "INSTALL_UNAVAILABLE")
            .put("message", "The reviewed launch recipe handles installation as part of running the archive.")
        replay.records("run.install", listOf(rejected), 2)
        val requiresInstall = reviewed.copy(plan = reviewed.plan.copy(installRequired = true))
        val operation =
            SdkOperation<RunSession>("run") {
                val result =
                    SdkRunInstallation(requiresInstall).prepare(
                        mapOf("planId" to reviewed.review.planId),
                        this,
                    )
                when (result) {
                    is Result.Failure -> result
                    is Result.Success -> error("The SDK disallowed separate installation for this Course recipe.")
                }
            }
        val events = operation.events().use { it.toList() }
        assertEquals("INSTALL_UNAVAILABLE", (events.last().terminal as Result.Failure).diagnostics.single().code)
        assertTrue(events.none { it.stage == "installed" })
        assertEquals(1L, replay.requestCount())
    }

    @Test
    fun keepsTheNativeInstallerFailureWhenAnAdmittedInstallEndsWithoutAReceipt() {
        val admission = records.first().required("result").required("operation")
        val acknowledgement =
            sdkIdeJson
                .createObjectNode()
                .put("status", "accepted")
                .put("operationId", reference.id)
                .set<ObjectNode>("result", admission)
        val finished =
            records
                .last()
                .deepCopy()
                .put("status", "failed")
                .putNull("result")
        finished
            .putArray("diagnostics")
            .addObject()
            .put("code", "INSTALL_DESTINATION_DISCONNECTED")
            .put("message", "The reviewed device disconnected during installation.")
        replay.records("run.install", listOf(acknowledgement), 0)
        replay.records("operation.observe", listOf(finished), sdkIdeFailureExit("failed"))
        val selection = reviewed.copy(plan = reviewed.plan.copy(installRequired = true))

        val install =
            SdkOperation<RunSession>("run") {
                when (
                    val result =
                        SdkRunInstallation(
                            selection,
                        ).prepare(mapOf("planId" to reviewed.review.planId), this)
                ) {
                    is Result.Failure -> result
                    is Result.Success -> error("The disconnected destination returned a successful install.")
                }
            }
        val events = install.events().use { it.toList() }

        assertEquals(
            "INSTALL_DESTINATION_DISCONNECTED",
            (events.last().terminal as Result.Failure).diagnostics.single().code,
        )
        assertTrue(events.none { it.stage == "installed" })
        assertEquals(admission, replay.payload(1).required("operation"))
    }

    @Test
    fun refusesASuccessfulCompletionThatNeverLaunchedAnInstalledRole() {
        val terminal = records.last().put("status", "ok")
        terminal.putArray("diagnostics")
        val installed = snapshot(terminal)
        installed.put("state", "installed").put("readiness", "pending")
        installed.set<ObjectNode>("installation", installEvidence())

        val observed = observe(listOf(terminal), 0)

        assertFailure(observed, "Sarga ended without returning the launched role.")
        assertTrue(observed.roles.isEmpty())
    }

    @ParameterizedTest
    @ValueSource(strings = ["changed process", "changed world", "changed run", "replacement native binding"])
    fun refusesToReplaceAStableCourseIdentityAtTheReadinessBoundary(reason: String) {
        val started = snapshot(records.first())
        val pinned = started.required("debugBinding") as ObjectNode
        val ready = snapshot(records[1])
        val presented = ready.required("debugBinding") as ObjectNode
        when (reason) {
            "changed process" -> {
                ready.put("processRef", "42424")
                presented.put("processRef", "42424")
            }

            "changed world" -> {
                pinned.put("worldId", "/Game/AnotherCourse")
            }

            "changed run" -> {
                ready.put("runId", "another-run")
                presented.put("runId", "another-run")
            }

            else -> {
                started.remove("debugBinding")
                ready.put("runId", "another-run")
                presented.put("runId", "another-run")
            }
        }

        val observed = observe(records, 130)

        assertFailure(observed, "Sarga changed the identity of the launched role.")
        assertEquals(sdkIdeText(started, "runId"), observed.roles.single().nativeRunId)
    }

    private fun installEvidence(): ObjectNode {
        val saved = checkNotNull(reviewed.plan.resolvedBuild)
        return sdkIdeJson
            .createObjectNode()
            .put("receiptId", "${saved.receiptId}.install")
            .put("buildReceiptId", saved.receiptId)
            .put("inputDigest", saved.identity)
            .put("destinationId", reviewed.plan.destination.id)
            .put("entryId", reviewed.entry)
            .put("roleId", reviewed.role)
            .put("applicationId", "dev.aurora.course")
            .put("nativeDeviceId", "course-test-device")
    }

    private fun observe(
        responses: List<ObjectNode>,
        exit: Int,
        installed: InstallReceipt? = null,
    ): Observation {
        replay.records("operation.observe", responses, exit)
        val roles = mutableListOf<RunRef>()
        val operation =
            SdkOperation<RunSession>("run") {
                SdkRunEvents(replay.channel, reviewed, reference, this, installed).observe { roles += it }
            }
        return Observation(operation.events().use { it.toList() }, roles)
    }

    private fun assertFailure(
        observed: Observation,
        message: String,
    ) {
        val terminal = observed.events.last()
        val failure = terminal.terminal as Result.Failure
        assertEquals(OperationPhase.FAILED, terminal.phase)
        assertEquals(message, failure.diagnostics.single().message)
    }

    private fun snapshot(response: JsonNode): ObjectNode = response.required("result") as ObjectNode

    private fun materialize(
        name: String,
        path: Path,
    ): Path =
        checkNotNull(javaClass.getResourceAsStream("/sdk-observation-replies/$name"))
            .use { Files.copy(it, path) }
            .let { path }

    private data class Observation(
        val events: List<OperationEvent<RunSession>>,
        val roles: List<RunRef>,
    )
}
