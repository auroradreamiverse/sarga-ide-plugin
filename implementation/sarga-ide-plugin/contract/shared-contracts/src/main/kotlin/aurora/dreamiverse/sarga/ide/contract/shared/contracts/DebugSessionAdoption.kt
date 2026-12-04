package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/**
 * Transfers editor controls for a live configuration stop without changing the SDK owner.
 *
 * @property snapshot The SDK's initial debugger snapshot for the reviewed launch.
 * @property grant The original authorization for the configuration-stop launch.
 */
data class DebugSessionAdoption(
    val snapshot: DebugSnapshot,
    val grant: ActionGrant,
)

/** Adopts the existing configuration stop from an editor-owned launch. */
interface DebugSessionAccess {
    /** Verifies an approved configuration stop against the running SDK session. */
    fun adopt(request: DebugSessionAdoption): Operation<DebugSnapshot>
}
