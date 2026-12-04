package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Selects the exact asset or shot output, pass and frame range and optional render permission. */
data class MediaRequest(
    val target: TargetRef,
    val source: ArtefactRef,
    val variant: String?,
    val firstFrame: Long?,
    val lastFrame: Long?,
    val time: Duration?,
    val grant: ActionGrant?,
    val profile: String? = null,
    val renderOption: MediaRenderOption? = null,
)
