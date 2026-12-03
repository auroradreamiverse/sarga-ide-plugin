package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/**
 * Selects a typed debugger action and its native context.
 *
 * @property variablesReference Provider scope or expandable value handle for the current stop.
 */
data class DebugCommand(
    val run: RunRef,
    val action: String,
    val frameId: String?,
    val breakpoint: BreakpointSpec?,
    val expression: String?,
    val scopeRevision: Long?,
    val sessionId: String,
    val threadId: String? = null,
    val singleThread: Boolean? = null,
    val breakpointUpdate: BreakpointUpdate? = null,
    val steppingGranularity: String? = null,
    val variablesReference: String? = null,
)
