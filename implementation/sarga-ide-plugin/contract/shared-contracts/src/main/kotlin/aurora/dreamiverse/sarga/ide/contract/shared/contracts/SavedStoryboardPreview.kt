package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/**
 * Carries the saved preview and the exact evidence needed to reopen it.
 *
 * @property boardId Source board identity.
 * @property boardRevision Board revision used for production.
 * @property entryId Exact originating entry.
 * @property shotId Originating shot when the preview belongs to a shot.
 * @property sourceRefs Authored source references reported by the SDK.
 * @property content Digest-pinned preview content.
 * @property actionRevision Revision of the reviewed production action.
 * @property profileId Production profile chosen for the preview.
 * @property profileRevision Revision of that profile during production.
 * @property effectiveSettings SDK-reported settings used to produce the preview.
 * @property operationId Operation that produced the retained preview.
 * @property availability Current availability reported by the SDK.
 * @property timebase Native media clock when available.
 * @property ranges Intervals retained on that media clock.
 */
data class SavedStoryboardPreview(
    val boardId: String,
    val boardRevision: String,
    val entryId: String,
    val shotId: String?,
    val sourceRefs: List<Uri>,
    val content: StoryboardPreviewContent,
    val actionRevision: String,
    val profileId: String,
    val profileRevision: String,
    val effectiveSettings: Map<String, String>,
    val operationId: String,
    val availability: String,
    val timebase: MediaTimebase? = null,
    val ranges: List<MediaRange> = emptyList(),
)

/**
 * Identifies the exact saved content or an SDK-owned receipt.
 *
 * @property uri Content location published by the SDK.
 * @property digest Expected digest for the byte stream.
 * @property receiptId Retained receipt used for verification when published.
 * @property format SDK format tag for that receipt.
 */
data class StoryboardPreviewContent(
    val uri: Uri,
    val digest: String,
    val receiptId: String? = null,
    val format: String? = null,
    /** Durable reference used to acquire a new view or SDK media grant. */
    val receipt: PresentationReceiptRef? = null,
) {
    init {
        require(receipt == null || (digest == receipt.digest && (receiptId == null || receiptId == receipt.receiptId)))
    }
}
