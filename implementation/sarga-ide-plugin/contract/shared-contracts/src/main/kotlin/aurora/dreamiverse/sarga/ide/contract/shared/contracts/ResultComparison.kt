package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Selects compatible source evidence and the requested comparison view. */
data class ResultComparison(
    val before: ArtefactRef,
    val after: ArtefactRef,
    val kind: String,
)
