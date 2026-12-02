package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Reports an attributable gameplay observation for the selected run and role. */
data class GameplayEvent(
    val run: RunRef,
    val sequence: Long,
    val kind: String,
    val entity: String?,
    val values: List<InspectionValue>,
    val source: SourceSpan?,
)
