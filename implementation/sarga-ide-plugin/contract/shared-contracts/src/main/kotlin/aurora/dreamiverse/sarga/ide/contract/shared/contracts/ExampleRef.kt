package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Identifies editable source and optional runnable target and prerequisites. */
data class ExampleRef(
    val id: String,
    val target: TargetRef,
    val source: SourceSpan,
    val dialect: SourceDialect,
    val entry: String?,
    val prerequisites: List<Diagnostic>,
)
