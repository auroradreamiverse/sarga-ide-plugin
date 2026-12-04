package aurora.dreamiverse.sarga.ide.service.creative.media

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaHandoffSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaRange
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ReviewedMediaHandoff
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SavedMediaFrame
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import aurora.dreamiverse.sarga.ide.integration.sarga.sdk.SargaSdkAdapter
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeFalse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import java.nio.file.Files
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
    @EnabledOnOs(OS.MAC)
    @EnabledIfEnvironmentVariable(named = "SARGA_UNREAL_MEDIA_PROJECT", matches = ".+")
    fun opensTheReviewedCourseCaptureInTheSdkQualifiedNativeApplication() {
        val target = target("SARGA_UNREAL_MEDIA_PROJECT", "course")
        SargaSdkAdapter().use { sdk ->
            val providers = success(sdk.bind(target))
            val source =
                success(providers.artefacts.browse(ArtefactQuery(target, "sarga-unreal-frame", null, null)))
                    .items
                    .first()
                    .ref
            val service = MediaService(providers.media)
            val plan = success(service.mediaHandoff(MediaHandoffSelection(source)))
            assertEquals(source, plan.selection.source)
            assertEquals("png", plan.format)
            assertEquals("macos-preview", plan.tools.single().profile)
            val review = checkNotNull(plan.review)
            val grant =
                ActionGrant(
                    target.workspace,
                    "media.open-native",
                    true,
                    target.graphFingerprint,
                    "reviewed Preview app",
                )
            val changed =
                ReviewedMediaHandoff(plan.copy(review = review.copy(planRevision = "different-review")), grant)
            val failure = assertInstanceOf(Result.Failure::class.java, service.openMedia(changed))
            assertEquals("media.handoff-review", failure.diagnostics.single().code)
            val snapshot = Path.of(success(service.openMedia(ReviewedMediaHandoff(plan, grant))))
            assertTrue(snapshot.startsWith(Path.of(target.workspace.root).resolve(".sarga/editor-handoffs")))
            assertEquals(-1L, Files.mismatch(Path.of(source.uri), snapshot))
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "SARGA_BLENDER_RENDER_PROJECT", matches = ".+")
    @EnabledIfEnvironmentVariable(named = "SARGA_BLENDER_RENDER_OUTPUT_RECEIPT", matches = ".+")
    fun reopensTheExactSavedBlenderProductFrame() {
        val target = target("SARGA_BLENDER_RENDER_PROJECT", "main")
        val receiptId = System.getenv("SARGA_BLENDER_RENDER_OUTPUT_RECEIPT")
        SargaSdkAdapter().use { sdk ->
            val providers = success(sdk.bind(target))
            val saved =
                success(
                    providers.artefacts.browse(ArtefactQuery(target, "sarga.blender.rendered-frame-files", null, null)),
                )
            val source = saved.items.single { it.ref.receiptId == receiptId }.ref
            val service = MediaService(providers.media)
            val selection = SavedMediaFrame("main", "sarga.blender.render-tool", 0, "main")
            val request = MediaRequest(target, source, null, null, null, null, null, savedFrame = selection)
            val preview = checkNotNull(success(service.preview(request)).preview)
            assertTrue(Files.isRegularFile(Path.of(preview.uri)))
            assertTrue(Path.of(preview.uri).startsWith(Path.of(source.uri)))
            val plane = selection.copy(pass = "beauty", product = "beauty")
            val failure =
                assertInstanceOf(Result.Failure::class.java, service.preview(request.copy(savedFrame = plane)))
            assertEquals("RENDER_PRODUCT_REQUIRED", failure.diagnostics.single().code)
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
            val request = reviewedRender(service, MediaRequest(target, source, null, null, null, null, null), grant)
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
            assertEquals(
                MediaRange("frames", checkNotNull(request.firstFrame), checkNotNull(request.lastFrame) + 1),
                outcome.range,
            )
            if (terminal.phase == OperationPhase.COMPLETED) {
                assertTrue(outcome.state in setOf("produced", "reused"))
                val output = checkNotNull(outcome.receipt)
                assertEquals(output, success(providers.artefacts.open(output)).ref)
                val selection = success(service.preview(request.copy(source = output, grant = null)))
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

    private fun reviewedRender(
        service: MediaService,
        base: MediaRequest,
        grant: ActionGrant,
    ): MediaRequest {
        val discovered = service.renderOptions(base)
        val issue = (discovered as? Result.Failure)?.diagnostics?.singleOrNull()
        assumeFalse(
            issue?.code == "RENDER_OPTIONS_UNAVAILABLE" && base.target.sdk.contains("eaa2383971fc") &&
                isKnownBlenderDiscoveryFailure(issue.message),
            "The installed SDK cannot review the current Blender scene's render options.",
        )
        val option =
            success(
                discovered,
            ).single { it.product == "main" && it.profile == "sarga.blender.render-tool" }
        assertTrue("beauty" in option.planes)
        val interval = option.ranges.first()
        val selected = base.copy(firstFrame = interval.start, lastFrame = interval.start, renderChoice = option)
        val reviewed = success(service.renderOptions(selected)).single()
        assertNotNull(reviewed.review)
        return selected.copy(
            variant = reviewed.pass,
            profile = reviewed.profile,
            grant = grant,
            renderChoice = reviewed,
        )
    }

    private fun isKnownBlenderDiscoveryFailure(message: String): Boolean =
        message == "Render discovery cannot publish progress." ||
            message.startsWith("pipeline :review-frame / stage render-review/render / :pl-")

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
