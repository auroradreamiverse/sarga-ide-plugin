package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Names a thread and frame with its native and authored locations and typed values. */
data class DebugFrame(
    val threadId: String,
    val frameId: String,
    val title: String,
    val native: SourceSpan?,
    val authored: SourceSpan?,
    val values: List<InspectionValue>,
    val mapping: DebugSourceMapping? = null,
)
