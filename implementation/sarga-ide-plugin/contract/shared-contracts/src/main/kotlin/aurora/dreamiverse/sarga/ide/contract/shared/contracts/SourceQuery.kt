package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Requests a source analysis, navigation or editing action at the selected context. */
data class SourceQuery(
    val source: SourceSnapshot,
    val action: String,
    val offset: Int?,
    val selection: Range?,
    val text: String?,
    val cursor: String?,
)
