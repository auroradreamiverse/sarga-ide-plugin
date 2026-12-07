package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/**
 * Identifies an authored storyboard and the source it describes.
 *
 * @property id Exact catalogue ID, qualified for a Presentation board.
 * @property kind Registered storyboard type.
 * @property subject Authored subject identity.
 * @property library Providing catalogue library.
 * @property sourceKind SDK source category.
 * @property source Local authored document URI when provided.
 * @property sourceDigest SDK digest of that authored document.
 * @property timelineDigest SDK timeline content identity.
 * @property profileDigest SDK playback profile identity.
 */
data class StoryboardIdentity(
    val id: String,
    val kind: String,
    val subject: String,
    val library: String?,
    val sourceKind: String,
    val source: Uri?,
    val sourceDigest: String?,
    val timelineDigest: String?,
    val profileDigest: String?,
)
