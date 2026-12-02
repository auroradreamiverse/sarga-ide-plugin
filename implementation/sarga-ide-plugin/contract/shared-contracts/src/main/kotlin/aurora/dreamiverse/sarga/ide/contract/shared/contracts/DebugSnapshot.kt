package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Returns the debugger capabilities, selected context and attributable values and events. */
data class DebugSnapshot(
    val run: RunRef,
    val mode: String,
    val revision: Long,
    val capabilities: CapabilitySet,
    val frames: List<DebugFrame>,
    val bindings: List<BreakpointBinding>,
    val events: List<GameplayEvent>,
    val diagnostics: List<Diagnostic>,
    val sessionId: String,
    val world: String? = null,
)
