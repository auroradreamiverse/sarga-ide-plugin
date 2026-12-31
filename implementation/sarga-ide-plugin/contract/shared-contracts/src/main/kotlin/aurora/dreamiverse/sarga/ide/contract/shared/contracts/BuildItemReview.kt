package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/**
 * Selects authored build inputs.
 * @property target Current SDK target in the selected workspace.
 * @property itemId Exact registered producer.
 * @property measurements Explicit selections that override declared defaults.
 */
data class BuildItemReviewQuery(
    val target: TargetRef,
    val itemId: String,
    val measurements: List<BuildMeasurementBinding> = emptyList(),
)

/**
 * Exact inputs presented before building.
 * @property query Request used to resolve the review again before execution.
 * @property item Registered producer and its declared outputs.
 * @property source Saved authored location and digest.
 * @property measurements Resolved measurement bindings and digests.
 * @property fingerprint Identity used to authorize this selection.
 * @property diagnostics Prerequisites preventing execution.
 * @property refreshScope Project cache scope admitted by the installed public compiler, when available.
 */
data class BuildItemReview(
    val query: BuildItemReviewQuery,
    val item: BuildHierarchyItem,
    val source: SourceSpan,
    val measurements: List<BuildMeasurementBinding>,
    val fingerprint: String,
    val diagnostics: List<Diagnostic> = emptyList(),
    val refreshScope: Uri? = null,
)

/** Supplies the current review for a registered producer. */
fun interface BuildItemReviewer {
    /** Resolves the selected producer or reports why it cannot be reviewed. */
    fun review(query: BuildItemReviewQuery): Result<BuildItemReview>

    companion object {
        /** Implementation for a provider with no review capability. */
        val Unavailable =
            BuildItemReviewer {
                Result.failure(
                    listOf(
                        Diagnostic(
                            "build.item-unavailable",
                            "error",
                            "This provider cannot review a build item.",
                            null,
                            null,
                            null,
                        ),
                    ),
                )
            }
    }
}
