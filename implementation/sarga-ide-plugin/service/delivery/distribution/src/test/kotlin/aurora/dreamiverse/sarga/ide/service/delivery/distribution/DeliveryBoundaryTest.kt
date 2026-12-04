package aurora.dreamiverse.sarga.ide.service.delivery.distribution

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CapabilitySet
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DeliveryChannel
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DeliveryPackage
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DeliveryPlan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DeliveryReceipt
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DeliveryRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.NativeDeliveryPlan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.NativeDeliveryReceipt
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationEvent
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkDeliveryAccess
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.net.URI
import java.util.stream.Stream

class DeliveryBoundaryTest {
    private val id = "release-1"
    private val workspace = WorkspaceRef("course", URI.create("file:///course"), 1)
    private val target = TargetRef(workspace, ":native-game", "release", "sarga", "graph", SourceDialect.KOTLIN)
    private val packageLocation = URI.create("file:///course/build/course-linux.zip")
    private val output = ArtefactRef(packageLocation, "zip", "package-digest", target, "compile", null, "package-1")
    private val destination = URI.create("file:///course/exports/")
    private val channel =
        DeliveryChannel(
            "local-export",
            "local",
            "Local export",
            target,
            CapabilitySet(setOf("review", "submit"), emptyMap(), "listed"),
            setOf("zip"),
            destination,
        )
    private val request = DeliveryRequest(target, channel.id, listOf(output), "export")
    private val preflight = DeliveryPreflight()
    private val plan = review("plan-1")
    private val grant = ActionGrant(workspace, "delivery.submit", true, plan.approvalFingerprint, "selected")
    private val evidence =
        ArtefactRef(URI.create("file:///course/exports/export.json"), "json", "export-digest", target, id, null)
    private val receipt =
        DeliveryReceipt(
            plan,
            "published",
            evidence,
            listOf(output, evidence),
            emptyList(),
            NativeDeliveryReceipt("journal-1", "same-export", "local-1", destination),
        )

    @Test
    fun refusesDuplicateReservedAndUnscopedChannelsAndPreservesProviderDiagnostics() {
        val unsupported = deliveryFailure("sdk.unsupported", "The installed SDK has no delivery catalogue.")
        val unavailable = deliveryFailure("DELIVERY_PROVIDER_UNAVAILABLE", "The selected provider is unavailable.")
        val local = value(DistributionService(BoundaryReplies(channels = unsupported)).channels(target)).single()
        assertEquals("local-package-review", local.id)
        assertEquals(setOf("review"), local.capabilities.available)
        assertEquals(unavailable, DistributionService(BoundaryReplies(channels = unavailable)).channels(target))
        val empty = Result.Failure(emptyList())
        assertEquals(empty, DistributionService(BoundaryReplies(channels = empty)).channels(target))
        val invalids =
            listOf(
                listOf(channel, channel),
                listOf(local),
                listOf(channel.copy(target = target.copy(target = "preview"))),
            )
        for (invalid in invalids) {
            val service = DistributionService(BoundaryReplies(channels = Result.Success(invalid)))
            assertEquals("delivery.channel-scope", code(service.channels(target)))
        }
        val valid = DistributionService(BoundaryReplies(channels = Result.Success(listOf(channel))))
        assertEquals(listOf(channel, local), value(valid.channels(target)))
    }

    @Test
    fun rechecksTheExactApprovedPlanBeforeAnyProviderSubmission() {
        val denied = deliveryFailure("DELIVERY_PROVIDER_UNAVAILABLE", "Provider became unavailable during review.")
        val providerUnavailable = DistributionService(BoundaryReplies(plan = denied))
        assertEquals("delivery.selection", code(providerUnavailable.prepare(request.copy(channelId = ""))))
        val remote =
            request.copy(
                channelId = "local-package-review",
                outputs = listOf(output.copy(uri = URI.create("https://example.invalid/course.zip"))),
            )
        assertEquals("delivery.package-location", code(providerUnavailable.prepare(remote)))
        assertRejected(providerUnavailable.submit(plan, grant), "DELIVERY_PROVIDER_UNAVAILABLE")
        val changed = DistributionService(BoundaryReplies(plan = Result.Success(review("plan-2"))))
        assertRejected(changed.submit(plan, grant), "delivery.plan-changed")
    }

    @Test
    fun refusesStatusWithoutTheExactRetainedPlanAndNativeReceipt() {
        val unavailable =
            deliveryFailure("DELIVERY_RECEIPT_UNAVAILABLE", "Provider could not read the delivery receipt.")
        val service = DistributionService(BoundaryReplies(receipt = unavailable))
        assertEquals(unavailable, service.status(receipt))
        assertEquals("delivery.receipt", code(service.status(receipt.copy(native = null))))
        assertEquals(
            "delivery.receipt",
            code(service.status(receipt.copy(plan = plan.copy(approvalFingerprint = "earlier")))),
        )
        val withoutNative = value(preflight.review(request, plan.copy(native = null)))
        assertEquals("delivery.receipt", code(service.status(receipt.copy(plan = withoutNative))))
        assertEquals("delivery.plan-mismatch", code(service.status(receipt.copy(plan = plan.copy(fingerprint = "")))))
        val different =
            DistributionService(BoundaryReplies(receipt = Result.Success(receipt.copy(plan = review("other")))))
        assertEquals("delivery.plan-mismatch", code(different.status(receipt)))
    }

