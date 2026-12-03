package aurora.dreamiverse.sarga.ide.contract.shared.contracts

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

class VerificationDeliveryContractsIntegrationTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun tracesTheVerifiedBuildAndEvidenceThroughTheDeliveryReceipt() {
        val workspace = WorkspaceRef("review", root.toUri(), 1L)
        val target = TargetRef(workspace, ":preview", "release", "sarga", "graph-1", SourceDialect.KOTLIN)
        val file = Files.writeString(root.resolve("preview-build.json"), """{"variant":"release"}""")
        val build = ArtefactRef(file.toUri(), "json", "build-1", target, "build", null)
        val verification = ActionGrant(workspace, "test.run", true, build.identity, "preview-smoke")
        val capabilities = CapabilitySet(setOf("run", "delivery"), emptyMap(), target.graphFingerprint)
        val destination = RunDestination("desktop", "macos", "local", "1", "arm64", capabilities)
        val discovered = TestCaseRef("preview.opens", "smoke", target, listOf("client"), null)
        val smoke = discovered.copy(gradleTask = ":preview:check")
        val request = TestRunRequest(listOf(smoke), build, listOf(destination), verification)
        val run = RunRef("client-1", build, destination.id, "client", "1422")
        val log = Files.writeString(root.resolve("smoke.log"), "Preview scene opened.\n")
        val evidence = ArtefactRef(log.toUri(), "log", "smoke-1", target, smoke.id, null)
        val returned =
            TestCaseResult(smoke, run, destination, "passed", Duration.ofSeconds(1), emptyList(), listOf(evidence))
        val item = returned.copy(taskPhase = OperationPhase.COMPLETED, build = build)
        val tested = TestRunResult("smoke-1", request, listOf(item), emptyList())
        val pass = tested.cases.single()
        val comparison = ResultComparison(tested.request.build!!, pass.build!!, "build-identity")
        val channel =
            DeliveryChannel("review", "local", "Studio review folder", target, capabilities, setOf(build.format))
        val delivery = DeliveryRequest(pass.test.target, channel.id, listOf(comparison.after))
        val review = DeliveryPlan(delivery, channel, "delivery-1", emptyList())
        val plan = review.copy(approvalFingerprint = "approved-delivery-1")
        val receiptFile = Files.writeString(root.resolve("delivery.json"), """{"delivered":"build-1"}""")
        val receiptRef = ArtefactRef(receiptFile.toUri(), "json", "delivery-1", target, channel.id, null)
        val receipt = DeliveryReceipt(plan, "delivered", receiptRef, pass.evidence, tested.diagnostics)

        assertNull(discovered.gradleTask)
        assertNull(returned.build)
        assertTrue(review.approvalFingerprint.isEmpty())
        assertEquals(
            comparison.before,
            receipt.plan.request.outputs
                .single(),
        )
        assertEquals(
            pass.run?.build,
            receipt.plan.request.outputs
                .single(),
        )
        assertEquals(pass.test.target, receipt.plan.channel.target)
        assertTrue(
            receipt.plan.request.outputs
                .single()
                .format in receipt.plan.channel.formats,
        )
        assertEquals("Preview scene opened.\n", Files.readString(Path.of(receipt.evidence.single().uri)))
        assertEquals("""{"delivered":"build-1"}""", Files.readString(Path.of(receipt.receipt!!.uri)))
        assertEquals("delivered", receipt.status)
        assertEquals("build-identity", comparison.kind)
        assertEquals(OperationPhase.COMPLETED, pass.taskPhase)
    }
}
