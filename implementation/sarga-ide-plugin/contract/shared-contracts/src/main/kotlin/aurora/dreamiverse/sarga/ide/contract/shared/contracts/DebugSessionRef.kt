package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Identifies the debugger binding for one exact running build and role. */
data class DebugSessionRef(val run: RunRef, val sessionId: String)
