package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DeliveryPlan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DeliveryReceipt
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DeliveryRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import com.fasterxml.jackson.databind.node.ObjectNode
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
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
class SdkDeliverySubmissionTest {
    @TempDir
    lateinit var root: Path

    private lateinit var replay: SdkRequestReplay
    private lateinit var submission: SdkDeliverySubmission
    private lateinit var plan: DeliveryPlan
    private lateinit var receipt: ObjectNode

    @BeforeEach
    fun loadTheReviewedCourseExportAndItsReceipt() {
        replay = SdkRequestReplay(root, "course")
        submission = SdkDeliverySubmission(replay.channel)
        replay.announceSession("recorded-sdk-host")
        val project = replay.scope.root
        Files.writeString(project.resolve("sarga.project.json"), """{"targets":[{"id":":course"}]}""")
        val savedPlan =
            checkNotNull(javaClass.getResourceAsStream("/sdk-runtime-replies/course-delivery-plan.json"))
                .use { sdkIdeJson.readTree(it) as ObjectNode }
        receipt = sdkObservationFixture("course-delivery-status.json") as ObjectNode
        val export = project.resolve("export")
        val channel = savedPlan.required("channel") as ObjectNode
        channel.put("destination", export.toUri().toASCIIString())
        receipt.put("destination", export.resolve(sdkIdeText(receipt, "receiptId")).toUri().toASCIIString())
        val packageRow = savedPlan.items("packages").single()
        val target = replay.target
        val build =
            ArtefactRef(
                project.resolve("plan.jar").toUri(),
                sdkIdeText(packageRow, "format"),
                sdkIdeText(packageRow, "digest"),
                target,
                null,
                null,
                sdkIdeText(packageRow, "receiptId"),
            )
        val request = DeliveryRequest(target, "course-local", listOf(build), "export")
        val planning = SdkDeliveryPlanning(replay.channel)
        val decodedChannel = planning.decodeChannel(replay.scope, target, channel)
        plan =
            planning
                .decodePlan(replay.scope, request, decodedChannel, "export", "jvm", savedPlan)
                .copy(approvalFingerprint = "course-approval")
        receipt.put("idempotencyKey", "ide-${plan.approvalFingerprint}")
    }

    @AfterEach
    fun closeWorkspaceBinding() = replay.close()

    @Test
    fun retainsTheOriginalLocalPublicationAndReviewedPackage() {
        val status = recorded()
        val native = checkNotNull(status.native)
        assertEquals("published", status.status)
        assertEquals(plan, status.plan)
        assertEquals(plan.request.outputs, status.evidence)
        assertEquals(sdkIdeText(receipt, "receiptId"), native.id)
        assertEquals(sdkIdeText(receipt, "providerReceiptId"), native.providerReceiptId)
        assertEquals("ide-course-approval", native.idempotencyKey)
        assertEquals(plan.channel.destination, Path.of(checkNotNull(native.destination)).parent.toUri())
        assertTrue(Files.notExists(Path.of(checkNotNull(native.destination))))
    }

