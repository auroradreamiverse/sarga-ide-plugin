package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/**
 * Reports the actual binding or the reason a breakpoint remains pending.
 *
 * @property authored Saved location of an admitted authored or Blueprint breakpoint.
 * @property sourceEvidence Provider identity for the bound native input or Blueprint node.
 */
data class BreakpointBinding(
    val spec: BreakpointSpec,
    val state: String,
    val native: SourceSpan?,
    val diagnostic: Diagnostic?,
    val mapping: DebugSourceMapping? = null,
    val authored: SourceSpan? = null,
    val sourceEvidence: DebugSourceEvidence? = null,
)
