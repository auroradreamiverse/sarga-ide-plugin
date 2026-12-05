package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Combines a selected build request with the corresponding launch destination and inputs. */
data class BuildRunRequest(
    val build: BuildRequest,
    val launch: LaunchRequest,
    val debugGrant: ActionGrant? = null,
)
