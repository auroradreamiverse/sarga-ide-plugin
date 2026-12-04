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
        val project = replay.scope.root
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
        strings = ["relative", "outside", "other filename", "unknown status", "published without provider receipt"],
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

            else -> {
                receipt.remove("providerReceiptId")
            }
        }
        val error = assertThrows(IllegalArgumentException::class.java) { recorded() }
        val expected =
            when (dimension) {
                "relative" -> "Sarga returned a relative delivery receipt URI."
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

    private fun recorded(): DeliveryReceipt = submission.decode(plan, "ide-${plan.approvalFingerprint}", receipt)
}
