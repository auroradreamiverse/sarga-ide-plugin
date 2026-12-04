package aurora.dreamiverse.sarga.ide.contract.shared.contracts

data class SavedFrameSelection(val passId: String, val profileId: String, val ordinal: Long, val productId: String? = null)

data class SavedMediaSelection(val source: ArtefactRef, val frame: SavedFrameSelection? = null)

data class SavedFrameView(
    val selection: SavedMediaSelection,
    val productId: String,
    val sourceFrame: Long,
    val content: Uri,
    val digest: String,
    val format: String,
    val clock: MediaTimebase,
    val tick: Long,
    val nativeFrame: Long?,
)

data class NativeMediaTool(val toolId: String, val profileId: String, val profileRevision: String)
data class MediaHandoffQuery(val selection: SavedMediaSelection, val toolProfileId: String? = null)

data class NativeMediaPlan(
    val query: MediaHandoffQuery,
    val format: String,
    val tools: List<NativeMediaTool>,
    val prerequisites: List<Diagnostic>,
    val reviewPlan: MediaRenderReview?,
)

data class ReviewedMediaOpen(val plan: NativeMediaPlan, val grant: ActionGrant)

interface MediaHandoffAccess {
    fun savedFrame(selection: SavedMediaSelection): Result<SavedFrameView> = mediaHandoffUnavailable()
    fun planMediaOpen(query: MediaHandoffQuery): Result<NativeMediaPlan> = mediaHandoffUnavailable()
    fun openReviewedMedia(request: ReviewedMediaOpen): Result<Uri> = mediaHandoffUnavailable()
}

private fun <T> mediaHandoffUnavailable(): Result<T> =
    Result.failure(listOf(Diagnostic("media.handoff-unavailable", "error", "Saved media handoff is unavailable.", null, null, null)))
