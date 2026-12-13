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
    /** Exact SDK selection for the production clock and any resolved timing. */
    val timing: StoryboardTiming? = null,
    /** Whole-board previews reported by the SDK. */
    val savedPreviews: List<SavedStoryboardPreview> = emptyList(),
    /** Verified authored cover image, separate from produced media. */
    val thumbnail: ArtefactRef? = null,
    /** Authored board description, when present in the SDK catalogue. */
    val description: String? = null,
    /** Workspace-scoped selection supplied by the standalone Presentation host. */
    val presentationBoard: PresentationBoardRef? = null,
    val presentationTiming: PresentationTimingSelection? = null,
    /** Authored links whose bytes must be reacquired from the original owner. */
    val presentationPreviews: List<PresentationPreviewLink> = emptyList(),
    /** Action names declared on this board with their eligible entry identities. */
    val nativeStoryboardActions: Map<String, List<String>> = emptyMap(),
    /** Authored catalogue location for listing boards within their module and type. */
    val catalogueLocation: StoryboardCatalogueLocation? = null,
) {
    init {
        require(presentationBoard?.boardRevision == null || presentationBoard.boardRevision == revision)
        require(presentationTiming == null || presentationTiming.board == presentationBoard)
    }
}

data class StoryboardCatalogueLocation(
    val modulePath: List<StoryboardCatalogueModule>,
    val boardType: String,
    val version: String,
)

data class StoryboardCatalogueModule(
    val id: String,
    val title: String? = null,
)
