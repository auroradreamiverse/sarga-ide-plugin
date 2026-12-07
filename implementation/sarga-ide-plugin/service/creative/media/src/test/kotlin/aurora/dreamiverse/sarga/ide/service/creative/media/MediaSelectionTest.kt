package aurora.dreamiverse.sarga.ide.service.creative.media

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CapabilitySet
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaHandoffPlan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaHandoffSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaHandoffTool
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaRange
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaRenderChoice
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaReview
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaTimebase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RenderResult
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ReviewedMediaHandoff
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SavedMediaFrame
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkMediaAccess
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.awt.image.BufferedImage
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.time.Duration
import java.util.HexFormat
import javax.imageio.ImageIO

class MediaSelectionTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun refusesToPreviewUnscopedSelectionsBeforeCallingTheProvider() {
        val request = request()
        val service = MediaService(BoundaryReplies())
        val source = request.source
        val invalids =
            listOf(
                request.copy(source = source.copy(target = null)),
                request.copy(source = source.copy(uri = URI.create("review.png"))),
                request.copy(source = source.copy(identity = "")),
                request.copy(source = source.copy(format = "")),
                request.copy(source = source.copy(target = request.target.copy(target = "archive"))),
                request.copy(variant = " "),
                request.copy(profile = ""),
                request.copy(time = Duration.ofSeconds(-1)),
                request.copy(lastFrame = 2),
                request.copy(firstFrame = 0),
                request.copy(firstFrame = -1, lastFrame = 2),
                request.copy(firstFrame = 2, lastFrame = 1),
                request.copy(firstFrame = 0, lastFrame = Long.MAX_VALUE),
            )
        for (invalid in invalids) assertEquals("media.selection", failure(service.preview(invalid)))
    }

    @Test
    fun preservesExactSdkErrorsForExplicitSelectionsAndFallsBackOnlyForLocalMedia() {
        val request = request()
        val unsupported =
            mediaFailure("sdk.unsupported", "The installed SDK has no typed preview for this media selection.")
        val service = MediaService(BoundaryReplies(preview = unsupported))
        val preview = value(service.preview(request))
        assertEquals(request.source, preview.preview)
        assertEquals("image", preview.kind)
        val remote = request.copy(source = request.source.copy(uri = URI.create("https://example.invalid/review.png")))
        val variants =
            listOf(
                request.copy(variant = "depth"),
                request.copy(profile = "review"),
                request.copy(firstFrame = 0, lastFrame = 0),
                remote,
            )
        for (choice in variants) assertEquals(unsupported, service.preview(choice))
        val emptyFailure = Result.Failure(emptyList())
        assertEquals(emptyFailure, MediaService(BoundaryReplies(preview = emptyFailure)).preview(request))
        val stale = mediaFailure("RECEIPT_CHANGED", "The saved preview has changed.")
        assertEquals(stale, MediaService(BoundaryReplies(preview = stale)).preview(request))
    }

    @Test
    fun rejectsInvalidNativeViewsAndPreviewsFromOtherReceipts() {
        val request = request()
        val view = view(request.source)
        val source = request.source
        val otherTarget = request.target.copy(target = "previous")
        val invalids =
            listOf(
                view.copy(source = source.copy(target = null)),
                view.copy(source = source.copy(identity = "")),
                view.copy(source = source.copy(identity = "previous-revision")),
                view.copy(kind = ""),
                view.copy(capabilities = view.capabilities.copy(revision = "")),
                view.copy(duration = Duration.ofSeconds(-1)),
                view.copy(resource = URI.create("relative.png")),
                view.copy(position = Duration.ofSeconds(-1)),
                view.copy(position = Duration.ofSeconds(2)),
                view.copy(duration = null, position = Duration.ZERO),
                view.copy(preview = source.copy(format = "")),
                view.copy(preview = source.copy(target = otherTarget)),
                view.copy(preview = source.copy(uri = root.resolve("other.png").toUri())),
                view.copy(variants = listOf(source.copy(identity = ""))),
                view.copy(variants = listOf(source.copy(target = otherTarget))),
                view.copy(variant = "colour"),
            )
        for (invalid in invalids) {
            val service = MediaService(BoundaryReplies(preview = Result.Success(invalid)))
            assertEquals("media.selection", failure(service.preview(request)))
        }
        val service = MediaService(BoundaryReplies(preview = Result.Success(view)))
        assertEquals("media.selection", failure(service.preview(request.copy(profile = "archive"))))
        assertEquals("media.selection", failure(service.seek(view.copy(kind = ""), Duration.ZERO)))
        assertEquals("media.selection", failure(service.compare(view, view.copy(kind = ""))))
        assertEquals("media.selection", failure(service.compare(view.copy(kind = ""), view)))
        assertEquals(view, value(service.preview(request.copy(profile = "review", time = Duration.ZERO))))
        assertEquals(
            view.copy(position = Duration.ofMillis(250)),
            value(service.preview(request.copy(time = Duration.ofMillis(250)))),
        )
        assertEquals("media.seek-range", failure(service.seek(view, Duration.ofSeconds(2))))
    }

    @Test
    fun requiresExactApprovalBeforeAReviewedRenderOrNativeHandoff() {
        val request = request()
        val target = request.target
        val source = request.source
        val approval = ActionGrant(target.workspace, "media.render", true, target.graphFingerprint, "selected")
        val service = MediaService(BoundaryReplies())
        val denied =
            listOf(
                null,
                approval.copy(trusted = false),
                approval.copy(action = "media.open-native"),
                approval.copy(workspace = target.workspace.copy(revision = 2)),
                approval.copy(selectionFingerprint = " "),
                approval.copy(selectionFingerprint = "prior-graph"),
                approval.copy(confirmation = ""),
            )
        for (grant in denied) {
            val operation = service.render(request.copy(grant = grant))
            val event = operation.events().use { it.toList().single() }
            assertEquals(operation.id, event.operationId)
            assertEquals("media.unapproved", failure(checkNotNull(event.terminal)))
            assertEquals(Result.Success(Unit), operation.cancel())
        }
        val open = approval.copy(action = "media.open-native")
        assertEquals("media.selection", failure(service.openNative(source.copy(target = null), open)))
        assertEquals("media.selection", failure(service.openNative(source.copy(identity = ""), open)))
        assertEquals("media.unapproved", failure(service.openNative(source, approval)))
        val unavailable = mediaFailure("sdk.unsupported", "Native handoff is unavailable.")
        assertEquals(unavailable, MediaService(BoundaryReplies(handoff = unavailable)).openNative(source, open))
        val relative = MediaService(BoundaryReplies(handoff = Result.Success(URI.create("relative.blend"))))
        assertEquals("media.handoff", failure(relative.openNative(source, open)))
    }

    @Test
    fun keepsNativeHandoffBoundToItsVerifiedFrameAndSingleQualifiedTool() {
        val request = request()
        val target = request.target
        val approval = ActionGrant(target.workspace, "media.open-native", true, target.graphFingerprint, "Open Harbour")
        val selection = MediaHandoffSelection(request.source, SavedMediaFrame("main", "review", 0, "main"))
        val tool = MediaHandoffTool("preview", "macos.preview", "qualified-1")
        val plan =
            MediaHandoffPlan(selection, "png", listOf(tool), emptyList(), MediaReview("harbour-handoff", "verified"))
        val service = MediaService(BoundaryReplies(handoff = Result.success(request.source.uri), handoffPlan = plan))
        assertEquals(Result.success(plan), service.mediaHandoff(selection))
        assertEquals(Result.success(request.source.uri), service.openMedia(ReviewedMediaHandoff(plan, approval)))
        assertEquals(Result.success(request.source.uri), service.openNative(request.source, approval))

        assertEquals(
            "media.selection",
            failure(service.mediaHandoff(selection.copy(source = request.source.copy(target = null)))),
        )
        val noFrame = selection.copy(frame = null)
        assertEquals(
            "media.selection",
            failure(service.mediaHandoff(noFrame.copy(source = request.source.copy(format = "")))),
        )
        assertEquals(Result.success(plan.copy(selection = noFrame)), service.mediaHandoff(noFrame))
        assertEquals(
            "media.unapproved",
            failure(service.openMedia(ReviewedMediaHandoff(plan, approval.copy(trusted = false)))),
        )
        for (incomplete in listOf(
            plan.copy(review = null),
            plan.copy(tools = emptyList()),
            plan.copy(prerequisites = listOf(mediaDiagnostic("tool.unavailable", "Preview is unavailable."))),
        )) {
            assertEquals("media.handoff-review", failure(service.openMedia(ReviewedMediaHandoff(incomplete, approval))))
        }
        val detached = plan.copy(selection = selection.copy(source = request.source.copy(target = null)))
        assertEquals("media.selection", failure(service.openMedia(ReviewedMediaHandoff(detached, approval))))
        val unavailable = MediaService()
        val failures =
            listOf(
                unavailable.mediaHandoff(selection),
                unavailable.openMedia(ReviewedMediaHandoff(plan, approval)),
                unavailable.openNative(request.source, approval),
            )
        for (result in failures) assertEquals("media.sdk-unavailable", failure(result))
    }

    @Test
    fun reviewsOnlyEligibleRenderRangesAndPreservesTheNativeStalePlanResult() {
        val request = request()
        val target = request.target
        val grant = ActionGrant(target.workspace, "media.render", true, target.graphFingerprint, "Render Harbour")
        val choice =
            MediaRenderChoice(
                "main",
                "review-1",
                target.graphFingerprint,
                "scene-1",
                "main",
                "main",
                listOf("beauty"),
                "review",
                "render-1",
                MediaTimebase("scene-1", "frames", 1, 24),
                listOf(MediaRange("frames", -1, 3)),
                listOf("png"),
                emptyList(),
                MediaReview("range", "review-1"),
            )
        val selected = request.copy(firstFrame = -1, lastFrame = 2, renderChoice = choice, grant = grant)
        val stale = mediaFailure("RENDER_PLAN_STALE", "The saved scene changed after review.")
        val service = MediaService(BoundaryReplies(choices = listOf(choice), renderFailure = stale))
        assertEquals(Result.success(listOf(choice)), service.renderOptions(request))
        assertEquals(Result.success(listOf(choice)), service.renderOptions(selected))
        assertEquals(stale, terminal(service.render(selected)))
        assertEquals("media.sdk-unavailable", failure(MediaService().renderOptions(selected)))
        assertEquals("media.sdk-unavailable", failure(terminal(MediaService().render(selected))))
        val invalids =
            listOf(
                selected.copy(lastFrame = null),
                selected.copy(lastFrame = -2),
                selected.copy(renderChoice = null),
                selected.copy(savedFrame = SavedMediaFrame("main", "review", 0, "main")),
                selected.copy(source = request.source.copy(identity = "")),
            )
        for (invalid in invalids) {
            assertEquals("media.selection", failure(service.renderOptions(invalid)))
            assertEquals("media.selection", failure(terminal(service.render(invalid))))
        }
    }

    private fun terminal(operation: Operation<RenderResult>): Result<RenderResult> =
        operation.events().use { checkNotNull(it.toList().last().terminal) }

    private fun request(): MediaRequest {
        val target =
            TargetRef(
                WorkspaceRef("review", root.toUri(), 1),
                ":",
                "visuals",
                "sarga",
                "current-graph",
                SourceDialect.KOTLIN,
            )
        val file = root.resolve("harbour.png")
        ImageIO.write(BufferedImage(5, 6, BufferedImage.TYPE_INT_RGB), "png", file.toFile())
        val digest = MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file))
        val source = ArtefactRef(file.toUri(), "png", HexFormat.of().formatHex(digest), target, null, null)
        return MediaRequest(target, source, null, null, null, null, null)
    }

    private fun view(source: ArtefactRef): MediaView =
        MediaView(
            source,
            source.uri,
            "image",
            CapabilitySet(setOf("seek"), emptyMap(), "native-revision"),
            Duration.ofSeconds(1),
            "24/1",
            emptyList(),
            emptyList(),
            Duration.ZERO,
            preview = source,
            profile = "review",
        )

    private fun failure(result: Result<*>): String =
        assertInstanceOf(Result.Failure::class.java, result).diagnostics.single().code

    private fun <T> value(result: Result<T>): T =
        when (result) {
            is Result.Success -> result.value
            is Result.Failure -> error(result.diagnostics.joinToString { it.message })
        }

    // The real SDK cannot return another selection or an invalid location on demand.
    private class BoundaryReplies(
        private val preview: Result<MediaView>? = null,
        private val handoff: Result<URI>? = null,
        private val handoffPlan: MediaHandoffPlan? = null,
        private val choices: List<MediaRenderChoice>? = null,
        private val renderFailure: Result.Failure? = null,
    ) : SdkMediaAccess {
        override fun preview(request: MediaRequest): Result<MediaView> = checkNotNull(preview)

        override fun render(request: MediaRequest): Operation<RenderResult> =
            MediaRenderOperation.rejected(checkNotNull(renderFailure))

        override fun renderOptions(request: MediaRequest) = Result.success(checkNotNull(choices))

        override fun mediaHandoff(selection: MediaHandoffSelection): Result<MediaHandoffPlan> {
            val planned = checkNotNull(handoffPlan)
            return Result.success(planned.copy(selection = selection))
        }

        override fun openMedia(request: ReviewedMediaHandoff) = checkNotNull(handoff)

        override fun openNative(
            asset: ArtefactRef,
            grant: ActionGrant,
        ): Result<URI> = checkNotNull(handoff)
    }
}
