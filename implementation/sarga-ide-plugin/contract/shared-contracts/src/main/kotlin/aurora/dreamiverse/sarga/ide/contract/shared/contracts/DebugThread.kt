package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Identifies a native runtime thread independently of the frames it currently exposes. */
data class DebugThread(val id: String, val name: String)
