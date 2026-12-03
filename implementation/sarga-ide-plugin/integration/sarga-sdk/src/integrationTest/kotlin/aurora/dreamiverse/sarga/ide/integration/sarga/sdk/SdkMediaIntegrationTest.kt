package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import java.nio.file.Path
import javax.imageio.ImageIO

@EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
@EnabledIfEnvironmentVariable(named = "SARGA_UNREAL_MEDIA_PROJECT", matches = ".+")
class SdkMediaIntegrationTest {
    @Test
    fun previewsTheVerifiedUnrealFrameAndRejectsAnUnapprovedRender() {
        val root = Path.of(checkNotNull(System.getenv("SARGA_UNREAL_MEDIA_PROJECT"))).toRealPath()
        val target =
            TargetRef(
                WorkspaceRef("course-frame-review", root.toUri(), 1L),
                ":",
                "course",
                checkNotNull(System.getenv("SARGA_SDK_EXECUTABLE")),
                sdkFixtureDigest(root.resolve("sarga.project.json")),
                SourceDialect.KOTLIN,
            )

        SargaSdkAdapter().use { adapter ->
            val providers = courseValue(adapter.bind(target))
            val query = ArtefactQuery(target, "sarga-unreal-frame", null, null)
            val receipt = courseValue(providers.artefacts.browse(query)).items.first().ref
            val opened = courseValue(providers.artefacts.open(receipt))
            val request = MediaRequest(target, receipt, null, null, null, null, null)
            val preview = courseValue(providers.media.preview(request))
            val file = Path.of(receipt.uri)
            val image = checkNotNull(ImageIO.read(file.toFile()))

            assertEquals(receipt, preview.source)
            assertEquals(receipt, preview.preview)
            assertEquals(receipt.uri, preview.resource)
            assertEquals(receipt.identity, sdkFixtureDigest(file))
            assertEquals("media", preview.kind)
            assertEquals("current", preview.metadata["availability"])
            assertEquals(opened.metadata.getValue("operationId"), preview.metadata["operationId"])
            assertTrue(image.width > 0 && image.height > 0)

            val reversed = providers.media.preview(request.copy(firstFrame = 8, lastFrame = 3)) as Result.Failure
            assertEquals("media.range", reversed.diagnostics.single().code)
            val unapproved = providers.media.render(request.copy(firstFrame = 0, lastFrame = 0))
            val terminal = unapproved.events().use { it.toList().last() }
            assertEquals(OperationPhase.FAILED, terminal.phase)
            assertEquals("media.unapproved", (terminal.terminal as Result.Failure).diagnostics.single().code)
            assertTrue(terminal.outputs.isEmpty())
        }
    }
}
