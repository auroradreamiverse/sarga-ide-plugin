package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/**
 * Reports one ordered SDK observation for the selected run and role.
 *
 * @property sequence The SDK checkpoint sequence within this session.
 * @property kind The event kind reported by Sarga.
 * @property boundary The SDK boundary that emitted the checkpoint.
 * @property stage The owning stage, when supplied.
 * @property invocation The selected entry or invocation, when supplied.
 * @property phase The recorded phase, when supplied.
 * @property sources The source evidence published with this checkpoint.
 */
data class DebugCheckpoint(
    val sequence: Long,
    val kind: String,
    val boundary: String,
    val stage: String?,
    val invocation: String?,
    val phase: String?,
    val sources: List<DebugSourceEvidence>,
)
