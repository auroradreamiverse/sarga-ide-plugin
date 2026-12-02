package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Selects a typed debugger action and the target breakpoint, frame or expression. */
data class DebugCommand(
    val run: RunRef,
    val action: String,
    val frameId: String?,
    val breakpoint: BreakpointSpec?,
    val expression: String?,
    val scopeRevision: Long?,
    val sessionId: String,
)
