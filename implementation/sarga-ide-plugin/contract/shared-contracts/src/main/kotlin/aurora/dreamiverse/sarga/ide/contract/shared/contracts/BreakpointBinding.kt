package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Reports the actual binding or the reason a breakpoint remains pending. */
data class BreakpointBinding(
    val spec: BreakpointSpec,
    val state: String,
    val native: SourceSpan?,
    val diagnostic: Diagnostic?,
    val mapping: DebugSourceMapping? = null,
)
