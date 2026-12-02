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
)
