package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/**
 * Preserves editorial order, timing, annotations, cues and media/source references.
 *
 * @property directionDigests SDK identities of the authored entry and panel directions.
 * @property cueTiming The SDK's serialized placement and containment for each resolved cue.
 */
data class StoryboardShot(
    val id: String,
    val title: String,
    val position: Int,
    val start: Duration?,
    val length: Duration?,
    val annotations: List<String>,
    val cues: List<String>,
    val media: List<ArtefactRef>,
    val source: SourceSpan?,
    val directionDigests: List<String> = emptyList(),
    val cueTiming: List<String> = emptyList(),
    val savedPreviews: List<SavedStoryboardPreview> = emptyList(),
)
