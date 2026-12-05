package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/**
 * Identifies the SDK-reviewed capture choice for an exact observation and optional frame.
 *
 * @property id Identifies the provider's capture procedure.
 * @property format The receipt format returned by the procedure.
 * @property selectionMode Whether the capture needs a live run or a retained observation.
 * @property state The provider's availability decision.
 * @property reviewRevision Revision authorizing the exact selected capture.
 * @property prerequisites Diagnostics explaining why the procedure is unavailable.
 * @property frame The reviewed frame, when a frame index was selected.
 */
data class RuntimeCaptureOption(
    val id: String,
    val format: String,
    val selectionMode: String,
    val state: String,
    val reviewRevision: String?,
    val prerequisites: List<Diagnostic>,
    val frame: Long? = null,
)
