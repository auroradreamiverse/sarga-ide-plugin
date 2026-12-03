package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/**
 * Returns the debugger capabilities, selected context and attributable values and events.
 *
 * @property checkpoint The latest ordered event from the SDK debugger.
 * @property scopes Native scopes returned for the requested frame at this revision.
 * @property variables Native values returned for the requested scope or expandable value.
 */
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
    val threads: List<DebugThread> = emptyList(),
    val evaluation: InspectionValue? = null,
    val stoppedThreadId: String? = null,
    val stopReason: String? = null,
    val allThreadsStopped: Boolean? = null,
    val exitCode: Int? = null,
    val checkpoint: DebugCheckpoint? = null,
    val scopes: List<DebugScope> = emptyList(),
    val variables: List<InspectionValue> = emptyList(),
)
