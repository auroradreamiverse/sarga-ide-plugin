package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/**
 * Selects a role, world and supported set of live visual properties.
 *
 * @property recordedReceiptId The saved SDK trace to inspect, when selected.
 */
data class InspectionQuery(
    val run: RunRef,
    val world: String?,
    val entity: String?,
    val topics: Set<String>,
    val observedAt: Long?,
    val recordedReceiptId: String? = null,
)
