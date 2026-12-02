package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Preserves editorial order, timing, annotations, cues and media/source references. */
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
)
