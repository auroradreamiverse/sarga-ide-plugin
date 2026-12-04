package aurora.dreamiverse.sarga.ide.service.delivery.distribution

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CapabilitySet
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DeliveryChannel
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DeliveryPlan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DeliveryReceipt
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DeliveryRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream

class DeliveryPreflightTest {
    @TempDir
    lateinit var root: Path

    private val preflight = DeliveryPreflight()

    @Test
    fun `binds approval to the reviewed destination and package bytes`() {
        val plan = reviewedPlan()
        val grant = ActionGrant(plan.request.target.workspace, "delivery.submit", true, plan.approvalFingerprint, "approved")
        assertEquals(Result.Success(Unit), preflight.approve(plan, grant))
        val changedDestination = plan.copy(channel = plan.channel.copy(destination = URI("https://packages.example/production")))
        assertEquals("delivery.unapproved", (preflight.approve(changedDestination, grant) as Result.Failure).diagnostics.single().code)

        writeArchive(Path.of(plan.request.outputs.single().uri), "test-build-2")
        assertEquals("delivery.package-changed", (preflight.approve(plan, grant) as Result.Failure).diagnostics.single().code)
    }

    @Test
    fun `preserves the provider status only for the corresponding reviewed plan`() {
        val plan = reviewedPlan()
        val receipt = DeliveryReceipt(plan, "awaiting-review", null, plan.request.outputs, emptyList())
        assertEquals(Result.Success(receipt), preflight.identify(plan, receipt))
        val unrelated = receipt.copy(plan = plan.copy(fingerprint = "different-provider-plan"))
        assertEquals("delivery.plan-mismatch", (preflight.identify(plan, unrelated) as Result.Failure).diagnostics.single().code)
    }

    @Test
    fun refusesBlankOrMismatchedChannelMetadataAndPackageSelections() {
        val plan = reviewedPlan()
        val request = plan.request
        val source = request.outputs.single()
        val channel = plan.channel
        val foreign = request.target.copy(workspace = request.target.workspace.copy(revision = 2))
        val invalidChannels =
            listOf(
                channel.copy(target = foreign),
                channel.copy(id = ""),
                channel.copy(kind = ""),
                channel.copy(label = ""),
                channel.copy(capabilities = channel.capabilities.copy(revision = "")),
                channel.copy(formats = setOf("")),
                channel.copy(destination = URI("packages")),
            )
        for (invalid in invalidChannels) {
            assertEquals("delivery.plan-mismatch", code(preflight.review(request, plan.copy(channel = invalid))))
        }
        val invalid =
            listOf(
                request.copy(channelId = ""),
                request.copy(outputs = emptyList()),
                request.copy(outputs = listOf(source, source.copy(identity = "duplicate"))),
                request.copy(outputs = listOf(source.copy(target = foreign))),
                request.copy(outputs = listOf(source.copy(uri = URI("game.jar")))),
                request.copy(outputs = listOf(source.copy(format = ""))),
                request.copy(outputs = listOf(source.copy(identity = ""))),
                request.copy(outputs = listOf(source.copy(producer = null))),
            )
        for (selection in invalid) {
            assertEquals("delivery.plan-mismatch", code(preflight.review(selection, plan.copy(request = selection))))
        }
        assertEquals("delivery.plan-mismatch", code(preflight.review(request, plan.copy(fingerprint = ""))))
        assertEquals(
            "delivery.plan-mismatch",
            code(preflight.review(request, plan.copy(channel = channel.copy(id = "other")))),
        )
        assertEquals(
            "delivery.package-format",
            code(preflight.review(request, plan.copy(channel = channel.copy(formats = setOf("apk"))))),
        )
    }

    @Test
    fun bindsEveryApprovalFieldAndRejectsUnreadiedChannels() {
        val plan = reviewedPlan()
        val request = plan.request
        val channel = plan.channel
        val grant = approve(plan)
        val refused =
            listOf(
                grant.copy(trusted = false),
                grant.copy(action = "delivery.prepare"),
                grant.copy(confirmation = ""),
                grant.copy(workspace = grant.workspace.copy(revision = 2)),
                grant.copy(selectionFingerprint = "earlier"),
            )
        for (approval in refused) assertEquals("delivery.unapproved", code(preflight.approve(plan, approval)))
        val reviewOnly = channel.capabilities.copy(available = setOf("review"))
        val readOnly = review(plan.copy(channel = channel.copy(capabilities = reviewOnly)))
        assertEquals("delivery.read-only", code(preflight.approve(readOnly, approve(readOnly))))
        val missingDestination = review(plan.copy(channel = channel.copy(destination = null)))
        assertEquals("delivery.destination", code(preflight.approve(missingDestination, approve(missingDestination))))
        val diagnostic =
            deliveryDiagnostic(
                "DELIVERY_ENTITLEMENT_REQUIRED",
                "The channel needs a verified entitlement.",
            )
        val blocked = review(plan.copy(diagnostics = listOf(diagnostic)))
        assertEquals(Result.Failure(listOf(diagnostic)), preflight.approve(blocked, approve(blocked)))
        assertEquals(
            "delivery.plan-mismatch",
            code(preflight.approve(plan.copy(request = request.copy(channelId = "")), grant)),
        )
    }

    @Test
    fun rejectsMissingOrForeignReceiptAttribution() {
        val plan = reviewedPlan()
        val source = plan.request.outputs.single()
        val receipt = DeliveryReceipt(plan, "published", source, listOf(source), emptyList())
        val invalids =
            listOf(
                receipt.copy(status = ""),
                receipt.copy(receipt = source.copy(identity = "")),
                receipt.copy(evidence = listOf(source.copy(target = plan.request.target.copy(target = "preview")))),
            )
        for (invalid in invalids) {
            assertEquals("delivery.plan-mismatch", code(preflight.identify(plan, invalid)))
        }
    }

    private fun review(plan: DeliveryPlan): DeliveryPlan =
        (preflight.review(plan.request, plan) as Result.Success).value

    private fun approve(plan: DeliveryPlan): ActionGrant =
        ActionGrant(plan.request.target.workspace, "delivery.submit", true, plan.approvalFingerprint, "selected")

    private fun code(result: Result<*>): String =
        assertInstanceOf(Result.Failure::class.java, result).diagnostics.single().code

    private fun reviewedPlan(): DeliveryPlan {
        val target = TargetRef(WorkspaceRef("review", root.toUri(), 1), ":demo", "release",
            "sarga", "graph", SourceDialect.KOTLIN)
        val file = root.resolve("demo-game.jar")
        writeArchive(file, "test-build-1")
        val digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file)))
        val output = ArtefactRef(file.toUri(), "jar", digest, target, "operation-1", null)
        val channel = DeliveryChannel("staging", "package-repository", "Staging packages", target,
            CapabilitySet(setOf("review", "submit"), emptyMap(), "repository-revision"),
            setOf("jar"), URI("https://packages.example/staging"))
        val request = DeliveryRequest(target, channel.id, listOf(output))
        val plan = preflight.review(request, DeliveryPlan(request, channel, "provider-plan-1", emptyList())) as Result.Success
        assertTrue(plan.value.approvalFingerprint.matches(Regex("[0-9a-f]{64}")))
        return plan.value
    }

    private fun writeArchive(path: Path, version: String) {
        JarOutputStream(Files.newOutputStream(path)).use { archive ->
            archive.putNextEntry(JarEntry("META-INF/MANIFEST.MF"))
            archive.write("Manifest-Version: 1.0\r\nImplementation-Version: $version\r\n\r\n".toByteArray())
            archive.closeEntry()
        }
    }
}
