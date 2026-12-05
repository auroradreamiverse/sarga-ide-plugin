package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/**
 * Lists the build actions compatible with a selected SDK launch destination.
 *
 * @property target The current editor target.
 * @property destinationId The exact SDK destination selected for the run.
 */
data class DestinationBuildQuery(
    val target: TargetRef,
    val destinationId: String,
)
