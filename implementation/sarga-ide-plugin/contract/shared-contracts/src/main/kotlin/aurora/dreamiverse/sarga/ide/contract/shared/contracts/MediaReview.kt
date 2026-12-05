package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/**
 * SDK review identity for one exact media action.
 *
 * @property planId SDK-issued plan identity.
 * @property planRevision Exact approved plan revision.
 */
data class MediaReview(
    val planId: String,
    val planRevision: String,
)

/**
 * Product, planes, and render profile offered by the SDK for a retained source.
 *
 * @property id SDK render option identity.
 * @property revision Revision of this exact render option.
 * @property graphRevision Graph revision that produced the source.
 * @property inputRevision Reviewed source graph input revision.
 * @property pass Render pass identifier expected by the native operation.
 * @property product Declared render product when reported by the SDK.
 * @property planes Planes provided by the selected product.
 * @property profile Qualified native render profile.
 * @property profileRevision Selected render profile revision.
 * @property clock Clock for the advertised frame intervals.
 * @property ranges Available half-open frame intervals.
 * @property formats Declared native media encodings.
 * @property prerequisites SDK diagnostics for unavailable choices.
 * @property review Present after the SDK reviews the selected interval.
 */
data class MediaRenderChoice(
    val id: String,
    val revision: String,
    val graphRevision: String,
    val inputRevision: String,
    val pass: String,
    val product: String?,
    val planes: List<String>,
    val profile: String,
    val profileRevision: String,
    val clock: MediaTimebase,
    val ranges: List<MediaRange>,
    val formats: List<String>,
    val prerequisites: List<Diagnostic>,
    val review: MediaReview?,
)
