package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Connects one producer slot to a consumer slot with its declared contract. */
data class PipelineHandoff(
    val fromNode: String,
    val fromSlot: String,
    val toNode: String,
    val toSlot: String,
    val contract: String?,
)
