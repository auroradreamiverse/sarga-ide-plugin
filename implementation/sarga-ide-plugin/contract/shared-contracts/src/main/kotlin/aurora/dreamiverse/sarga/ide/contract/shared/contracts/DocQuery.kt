package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Selects the target and document or search term and optional continuation. */
data class DocQuery(
    val target: TargetRef,
    val reference: String?,
    val search: String?,
    val cursor: String?,
)
