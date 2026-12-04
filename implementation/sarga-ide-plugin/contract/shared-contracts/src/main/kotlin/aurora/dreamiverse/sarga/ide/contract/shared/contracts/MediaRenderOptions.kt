package aurora.dreamiverse.sarga.ide.contract.shared.contracts

data class MediaRenderOptionsQuery(
    val target: TargetRef,
    val source: ArtefactRef,
    val selection: MediaRenderOptionSelection? = null,
    val cursor: String? = null,
    val limit: Int = 50,
) {
    init { require(limit in 1..100) }
}

data class MediaRenderOptionSelection(val optionId: String, val optionRevision: String, val ranges: List<MediaRange>)

data class MediaRenderReview(val planId: String, val planRevision: String)

data class MediaRenderOption(
    val optionId: String,
    val optionRevision: String,
    val sourceReceiptId: String,
    val sourceDigest: String,
    val graphRevision: String,
    val inputRevision: String,
    val passId: String,
    val productId: String?,
    val planes: List<String>,
    val profileId: String,
    val profileRevision: String,
    val clock: MediaTimebase,
    val allowedRanges: List<MediaRange>,
    val formats: List<String>,
    val prerequisites: List<Diagnostic>,
    val reviewPlan: MediaRenderReview?,
)
