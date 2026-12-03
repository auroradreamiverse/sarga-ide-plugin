package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Describes a supported media resource and its playback or inspection capabilities. */
data class MediaView(
    val source: ArtefactRef,
    val resource: Uri?,
    val kind: String,
    val capabilities: CapabilitySet,
    val duration: Duration?,
    val frameRate: String?,
    val variants: List<ArtefactRef>,
    val diagnostics: List<Diagnostic>,
    val position: Duration? = null,
    val variant: String? = null,
    val metadata: Map<String, String> = emptyMap(),
    val settings: Map<String, String> = emptyMap(),
    val preview: ArtefactRef? = null,
    val profile: String? = null,
    /** The native media timebase when the SDK publishes one. */
    val timebase: MediaTimebase? = null,
    /** Saved intervals on the reported timeline. */
    val availableRanges: List<MediaRange> = emptyList(),
)
