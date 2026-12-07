package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactProjectionQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaHandoffSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationReceiptRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ReviewedMediaHandoff
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SavedMediaFrame
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkArtefactAccess
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkMediaAccess
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardReceiptOwner
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import java.nio.file.Path
import javax.imageio.ImageIO

@EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
class SdkMediaIntegrationTest {
    @Test
    @EnabledIfEnvironmentVariable(named = "SARGA_UNREAL_MEDIA_PROJECT", matches = ".+")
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
            val projection = ArtefactProjectionQuery(receipt, "previewCapabilities", limit = 1)
            val projected = courseValue(providers.artefacts.project(projection))
            val capability = checkNotNull(projected.projection).items.single()
            assertEquals(receipt.receiptId, capability.relatedReceiptId)
            assertEquals("image/png", capability.id)
            assertEquals("current", capability.attributes["availability"])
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

            val log =
                courseValue(providers.artefacts.browse(query.copy(format = "sarga-unreal-log")))
                    .items
                    .first()
                    .ref
            verifyUnavailableLogPreview(providers.media, request.copy(source = log))
            verifyDirectHandoffReview(providers.media, request)

            verifyInvalidRangesAndMissingRenderGraph(providers.media, request)
            val unapproved = providers.media.render(request.copy(firstFrame = 0, lastFrame = 0))
            val terminal = unapproved.events().use { it.toList().last() }
            assertEquals(OperationPhase.FAILED, terminal.phase)
            assertEquals("media.unapproved", (terminal.terminal as Result.Failure).diagnostics.single().code)
            assertTrue(terminal.outputs.isEmpty())
        }
    }

    private fun verifyInvalidRangesAndMissingRenderGraph(
        media: SdkMediaAccess,
        request: MediaRequest,
    ) {
        val incompleteOrInvalid =
            listOf(
                request.copy(firstFrame = 8, lastFrame = 3),
                request.copy(firstFrame = 8),
                request.copy(lastFrame = 8),
                request.copy(firstFrame = 8, lastFrame = Long.MAX_VALUE),
            )
        for (selection in incompleteOrInvalid) {
            val refused = media.preview(selection) as Result.Failure
            assertEquals("media.range", refused.diagnostics.single().code)
        }
        val noGraph = media.renderOptions(request) as Result.Failure
        assertEquals("media.render-source", noGraph.diagnostics.single().code)
    }

    private fun verifyUnavailableLogPreview(
        media: SdkMediaAccess,
        request: MediaRequest,
    ) {
        val unavailable = courseValue(media.preview(request))
        assertEquals(request.source, unavailable.source)
        assertEquals("unavailable", unavailable.metadata["mediaAvailability"])
        assertNull(unavailable.preview)
        assertNull(unavailable.resource)
        assertEquals("media.preview-unavailable", unavailable.diagnostics.single().code)
        val plan = media.mediaHandoff(MediaHandoffSelection(request.source)) as Result.Failure
        assertEquals("MEDIA_FORMAT_UNAVAILABLE", plan.diagnostics.single().code)
    }

    private fun verifyDirectHandoffReview(
        media: SdkMediaAccess,
        request: MediaRequest,
    ) {
        val selection = MediaHandoffSelection(request.source)
        val plan = courseValue(media.mediaHandoff(selection))
        assertEquals(selection, plan.selection)
        assertEquals("png", plan.format)
        if (plan.tools.isEmpty()) {
            assertNull(plan.review)
            assertEquals("MEDIA_NATIVE_TOOL_UNAVAILABLE", plan.prerequisites.single().code)
        } else {
            assertEquals("macos-preview", plan.tools.single().profile)
            assertTrue(checkNotNull(plan.review).planRevision.isNotBlank())
            assertTrue(plan.prerequisites.isEmpty())
        }
        val target = request.target
        val grant = ActionGrant(target.workspace, "media.open-native", false, target.graphFingerprint, "saved frame")
        val denied = media.openMedia(ReviewedMediaHandoff(plan, grant)) as Result.Failure
        assertEquals("media.unapproved", denied.diagnostics.single().code)
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "SARGA_BLENDER_RENDER_PROJECT", matches = ".+")
    @EnabledIfEnvironmentVariable(named = "SARGA_BLENDER_RENDER_SOURCE_RECEIPT", matches = ".+")
    fun rejectsRangeRenderingWithoutReviewOfTheSavedBlenderScene() {
        val target = blenderTarget("blender-scene-review")
        SargaSdkAdapter().use { adapter ->
            val providers = courseValue(adapter.bind(target))
            val request = blenderRenderRequest(target, savedBlenderScene(providers.artefacts, target))
            val reversed = sdkTerminal(providers.media.render(request.copy(firstFrame = 1))) as Result.Failure
            assertEquals("media.range", reversed.diagnostics.single().code)
            val unreviewed =
                providers.media
                    .render(request)
                    .events()
                    .use { it.toList().last() }
            assertEquals(OperationPhase.FAILED, unreviewed.phase)
            assertEquals("media.render-settings", (unreviewed.terminal as Result.Failure).diagnostics.single().code)
            assertTrue(unreviewed.outputs.isEmpty())
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "SARGA_BLENDER_RENDER_PROJECT", matches = ".+")
    @EnabledIfEnvironmentVariable(named = "SARGA_BLENDER_RENDER_SOURCE_RECEIPT", matches = ".+")
    fun discoversAndReviewsTheExactSavedBlenderRenderRange() {
        val target = blenderTarget("blender-range-review")
        SargaSdkAdapter().use { adapter ->
            val providers = courseValue(adapter.bind(target))
            val scene = savedBlenderScene(providers.artefacts, target)
            val opened = courseValue(providers.artefacts.open(scene))
            verifyRangeDiscovery(
                providers.media,
                blenderRenderRequest(target, scene),
                opened.metadata.getValue("workflowGraphRevision"),
            )
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "SARGA_BLENDER_RENDER_PROJECT", matches = ".+")
    @EnabledIfEnvironmentVariable(named = "SARGA_BLENDER_RENDER_OUTPUT_RECEIPT", matches = ".+")
    fun previewsAndReviewsOnlyTheExactSavedBlenderProduct() {
        val target = blenderTarget("blender-frame-review")
        val receiptId = checkNotNull(System.getenv("SARGA_BLENDER_RENDER_OUTPUT_RECEIPT"))
        SargaSdkAdapter().use { adapter ->
            val providers = courseValue(adapter.bind(target))
            val query = ArtefactQuery(target, "sarga.blender.rendered-frame-files", null, null)
            val source =
                courseValue(
                    providers.artefacts.browse(query),
                ).items.single { it.ref.receiptId == receiptId }.ref
            val link =
                PresentationReceiptRef(StoryboardReceiptOwner.SDK, target.workspace.root, receiptId, source.identity)
            val saved = courseValue(adapter.openStoryboardSdkReceipt(target, link))
            assertEquals(source, saved)
            val otherDigest = if (link.digest.startsWith("0")) "1".repeat(64) else "0".repeat(64)
            val inventory = providers.artefacts.open(source.copy(identity = otherDigest)) as Result.Failure
            val rejected = adapter.openStoryboardSdkReceipt(target, link.copy(digest = otherDigest)) as Result.Failure
            assertEquals(inventory.diagnostics.map { it.code }, rejected.diagnostics.map { it.code })
            val frame = SavedMediaFrame("main", "sarga.blender.render-tool", 0, "main")
            val request = MediaRequest(target, source, null, null, null, null, null, savedFrame = frame)
            val view = courseValue(providers.media.preview(request))
            val image = checkNotNull(view.preview)
            val path = Path.of(image.uri)
            assertEquals(source, view.source)
            assertTrue(path.startsWith(Path.of(source.uri)))
            assertEquals(image.identity, sdkFixtureDigest(path))
            val png = checkNotNull(ImageIO.read(path.toFile()))
            assertTrue(png.width > 0 && png.height > 0)

            val plane = frame.copy(pass = "beauty", product = "beauty")
            val differentProduct = providers.media.preview(request.copy(savedFrame = plane)) as Result.Failure
            assertEquals("RENDER_PRODUCT_REQUIRED", differentProduct.diagnostics.single().code)
            val absentFrame =
                providers.media.preview(
                    request.copy(savedFrame = frame.copy(ordinal = 99L)),
                ) as Result.Failure
            assertEquals("RENDER_FRAME_ORDINAL", absentFrame.diagnostics.single().code)

            val selected = MediaHandoffSelection(source, frame)
            val plan = courseValue(providers.media.mediaHandoff(selected))
            assertEquals(selected, plan.selection)
            assertEquals("png", plan.format)
            val review = checkNotNull(plan.review)
            val grant = ActionGrant(target.workspace, "media.open-native", true, target.graphFingerprint, "saved frame")
            val direct = providers.media.openNative(source, grant) as Result.Failure
            assertEquals("media.handoff-review", direct.diagnostics.single().code)
            val stale = plan.copy(review = review.copy(planRevision = "stale-${review.planRevision}"))
            val handoff = providers.media.openMedia(ReviewedMediaHandoff(stale, grant)) as Result.Failure
            assertEquals("media.handoff-review", handoff.diagnostics.single().code)
        }
    }

    private fun verifyRangeDiscovery(
        media: SdkMediaAccess,
        request: MediaRequest,
        revision: String,
    ) {
        val premature = media.renderOptions(request) as Result.Failure
        assertEquals("media.render-selection", premature.diagnostics.single().code)
        val selection = request.copy(variant = null, firstFrame = null, lastFrame = null, grant = null)
        when (val options = media.renderOptions(selection)) {
            is Result.Success -> {
                val product = options.value.single { it.product == "main" && it.profile == "sarga.blender.render-tool" }
                assertEquals(revision, product.graphRevision)
                assertTrue("beauty" in product.planes)
                val frame = product.ranges.first().start
                val range = selection.copy(firstFrame = frame, lastFrame = frame, renderChoice = product)
                val reviewed = courseValue(media.renderOptions(range)).single()
                assertEquals(product, reviewed.copy(review = product.review))
                assertTrue(checkNotNull(reviewed.review).planRevision.isNotBlank())
            }

            is Result.Failure -> {
                val diagnostic = options.diagnostics.single()
                assertTrue("eaa2383971fc" in request.target.sdk, "${diagnostic.code}: ${diagnostic.message}")
                assertEquals("RENDER_OPTIONS_UNAVAILABLE", diagnostic.code)
                assertTrue(
                    diagnostic.message == "Render discovery cannot publish progress." ||
                        diagnostic.message.startsWith("pipeline :review-frame / stage render-review/render / :pl-"),
                    diagnostic.message,
                )
            }
        }
    }

    private fun savedBlenderScene(
        artefacts: SdkArtefactAccess,
        target: TargetRef,
    ): ArtefactRef {
        val receiptId = checkNotNull(System.getenv("SARGA_BLENDER_RENDER_SOURCE_RECEIPT"))
        val saved = ArtefactQuery(target, "sarga.blender.native-asset-bundle", null, null)
        return courseValue(artefacts.browse(saved)).items.single { it.ref.receiptId == receiptId }.ref
    }

    private fun blenderRenderRequest(
        target: TargetRef,
        scene: ArtefactRef,
    ): MediaRequest {
        val grant = ActionGrant(target.workspace, "media.render", true, target.graphFingerprint, "reviewed scene")
        return MediaRequest(target, scene, "beauty", 0, 0, null, grant)
    }

    private fun blenderTarget(id: String): TargetRef {
        val root = Path.of(checkNotNull(System.getenv("SARGA_BLENDER_RENDER_PROJECT"))).toRealPath()
        return TargetRef(
            WorkspaceRef(id, root.toUri(), 1L),
            ":",
            "main",
            checkNotNull(System.getenv("SARGA_SDK_EXECUTABLE")),
            sdkFixtureDigest(root.resolve("sarga.project.json")),
            SourceDialect.KOTLIN,
        )
    }
}
