package aurora.dreamiverse.sarga.ide.client.delivery

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DeliveryRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import aurora.dreamiverse.sarga.ide.integration.sarga.sdk.SargaSdkAdapter
import aurora.dreamiverse.sarga.ide.service.delivery.distribution.DistributionService
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
class DeliveryClientIntegrationTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun `reviews the selected content package and enforces approval and channel capabilities`() {
        val workspace = WorkspaceRef("platform-package-review", root.toRealPath().toUri(), 1)
        val target = TargetRef(workspace, ":desktop", "preview", System.getenv("SARGA_SDK_EXECUTABLE"),
            "desktop-graph", SourceDialect.KOTLIN)
        val desktop = packageReceipt(target, "arena-preview.zip", "desktop-preview")
        val alternate = packageReceipt(target, "arena-final.zip", "desktop-final")
        SargaSdkAdapter().use { sdk ->
            val provider = success(sdk.bind(target)).delivery
            val client = DeliveryClient(DistributionService(provider))
            val channel = success(client.channels(target)).single()
            assertEquals("local-package-review", channel.id)
            assertEquals(setOf("review"), channel.capabilities.available)
            val request = DeliveryRequest(target, channel.id, listOf(desktop))
            val reviewed = success(client.prepare(request))
            assertEquals(listOf(desktop), reviewed.request.outputs)
            assertEquals(reviewed, success(client.prepare(request)))
            val nextRevision = success(client.prepare(request.copy(outputs = listOf(alternate))))
            assertNotEquals(reviewed.approvalFingerprint, nextRevision.approvalFingerprint)

            val granted = ActionGrant(workspace, "delivery.submit", true, reviewed.approvalFingerprint, "reviewed desktop")
            assertEquals("delivery.unapproved", failure(terminal(client.submit(nextRevision, granted))))
            assertEquals("delivery.read-only", failure(terminal(client.submit(reviewed, granted))))
            assertEquals("sdk.unsupported", failure(client.prepare(request.copy(channelId = "configured-store"))))

            Files.writeString(Path.of(desktop.uri), "The package changed after review.")
            assertEquals("delivery.package-changed", failure(client.prepare(request)))
            assertTrue(Files.size(Path.of(alternate.uri)) > 0)
        }
    }

    private fun packageReceipt(target: TargetRef, name: String, variant: String): ArtefactRef {
        val path = root.resolve(name)
        ZipOutputStream(Files.newOutputStream(path)).use { zip ->
            zip.putNextEntry(ZipEntry("Content/arena/manifest.json"))
            zip.write("""{"scene":"arena","platform":"desktop","variant":"$variant"}""".toByteArray())
            zip.closeEntry()
        }
        val bytes = MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(path))
        return ArtefactRef(path.toUri(), "zip", HexFormat.of().formatHex(bytes), target, "stage-$variant", null)
    }

    private fun <T> terminal(operation: Operation<T>) = operation.events().use { checkNotNull(it.toList().last().terminal) }

    private fun failure(result: Result<*>) = (result as Result.Failure).diagnostics.single().code

    private fun <T> success(result: Result<T>): T = when (result) {
        is Result.Success -> result.value
        is Result.Failure -> error(result.diagnostics.joinToString { it.message })
    }
}
