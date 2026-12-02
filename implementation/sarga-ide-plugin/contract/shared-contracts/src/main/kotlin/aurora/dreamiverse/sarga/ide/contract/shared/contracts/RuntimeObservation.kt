package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Associates inspected values and effective settings with the live or recorded context. */
data class RuntimeObservation(
    val run: RunRef,
    val world: String?,
    val mode: String,
    val sequence: Long,
    val values: List<InspectionValue>,
    val entity: String? = null,
    val settings: Map<String, String> = emptyMap(),
)
