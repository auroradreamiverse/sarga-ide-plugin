package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Reopens retained runtime traces through the selected native profiler. */
interface RuntimeInsightsAccess {
    /** Opens the exact saved trace after verifying its receipt and approval. */
    fun openSavedInsights(
        ref: ArtefactRef,
        grant: ActionGrant,
    ): Result<Uri>
}
