package aurora.dreamiverse.sarga.ide.service.creative.media

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import aurora.dreamiverse.sarga.ide.integration.sarga.sdk.SargaSdkAdapter
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.time.Duration
import java.util.HexFormat

@EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
@EnabledIfEnvironmentVariable(named = "SARGA_LOTUSRING_PROJECT", matches = ".+")
class MediaServiceIntegrationTest {
    @Test
    fun `returns the exact LotusRing production still and its supported controls`() {
        val request = request()
        SargaSdkAdapter().use { sdk ->
            val service = MediaService(success(sdk.bind(request.target)).media)
            val actual = success(service.preview(request))
            assertEquals(request.source, actual.source)
            assertEquals(request.source, actual.preview)
            assertEquals("image", actual.kind)
            assertEquals(setOf("zoom"), actual.capabilities.available)
            assertTrue(actual.metadata.getValue("width").toInt() > 0)
            assertTrue(actual.metadata.getValue("height").toInt() > 0)
            assertEquals("media.seek-unavailable",
                (service.seek(actual, Duration.ZERO) as Result.Failure).diagnostics.single().code)
        }
    }

    @Test
    fun `retains capability diagnostics for exact variant and range requests`() {
        val request = request()
        SargaSdkAdapter().use { sdk ->
            val providers = success(sdk.bind(request.target))
            assertTrue("media.render" in success(providers.project.capabilities(request.target)).available)
            val service = MediaService(providers.media)
            val variant = request.copy(variant = "depth", profile = "final")
            assertEquals("sdk.unsupported", (service.preview(variant) as Result.Failure).diagnostics.single().code)
            val target = request.target
            val grant = ActionGrant(target.workspace, "media.render", true, target.graphFingerprint, "approved")
            val missing =
                service
                    .render(variant.copy(firstFrame = 100, lastFrame = 105, grant = grant))
                    .events()
                    .use { it.toList().last() }
            assertEquals(OperationPhase.FAILED, missing.phase)
            assertEquals("sdk.unsupported", (missing.terminal as Result.Failure).diagnostics.single().code)
            val invalid =
                service
                    .render(variant.copy(firstFrame = 105, lastFrame = 100, grant = grant))
                    .events()
                    .use { it.toList().single() }
            assertEquals("media.selection", (invalid.terminal as Result.Failure).diagnostics.single().code)
        }
    }

    private fun request(): MediaRequest {
        val root = Path.of(System.getenv("SARGA_LOTUSRING_PROJECT")).toRealPath()
        val workspace = WorkspaceRef("lotusring", root.toUri(), 1)
        val target = TargetRef(workspace, ":lotus-ring-production", "storyboards",
            System.getenv("SARGA_SDK_EXECUTABLE"), "production", SourceDialect.KOTLIN)
        val image = root.resolve(
            "storyboards/lotus-ring-production/src/main/resources/storyboards/lotus-ring-production/1.0.0/media/product_hero_key.png",
        )
        val digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(image)))
        val source = ArtefactRef(image.toUri(), "png", digest, target, null, null)
        return MediaRequest(target, source, null, null, null, null, null)
    }

    private fun <T> success(result: Result<T>): T = when (result) {
        is Result.Success -> result.value
        is Result.Failure -> error(result.diagnostics.joinToString { it.message })
    }
}
