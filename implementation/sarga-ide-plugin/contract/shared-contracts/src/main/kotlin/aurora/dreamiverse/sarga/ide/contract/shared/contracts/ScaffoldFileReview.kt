package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/**
 * Captures the expected contents of a file before and after the SDK applies the plan.
 *
 * @property path The absolute URI displayed to the user.
 * @property before The expected current digest or null for a new file.
 * @property after The digest of the bytes the SDK will publish.
 */
data class ScaffoldFileReview(
    val path: Uri,
    val before: FileHash?,
    val after: FileHash,
)
