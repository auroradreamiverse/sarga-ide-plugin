package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/**
 * Selects authored build inputs.
 * @property target Current SDK target in the selected workspace.
 * @property itemId Exact registered producer.
 * @property measurements Explicit selections that override declared defaults.
 * @property runScope Present when reviewing execution rather than a compile-only build.
 */
data class BuildItemReviewQuery(
    val target: TargetRef,
    val itemId: String,
    val measurements: List<BuildMeasurementBinding> = emptyList(),
    val runScope: RunItemScope? = null,
)

/**
 * Optionally anchors a Run to a specific stage of a registered pipeline.
 * @property pipelineId Identity of the enclosing pipeline in the current hierarchy.
 * @property stageId Exact stage identity published by that pipeline.
 */
data class RunItemScope(
    val pipelineId: String? = null,
    val stageId: String? = null,
) {
    init {
        require((pipelineId == null) == (stageId == null))
    }
}

/**
 * Exact saved source and placement carried by a stage Run.
 * @property pipeline Registered pipeline that owns the stage.
 * @property source Current authored pipeline source and digest.
 * @property stage Reviewed stage with its declared predecessors.
 */
data class RunItemPlacement(
    val pipeline: BuildHierarchyItem,
    val source: SourceSpan,
    val stage: BuildHierarchyStage,
)

/**
 * Exact inputs presented before building.
 * @property query Request used to resolve the review again before execution.
 * @property item Registered producer and its declared outputs.
 * @property source Saved authored location and digest.
 * @property measurements Resolved measurement bindings and digests.
 * @property fingerprint Identity used to authorize this selection.
 * @property diagnostics Prerequisites preventing execution.
 * @property refreshScope Cache scope admitted by the reviewed public CLI action, when available.
 * @property placement Exact pipeline and stage for a step Run.
 * @property publicRun The installed public CLI can run the exact whole-item selector.
 */
data class BuildItemReview(
    val query: BuildItemReviewQuery,
    val item: BuildHierarchyItem,
    val source: SourceSpan,
    val measurements: List<BuildMeasurementBinding>,
    val fingerprint: String,
    val diagnostics: List<Diagnostic> = emptyList(),
    val refreshScope: Uri? = null,
    val placement: RunItemPlacement? = null,
    val publicRun: Boolean = false,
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
