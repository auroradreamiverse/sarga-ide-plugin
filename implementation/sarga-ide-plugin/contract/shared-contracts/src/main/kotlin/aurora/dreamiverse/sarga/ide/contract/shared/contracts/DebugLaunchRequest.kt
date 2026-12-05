package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/**
 * Starts an exact saved launch at its native debugger configuration stop.
 *
 * @property launch The reviewed build, entry, role and destination to start.
 * @property grant Separate authorization for the interactive debugger launch.
 */
data class DebugLaunchRequest(
    val launch: LaunchRequest,
    val grant: ActionGrant,
)
