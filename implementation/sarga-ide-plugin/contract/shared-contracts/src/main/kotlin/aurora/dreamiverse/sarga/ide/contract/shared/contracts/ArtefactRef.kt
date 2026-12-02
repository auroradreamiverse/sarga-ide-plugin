package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Identifies a particular output and the operation that produced it. */
data class ArtefactRef(
    val uri: Uri,
    val format: String,
    val identity: String,
    val target: TargetRef?,
    val producer: String?,
    val source: SourceSpan?,
)
