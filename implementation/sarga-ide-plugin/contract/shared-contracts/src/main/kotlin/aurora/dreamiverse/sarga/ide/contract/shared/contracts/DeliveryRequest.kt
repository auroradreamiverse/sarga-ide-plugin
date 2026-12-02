package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Selects the exact artefacts to present for a destination. */
data class DeliveryRequest(
    val target: TargetRef,
    val channelId: String,
    val outputs: List<ArtefactRef>,
)
