package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** A durable saved output tied to the exact board, entry and producing operation. */
data class SavedStoryboardPreview(
    val content: ArtefactRef,
    val boardRevision: String,
    val entryId: String,
    val shotId: String?,
    val sourceRefs: List<Uri>,
    val effectiveSettings: Map<String, String>,
    val profileId: String,
    val profileRevision: String,
    val timeline: MediaTimebase?,
    val ranges: List<MediaRange>,
    val actionRevision: String,
    val operationId: String,
    val availability: String,
)
