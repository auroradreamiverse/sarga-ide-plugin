package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DeliveryRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ObjectNode
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

@EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
@EnabledIfEnvironmentVariable(named = "SARGA_LOTUSRING_PROJECT", matches = ".+")
@EnabledOnOs(OS.MAC, architectures = ["aarch64"])
class SdkDeliveryIntegrationTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun exportsAndReconcilesTheApprovedLotusBandPackageInAFreshSdkSession() {
        val project = copyLotusProject(root, "lotus-delivery")
        val export = Files.createDirectory(project.resolve("local-export"))
        configureChannels(project)
        val target =
            TargetRef(
                WorkspaceRef("lotus-delivery", project.toUri(), 1L),
                ":",
                "component-band",
                checkNotNull(System.getenv("SARGA_SDK_EXECUTABLE")),
                sdkFixtureDigest(project.resolve("sarga.project.json")),
                SourceDialect.KOTLIN,
            )
        val receipt =
            SargaSdkAdapter().use { adapter ->
                val delivery = courseValue(adapter.bind(target)).delivery
                val channels = courseValue(delivery.channels(target))
                val local = channels.single { it.id == "local-review" }
                assertTrue(local.prerequisites.isEmpty())
                val steam = channels.single { it.id == "steam-review" }
                assertEquals("DELIVERY_PROVIDER_UNAVAILABLE", steam.prerequisites.first().code)
                assertFalse("submit" in steam.capabilities.available)

                val approval = ActionGrant(target.workspace, "plan-archive", true, target.graphFingerprint, "approved")
                val request =
                    BuildRequest(target, "jvm", "main", "macos", "aarch64", "local-jvm", "plan-archive", approval)
                val build = courseValue(courseTerminal(adapter.build(request)))
                val output = checkNotNull(build.primary)
                val inputs = DeliveryRequest(target, local.id, listOf(output), "export")
                val plan = courseValue(delivery.prepare(inputs)).let { it.copy(approvalFingerprint = it.fingerprint) }
                assertEquals(output.identity, checkNotNull(plan.native).packages.single().digest)

                val grant = approval.copy(action = "delivery.submit", selectionFingerprint = plan.approvalFingerprint)
                val declined = courseTerminal(delivery.submit(plan, grant.copy(trusted = false))) as Result.Failure
                assertEquals("delivery.unapproved", declined.diagnostics.single().code)
                Files.list(export).use { assertEquals(0L, it.count()) }

                courseValue(courseTerminal(delivery.submit(plan, grant))).also { published ->
                    assertEquals("published", published.status)
                    val publishedFile = Path.of(checkNotNull(published.native).destination).resolve("packages/plan.jar")
                    assertEquals(-1L, Files.mismatch(Path.of(output.uri), publishedFile))
                }
            }

        SargaSdkAdapter().use { reopened ->
            val delivery = courseValue(reopened.bind(target)).delivery
            assertEquals(receipt, courseValue(delivery.status(receipt)))
            Files.list(export).use { assertEquals(1L, it.count()) }
            val native = checkNotNull(receipt.native)
            val wrongReview = receipt.copy(native = native.copy(idempotencyKey = "another-review"))
            assertEquals("delivery.receipt", (delivery.status(wrongReview) as Result.Failure).diagnostics.single().code)
            val published = Path.of(native.destination).resolve("packages/plan.jar")
            Files.writeString(published, "changed local copy")
            val changed = courseValue(delivery.status(receipt))
            assertEquals("unknown", changed.status)
            assertEquals(native.id, checkNotNull(changed.native).id)
            assertEquals("changed local copy", Files.readString(published))
        }
    }

    private fun configureChannels(project: Path) {
        val manifest = project.resolve("sarga.run.json")
        val mapper = ObjectMapper()
        val document = mapper.readTree(manifest.toFile()) as ObjectNode
        val channels = document.putArray("deliveryChannels")
        channels
            .addObject()
            .put("id", "local-review")
            .put("provider", "local")
            .put("destination", "local-export")
            .putArray("formats")
            .add("sarga-plan-archive")
        channels
            .addObject()
            .put("id", "steam-review")
            .put("provider", "steam")
            .putArray("formats")
            .add("sarga-plan-archive")
        mapper.writeValue(manifest.toFile(), document)
    }
}
