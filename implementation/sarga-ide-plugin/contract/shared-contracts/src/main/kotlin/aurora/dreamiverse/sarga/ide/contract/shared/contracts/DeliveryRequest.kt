package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/**
 * Selects the exact artefacts to present for a destination.
 *
 * @property actionId The selected action when the channel offers an explicit choice.
 */
data class DeliveryRequest(
    val target: TargetRef,
    val channelId: String,
    val outputs: List<ArtefactRef>,
    val actionId: String? = null,
)
