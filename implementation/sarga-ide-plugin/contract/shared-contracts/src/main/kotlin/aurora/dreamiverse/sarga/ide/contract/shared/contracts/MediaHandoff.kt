package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/**
 * Selects a saved bundle's exact frame and product. The ordinal is relative to that product.
 *
 * @property pass Exact saved pass in the frame bundle.
 * @property profile Profile that produced the saved frame.
 * @property ordinal Zero-based frame ordinal within the saved product.
 * @property product Saved product identity when required to distinguish products.
 */
data class SavedMediaFrame(
    val pass: String,
    val profile: String,
    val ordinal: Long,
    val product: String? = null,
)

/**
 * The retained source and optional frame to open in a qualified native application.
 *
 * @property source Retained media or frame bundle receipt.
 * @property frame Required for a frame from a saved bundle.
 */
data class MediaHandoffSelection(
    val source: ArtefactRef,
    val frame: SavedMediaFrame? = null,
)

/**
 * One native application and the revision checked by Sarga during review.
 *
 * @property id SDK-qualified application.
 * @property profile Tool profile selected for the handoff.
 * @property revision Revision of the reviewed native tool.
 */
data class MediaHandoffTool(
    val id: String,
    val profile: String,
    val revision: String,
)

/**
 * The source, native format, tool, and exact SDK review presented for approval.
 *
 * @property selection Exact requested receipt and optional frame.
 * @property format Native media format for the selected content.
 * @property tools Qualified application choices returned by the SDK.
 * @property prerequisites SDK diagnostics preventing review.
 * @property review SDK plan identity when an application is qualified.
 */
data class MediaHandoffPlan(
    val selection: MediaHandoffSelection,
    val format: String,
    val tools: List<MediaHandoffTool>,
    val prerequisites: List<Diagnostic>,
    val review: MediaReview?,
)

/**
 * Authorization for one reviewed media handoff.
 *
 * @property plan Media and tool plan presented before approval.
 * @property grant Explicit authorization for the native application.
 */
data class ReviewedMediaHandoff(
    val plan: MediaHandoffPlan,
    val grant: ActionGrant,
)
