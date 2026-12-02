package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Filters saved outputs by target, producer, format and continuation. */
data class ArtefactQuery(
    val target: TargetRef,
    val format: String?,
    val producer: String?,
    val cursor: String?,
)
