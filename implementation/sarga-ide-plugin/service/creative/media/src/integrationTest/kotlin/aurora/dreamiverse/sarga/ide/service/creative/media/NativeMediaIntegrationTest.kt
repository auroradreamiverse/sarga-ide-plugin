package aurora.dreamiverse.sarga.ide.service.creative.media

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaRange
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import aurora.dreamiverse.sarga.ide.integration.sarga.sdk.SargaSdkAdapter
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import java.nio.file.Path

@EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
class NativeMediaIntegrationTest {
    @Test
    @EnabledIfEnvironmentVariable(named = "SARGA_UNREAL_MEDIA_PROJECT", matches = ".+")
    fun opensTheCurrentCourseCaptureWithItsExactReceipt() {
        val target = target("SARGA_UNREAL_MEDIA_PROJECT", "course")
        SargaSdkAdapter().use { sdk ->
            val providers = success(sdk.bind(target))
            val saved = success(providers.artefacts.browse(ArtefactQuery(target, "sarga-unreal-frame", null, null)))
            val ref = saved.items.first().ref
            val opened = success(providers.artefacts.open(ref))
            val service = MediaService(providers.media)
            val actual = success(service.preview(MediaRequest(target, ref, null, null, null, null, null)))

            assertEquals(ref, actual.source)
            assertEquals(ref, actual.preview)
            assertEquals(ref.uri, actual.resource)
            assertEquals("image", actual.kind)
            assertEquals("current", actual.metadata["availability"])
            assertEquals(opened.metadata["operationId"], actual.metadata["operationId"])
            assertNotNull(actual.metadata["width"])
            assertTrue("zoom" in actual.capabilities.available)
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "SARGA_BLENDER_RENDER_PROJECT", matches = ".+")
    @EnabledIfEnvironmentVariable(named = "SARGA_BLENDER_RENDER_SOURCE_RECEIPT", matches = ".+")
    fun retainsSdkOutcomesForTheReviewedBlenderRange() {
        val target = target("SARGA_BLENDER_RENDER_PROJECT", "main")
        val sourceId = System.getenv("SARGA_BLENDER_RENDER_SOURCE_RECEIPT")
        SargaSdkAdapter().use { sdk ->
            val providers = success(sdk.bind(target))
            val saved =
                success(
                    providers.artefacts.browse(ArtefactQuery(target, "sarga.blender.native-asset-bundle", null, null)),
                )
            val source = saved.items.single { it.ref.receiptId == sourceId }.ref
            val service = MediaService(providers.media)
            val grant = ActionGrant(target.workspace, "media.render", true, target.graphFingerprint, "reviewed frame")
            val request = MediaRequest(target, source, "main", 0, 0, null, grant, "sarga.blender.render-tool")
            val events = service.render(request).events().use { it.toList() }
            val terminal = events.last()
            val evidence =
                when (val completion = checkNotNull(terminal.terminal)) {
                    is Result.Success -> {
                        completion.value
                    }

                    is Result.Failure -> {
                        checkNotNull(events.lastOrNull { it.snapshot != null }?.snapshot) {
                            completion.diagnostics.joinToString { "${it.code}: ${it.message}" }
                        }
                    }
                }
            val outcome = evidence.frameOutcomes.single()
            assertEquals(request, evidence.request)
            assertEquals(MediaRange("frames", 0, 1), outcome.range)
            if (terminal.phase == OperationPhase.COMPLETED) {
                assertTrue(outcome.state in setOf("produced", "reused"))
                val output = checkNotNull(outcome.receipt)
                assertEquals(output, success(providers.artefacts.open(output)).ref)
                val selection = success(service.preview(request.copy(grant = null)))
                assertEquals("frames", selection.timebase?.unit)
                assertTrue(outcome.range in selection.availableRanges)
            } else {
                assertEquals(OperationPhase.FAILED, terminal.phase)
                assertEquals("failed", outcome.state)
                assertEquals(null, outcome.receipt)
                assertTrue(outcome.diagnostics.isNotEmpty())
            }
        }
    }

    private fun target(
        variable: String,
        name: String,
    ): TargetRef {
        val root = Path.of(System.getenv(variable)).toRealPath()
        return TargetRef(
            WorkspaceRef("native-media", root.toUri(), 1),
            ":",
            name,
            System.getenv("SARGA_SDK_EXECUTABLE"),
            "saved-media",
            SourceDialect.KOTLIN,
        )
    }

    private fun <T> success(result: Result<T>): T =
        when (result) {
            is Result.Success -> result.value
            is Result.Failure -> error(result.diagnostics.joinToString { it.message })
        }
}
