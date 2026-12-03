package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Provides compatible run destinations for the selected target or build. */
fun interface RunDestinationAccess {
    /** Lists the destinations offered by the installed SDK for the selection. */
    fun destinationOptions(query: RunDestinationQuery): Result<List<RunDestination>>
}
