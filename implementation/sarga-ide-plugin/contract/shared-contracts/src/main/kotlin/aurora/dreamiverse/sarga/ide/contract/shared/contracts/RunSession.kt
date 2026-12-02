package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Associates every launched role with one selected build, destination and operation. */
data class RunSession(
    val id: String,
    val launch: LaunchPlan,
    val roles: List<RunRef>,
    val phase: OperationPhase,
    val logs: List<ArtefactRef>,
    val liveLogs: List<Uri> = emptyList(),
)
