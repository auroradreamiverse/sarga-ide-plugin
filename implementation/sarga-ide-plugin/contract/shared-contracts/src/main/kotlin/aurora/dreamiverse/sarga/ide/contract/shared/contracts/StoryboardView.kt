package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Carries an exact board revision with ordered shots and associated output references. */
data class StoryboardView(
    val board: ArtefactRef,
    val title: String,
    val revision: String,
    val shots: List<StoryboardShot>,
    val outputs: List<ArtefactRef>,
    val groups: List<StoryboardGroup> = emptyList(),
    val diagnostics: List<Diagnostic> = emptyList(),
)
