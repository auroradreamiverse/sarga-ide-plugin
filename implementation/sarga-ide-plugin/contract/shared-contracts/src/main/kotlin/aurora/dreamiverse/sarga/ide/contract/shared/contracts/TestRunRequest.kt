package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Pins the selected cases, artefact and real launch destinations. */
data class TestRunRequest(
    val cases: List<TestCaseRef>,
    val build: ArtefactRef?,
    val destinations: List<RunDestination>,
    val grant: ActionGrant,
)
