package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Pins the selected cases, artefact and real launch destinations. */
data class TestRunRequest(
    val cases: List<TestCaseRef>,
    val build: ArtefactRef?,
    val destinations: List<RunDestination>,
    val grant: ActionGrant,
    /** Selected SDK evidence mode for a native test. */
    val mode: String? = null,
    /** Roles selected from the SDK catalogue. */
    val roleIds: List<String> = emptyList(),
    val choiceIds: List<String> = emptyList(),
)