    @Test
    fun retainsAnAcknowledgedRemoteDeliveryWithoutALocalExportPath() {
        val remote = plan.copy(channel = plan.channel.copy(kind = "steam", destination = null))
        val status = receipt.deepCopy().put("providerId", "steam").put("status", "submitted")
        status.remove(listOf("destination", "providerReceiptId"))
        val key = sdkIdeText(receipt, "idempotencyKey")

        val accepted = submission.decode(remote, key, status)
        assertEquals("submitted", accepted.status)
        assertEquals(plan.request.outputs, accepted.evidence)
        val native = checkNotNull(accepted.native)
        assertNull(native.destination)
        assertNull(native.providerReceiptId)
        assertEquals(key, native.idempotencyKey)
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "idempotencyKey",
            "providerId",
            "planId",
            "planRevision",
            "digest",
            "format",
            "receiptId",
            "package order",
        ],
    )
    fun refusesAReceiptThatDiffersFromTheApprovedReview(dimension: String) {
        when (dimension) {
            "digest", "format", "receiptId" -> {
                (
                    receipt
                        .items(
                            "packages",
                        ).single() as ObjectNode
                ).put(dimension, "wrong")
            }

            "package order" -> {
                receipt.putArray("packages")
            }

            else -> {
                receipt.put(dimension, "wrong")
            }
        }
        val error = assertThrows(IllegalArgumentException::class.java) { recorded() }
        assertEquals("Sarga returned a receipt for a different delivery review.", error.message)
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "relative", "outside", "other filename", "unknown status", "published without provider receipt",
            "number destination", "blank provider receipt", "number provider receipt",
        ],
    )
    fun refusesUnattributableLocalOutputOrStatus(dimension: String) {
        when (dimension) {
            "relative" -> {
                receipt.put("destination", "export/result")
            }

            "outside" -> {
                receipt.put("destination", root.resolve("other").toUri().toASCIIString())
            }

            "other filename" -> {
                receipt.put(
                    "destination",
                    Path
                        .of(checkNotNull(plan.channel.destination))
                        .resolve("other")
                        .toUri()
                        .toASCIIString(),
                )
            }

            "unknown status" -> {
                receipt.put("status", "sent")
            }

            "number destination" -> {
                receipt.put("destination", 42)
            }

            "blank provider receipt" -> {
                receipt.put("providerReceiptId", " ")
            }

            "number provider receipt" -> {
                receipt.put("providerReceiptId", 42)
            }

            else -> {
                receipt.remove("providerReceiptId")
            }
        }
        val error = assertThrows(IllegalArgumentException::class.java) { recorded() }
        val expected =
            when (dimension) {
                "relative" -> "Sarga returned a relative delivery receipt URI."
                "number destination" -> "Sarga did not return destination."
                "outside", "other filename" -> "Sarga returned a local receipt outside the approved export directory."
                else -> "Sarga returned an invalid delivery status."
            }
        assertEquals(expected, error.message)
    }

    @ParameterizedTest
    @ValueSource(strings = ["prepared", "submitted", "underReview", "accepted", "rejected", "cancelled", "unknown"])
    fun preservesTheExactReportedStatusBeforePublication(state: String) {
        receipt.put("status", state)
        receipt.remove("providerReceiptId")
        val pending = recorded()
        assertEquals(state, pending.status)
        assertNull(pending.native?.providerReceiptId)
        assertEquals(plan.request.outputs, pending.evidence)
    }

    @Test
    fun refusesAReceiptWithoutTheOriginalReviewOrWorkspace() {
        val current = recorded()
        val withoutPlan = current.copy(plan = plan.copy(native = null))
        val pin = checkNotNull(current.native)
        for (invalid in listOf(
            current.copy(native = null),
            withoutPlan,
            current.copy(native = pin.copy(id = " ")),
            current.copy(native = pin.copy(idempotencyKey = "other")),
        )) {
            assertEquals("delivery.receipt", (submission.status(invalid) as Result.Failure).diagnostics.single().code)
        }
        val workspace =
            plan.request.target.workspace
                .copy(root = root.resolve("other-project").toUri())
        val wrongTarget = plan.request.target.copy(workspace = workspace)
        val other = current.copy(plan = plan.copy(request = plan.request.copy(target = wrongTarget)))
        assertEquals("delivery.target", (submission.status(other) as Result.Failure).diagnostics.single().code)
    }

    @Test
    fun refusesUnapprovedSubmissionBeforeStartingTheSdk() {
        val grant =
            ActionGrant(
                replay.target.workspace,
                "delivery.submit",
                false,
                plan.approvalFingerprint,
                "Review Course export",
            )
        val run = submission.submit(plan, grant)
        val terminal = run.events().use { it.toList().last() }
        assertEquals(OperationPhase.FAILED, terminal.phase)
        assertEquals("delivery.unapproved", (terminal.terminal as Result.Failure).diagnostics.single().code)
        assertEquals(0L, replay.requestCount())
    }

    @ParameterizedTest
    @ValueSource(strings = ["provider rejection", "unrelated receipt", "changed packages"])
    fun retainsVerifiedPublicationWhenReconciliationCannotConfirmIt(scenario: String) {
        queueSubmission("ok", receipt)
        if (scenario == "provider rejection") {
            replay.fail("delivery.status", "DELIVERY_STALE")
        } else {
            // The real SDK does not allow deliberately returning a different review from the same status lookup.
            val invalid = receipt.deepCopy()
            if (scenario == "unrelated receipt") {
                val id = "delivery.unrelated"
                invalid.put("receiptId", id)
                invalid.put(
                    "destination",
                    Path
                        .of(checkNotNull(plan.channel.destination))
                        .resolve(id)
                        .toUri()
                        .toString(),
                )
            } else {
                invalid.putArray("packages")
            }
            replay.respond("delivery.status", invalid)
        }
        val run = submission.submit(plan, approved())
        val terminal = run.events().use { it.toList().last() }
        val confirmed = (terminal.terminal as Result.Success).value
        assertEquals(OperationPhase.COMPLETED, terminal.phase)
        assertEquals(recorded().native, confirmed.native)
        assertEquals(plan.request.outputs, confirmed.evidence)
        val code = if (scenario == "provider rejection") "DELIVERY_STALE" else "sdk.delivery"
        assertEquals(code, confirmed.diagnostics.single().code)
        assertEquals(plan.fingerprint, sdkIdeText(replay.payload(0).required("review"), "planRevision"))
        assertEquals(recorded().native?.id, sdkIdeText(replay.payload(2), "receiptId"))
        assertEquals(recorded().native?.idempotencyKey, sdkIdeText(replay.payload(2), "idempotencyKey"))
    }

    @ParameterizedTest
    @CsvSource("published,COMPLETED", "rejected,FAILED", "cancelled,CANCELLED", "unknown,FAILED")
    fun usesTheAuthoritativeProviderStatusForTheExactAcknowledgedLocalReceipt(
        state: String,
        expected: OperationPhase,
    ) {
        val acknowledgement = receipt.deepCopy().put("status", "submitted")
        acknowledgement.remove("providerReceiptId")
        queueSubmission("ok", acknowledgement)
        val reconciled = receipt.deepCopy().put("status", state)
        replay.respond("delivery.status", reconciled)

        val terminal = submission.submit(plan, approved()).events().use { it.toList().last() }
        val confirmed = (terminal.terminal as Result.Success).value

        assertEquals(expected, terminal.phase)
        assertEquals(state, confirmed.status)
        assertEquals(recorded().native, confirmed.native)
        assertEquals(plan.request.outputs, confirmed.evidence)
        assertEquals(recorded().native?.id, sdkIdeText(replay.payload(2), "receiptId"))
        assertEquals(3L, replay.requestCount())
    }

    @ParameterizedTest
    @ValueSource(strings = ["provider cancellation", "bare cancellation", "successful response without receipt"])
    fun preservesTheTerminalMeaningOfANullReceipt(scenario: String) {
        val cancelled = scenario != "successful response without receipt"
        queueSubmission(if (cancelled) "cancelled" else "ok", null, scenario == "provider cancellation")
        val terminal = submission.submit(plan, approved()).events().use { it.toList().last() }
        assertEquals(if (cancelled) OperationPhase.CANCELLED else OperationPhase.FAILED, terminal.phase)
        val code =
            when (scenario) {
                "provider cancellation" -> "DELIVERY_CANCELLED"
                "bare cancellation" -> "sdk.cancelled"
                else -> "delivery.receipt"
            }
        assertEquals(code, (terminal.terminal as Result.Failure).diagnostics.single().code)
        assertEquals(2L, replay.requestCount())
    }

    @Test
    fun keepsAnExpiredProviderReviewFromStartingPublication() {
        replay.fail("delivery.submit", "DELIVERY_PLAN_STALE")

        val end = submission.submit(plan, approved()).events().use { it.toList().last() }

        assertEquals(OperationPhase.FAILED, end.phase)
        assertEquals("DELIVERY_PLAN_STALE", (end.terminal as Result.Failure).diagnostics.single().code)
        assertEquals(emptyList<ArtefactRef>(), end.outputs)
        assertEquals(1L, replay.requestCount())
        assertEquals("ide-course-approval", sdkIdeText(replay.payload(0), "idempotencyKey"))
    }

    @Test
    fun requiresTheSavedDeliveryProjectToStillBeAvailableBeforeReadingProviderStatus() {
        val retained = recorded()
        Files.delete(replay.scope.root.resolve("sarga.project.json"))

        val result = submission.status(retained) as Result.Failure

        assertEquals("sdk.unsupported", result.diagnostics.single().code)
        assertEquals(0L, replay.requestCount())
    }

    @Test
    fun preservesLocalPublicationProgressBeforeReconfirmingTheSavedReceipt() {
        queueSubmission("ok", receipt, progressStage = "copy-outputs")
        replay.respond("delivery.status", receipt)

        val events = submission.submit(plan, approved()).events().use { it.toList() }

        val copied = events.single { it.stage == "copy-outputs" }
        assertEquals(OperationPhase.RUNNING, copied.phase)
        assertEquals("DELIVERY_COPYING", copied.diagnostics.single().code)
        assertTrue(copied.outputs.isEmpty())
        val confirmed = (events.last().terminal as Result.Success).value
        assertEquals(recorded(), confirmed)
        assertEquals(confirmed.native?.id, sdkIdeText(replay.payload(2), "receiptId"))
    }

    @Test
    fun refusesSubmissionIfTheCourseProjectDisappearsAfterReview() {
        Files.delete(replay.scope.root.resolve("sarga.project.json"))

        val terminal = submission.submit(plan, approved()).events().use { it.toList().last() }

        assertEquals(OperationPhase.FAILED, terminal.phase)
        assertEquals("sdk.unsupported", (terminal.terminal as Result.Failure).diagnostics.single().code)
        assertEquals(0L, replay.requestCount())
    }

    private fun approved() =
        ActionGrant(replay.target.workspace, "delivery.submit", true, plan.approvalFingerprint, "Review Course export")

    private fun queueSubmission(
        status: String,
        result: ObjectNode?,
        nativeDiagnostic: Boolean = false,
        progressStage: String? = null,
    ) {
        val operation = "course-delivery-operation"
        val accepted = sdkIdeJson.createObjectNode().put("status", "accepted").put("operationId", operation)
        accepted
            .putObject("result")
            .put("operationId", operation)
            .put("hostGeneration", "recorded-sdk-host")
            .put("admittedRevision", "recorded-delivery-revision")
        replay.records("delivery.submit", listOf(accepted), 0)
        val terminal =
            sdkIdeJson
                .createObjectNode()
                .put(
                    "status",
                    status,
                ).put("type", "terminal")
                .put("operationId", operation)
        terminal.set<ObjectNode>("result", result)
        if (nativeDiagnostic) {
            terminal
                .putArray("diagnostics")
                .addObject()
                .put("code", "DELIVERY_CANCELLED")
                .put("message", "The SDK stopped the local export before publishing it.")
        }
        val events =
            listOfNotNull(
                progressStage?.let { stage ->
                    val event =
                        sdkIdeJson
                            .createObjectNode()
                            .put("type", "event")
                            .put("operationId", operation)
                            .put("sequence", 1)
                            .put("stageId", stage)
                    event
                        .putArray("diagnostics")
                        .addObject()
                        .put("code", "DELIVERY_COPYING")
                        .put("message", "Copying the selected Course archive.")
                    event
                },
                terminal,
            )
        replay.records("operation.observe", events, if (status == "ok") 0 else sdkIdeFailureExit(status))
    }

    private fun recorded(): DeliveryReceipt = submission.decode(plan, "ide-${plan.approvalFingerprint}", receipt)
}
