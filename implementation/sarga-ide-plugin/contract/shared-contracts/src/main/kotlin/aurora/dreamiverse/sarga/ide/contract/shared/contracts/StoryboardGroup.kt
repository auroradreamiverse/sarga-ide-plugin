package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Preserves a board's authored grouping and its ordered editorial entry IDs. */
data class StoryboardGroup(
    val id: String,
    val title: String,
    val parent: String?,
    val entries: List<String>,
    val description: String,
)
