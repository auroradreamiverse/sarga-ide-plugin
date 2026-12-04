package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/**
 * Selects a versioned, read-only view over the exact bytes covered by the SDK receipt.
 *
 * @property ref The exact saved output selected in the editor.
 * @property kind The projection ID used by the SDK.
 * @property version The supported SDK projection schema.
 * @property cursor The continuation returned for this projection.
 * @property limit The selected page size, between one and 100.
 */
data class ArtefactProjectionQuery(
    val ref: ArtefactRef,
    val kind: String,
    val version: Int = 1,
    val cursor: String? = null,
    val limit: Int? = null,
)

/**
 * Records one versioned page of SDK inspection results.
 *
 * @property kind The projection ID returned by the SDK.
 * @property version The projection schema verified against the request.
 * @property revision The SDK revision of the inspected projection.
 * @property items The SDK records on this page, in order.
 * @property nextCursor The continuation for this projection revision.
 */
data class ArtefactProjection(
    val kind: String,
    val version: Int,
    val revision: String,
    val items: List<ArtefactProjectionItem>,
    val nextCursor: String?,
)

/**
 * Pairs the SDK's record fields with stable provenance and authored source references.
 *
 * @property id The SDK declaration, type, member or media identifier.
 * @property kind The SDK declaration, native entry or projection kind.
 * @property provenance Whether the SDK recorded or reconstructed this item.
 * @property authored The recorded authored references associated with the item.
 * @property relativeLocator The portable path of a verified native item, when available.
 * @property digest The SDK-reported digest of the item, when available.
 * @property relatedReceiptId The exact related SDK receipt ID, if supplied.
 * @property attributes The additional SDK fields retained for this item kind.
 * @property members The public JVM API signatures, in SDK order.
 */
data class ArtefactProjectionItem(
    val id: String,
    val kind: String,
    val provenance: String,
    val authored: List<ArtefactAuthoredReference>,
    val relativeLocator: String? = null,
    val digest: String? = null,
    val relatedReceiptId: String? = null,
    val attributes: Map<String, String> = emptyMap(),
    val members: List<String> = emptyList(),
)

/**
 * Names an authored source with the native provider's original revision and coordinates.
 *
 * @property uri The original authored source URI.
 * @property revision The associated SDK source revision, when known.
 * @property line The original one-based source line.
 * @property column The original one-based source column.
 * @property range The original zero-based UTF-16 source range, when known.
 */
data class ArtefactAuthoredReference(
    val uri: Uri,
    val revision: String?,
    val line: Int?,
    val column: Int?,
    val range: ArtefactSourceRange?,
)

/**
 * Retains the SDK's zero-based UTF-16 line and character coordinates.
 *
 * @property startLine The first line of the range.
 * @property startCharacter The first UTF-16 character offset.
 * @property endLine The line at the end of the range.
 * @property endCharacter The exclusive UTF-16 character offset at the end.
 */
data class ArtefactSourceRange(
    val startLine: Int,
    val startCharacter: Int,
    val endLine: Int,
    val endCharacter: Int,
)
