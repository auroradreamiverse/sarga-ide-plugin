package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Identifies the exact running role and the required attach context. */
data class DebugRequest(
    val run: RunRef,
    val world: String?,
    val expectedBuild: String,
    val grant: ActionGrant? = null,
    val mode: String? = null,
)
