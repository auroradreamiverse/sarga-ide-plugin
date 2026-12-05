package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/**
 * Preserves an observed game fact and its position within the selected native run's log.
 *
 * @property topic The SDK's topic for the selected fact.
 * @property ordinal Position within the owning run's event stream.
 * @property entity Exact observed entity, when the provider identifies one.
 * @property values Named values reported by the provider for the fact.
 * @property source Source evidence reported for the fact.
 */
data class RuntimeGameRecord(
    val topic: String,
    val ordinal: Long,
    val entity: String?,
    val values: Map<String, String>,
    val source: DiagnosticLocation? = null,
)
