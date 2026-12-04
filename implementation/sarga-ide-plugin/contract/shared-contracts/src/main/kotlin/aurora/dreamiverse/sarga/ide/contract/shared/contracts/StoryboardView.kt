package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/**
 * Carries an exact board revision with ordered shots and associated output references.
 *
 * @property sdkIdentity The selected SDK catalogue's board and authored source identity.
 */
data class StoryboardView(
    val board: ArtefactRef,
    val title: String,
    val revision: String,
    val shots: List<StoryboardShot>,
    val outputs: List<ArtefactRef>,
    val groups: List<StoryboardGroup> = emptyList(),
    val diagnostics: List<Diagnostic> = emptyList(),
    val sdkIdentity: StoryboardIdentity? = null,
    val timingSelection: BoardTimingSelection? = null,
    val savedPreviews: List<SavedStoryboardPreview> = emptyList(),
)