    @Test
    fun rejectsForeignReceiptEvidenceAndNonmonotonicProviderEvents() {
        val inFlight =
            OperationEvent(
                id,
                0,
                "delivery.submit",
                OperationPhase.RUNNING,
                80,
                listOf(output),
                emptyList(),
                null,
                receipt,
            )
        val end =
            inFlight.copy(
                sequence = 1,
                phase = OperationPhase.COMPLETED,
                terminal = Result.Success(receipt),
                snapshot = null,
            )
        val invalids =
            listOf(
                inFlight.copy(operationId = "earlier"),
                inFlight.copy(sequence = -1),
                inFlight.copy(outputs = listOf(evidence.copy(uri = URI.create("relative.json")))),
                inFlight.copy(outputs = listOf(evidence.copy(target = target.copy(target = "preview")))),
                inFlight.copy(outputs = listOf(evidence.copy(producer = "earlier"))),
                inFlight.copy(snapshot = receipt.copy(plan = review("elsewhere"))),
                inFlight.copy(snapshot = receipt.copy(receipt = evidence.copy(producer = "earlier"))),
                inFlight.copy(snapshot = receipt.copy(evidence = listOf(evidence.copy(producer = "earlier")))),
            )
        for (event in invalids) {
            val stream = DeliveryOperation(RecordedEvents(event, end), plan, preflight)
            val (rejected, terminal) = stream.events().use { it.toList() }
            assertEquals(id, rejected.operationId)
            assertEquals(OperationPhase.FAILED, rejected.phase)
            assertNull(rejected.snapshot)
            assertNull(rejected.terminal)
            assertTrue(rejected.outputs.isEmpty() && terminal.outputs.isEmpty())
            assertEquals("delivery.receipt-mismatch", code(checkNotNull(terminal.terminal)))
        }
        val noPrimary = inFlight.copy(snapshot = receipt.copy(receipt = null), outputs = listOf(evidence))
        val native = RecordedEvents(noPrimary, end)
        val stream = DeliveryOperation(native, plan, preflight)
        assertEquals(listOf(noPrimary, end), stream.events().use { it.toList() })
        assertEquals(Result.Success(Unit), stream.cancel())
        assertTrue(native.cancelled)
    }

    private fun review(fingerprint: String): DeliveryPlan {
        val native =
            NativeDeliveryPlan(
                "review-1",
                "export",
                "release",
                listOf(DeliveryPackage("package-1", output.identity, "zip", "course-linux.zip")),
            )
        return value(
            preflight.review(request, DeliveryPlan(request, channel, fingerprint, emptyList(), native = native)),
        )
    }

    private fun assertRejected(
        operation: Operation<DeliveryReceipt>,
        expected: String,
    ) {
        val event = operation.events().use { it.toList().single() }
        assertEquals(operation.id, event.operationId)
        assertEquals(expected, code(checkNotNull(event.terminal)))
        assertEquals(Result.Success(Unit), operation.cancel())
    }

    private fun code(result: Result<*>): String =
        assertInstanceOf(Result.Failure::class.java, result).diagnostics.single().code

    private fun <T> value(result: Result<T>): T =
        when (result) {
            is Result.Success -> result.value
            is Result.Failure -> error(result.diagnostics.joinToString { it.message })
        }

    // These replies exercise malformed evidence and changing plans without contacting a publishing provider.
    private class BoundaryReplies(
        private val channels: Result<List<DeliveryChannel>>? = null,
        private val plan: Result<DeliveryPlan>? = null,
        private val receipt: Result<DeliveryReceipt>? = null,
    ) : SdkDeliveryAccess {
        override fun channels(target: TargetRef) = checkNotNull(channels)

        override fun prepare(request: DeliveryRequest) = checkNotNull(plan)

        override fun submit(
            plan: DeliveryPlan,
            grant: ActionGrant,
        ): Operation<DeliveryReceipt> = error("Rejected before submission.")

        override fun status(receipt: DeliveryReceipt) = checkNotNull(this.receipt)
    }

    private inner class RecordedEvents(
        private vararg val events: OperationEvent<DeliveryReceipt>,
    ) : Operation<DeliveryReceipt> {
        override val id = this@DeliveryBoundaryTest.id
        var cancelled = false
            private set

        override fun events(): Stream<OperationEvent<DeliveryReceipt>> = Stream.of(*events)

        override fun cancel(): Result<Unit> {
            cancelled = true
            return Result.Success(Unit)
        }
    }
}
