package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/**
 * Preserves editorial order, timing, annotations, cues and media/source references.
 *
 * @property directionDigests SDK identities of the authored entry and panel directions.
 * @property cueTiming The SDK's serialized placement and containment for each resolved cue.
 * @property resolvedRange Half-open SDK timing range for the shot when reported.
 * @property resolvedCues SDK-resolved cue positions for this shot.
 * @property savedPreviews Reopenable SDK previews linked to the exact shot revision.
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
    val resolvedRange: StoryboardTickRange? = null,
    val resolvedCues: List<StoryboardCuePosition> = emptyList(),
    val savedPreviews: List<SavedStoryboardPreview> = emptyList(),
    val panelId: String? = null,
    val notes: Map<String, String> = emptyMap(),
    val dialogueLinkIds: List<String> = emptyList(),
)
