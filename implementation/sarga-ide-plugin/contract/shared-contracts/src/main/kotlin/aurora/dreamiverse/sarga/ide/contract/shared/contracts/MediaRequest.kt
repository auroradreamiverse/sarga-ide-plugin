package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/**
 * Selects the exact asset or shot output, pass and frame range and optional render permission.
 *
 * @property renderChoice SDK product and profile, with the exact interval review when approved.
 * @property savedFrame Exact ordinal for a preview from a retained frame bundle.
 */
data class MediaRequest(
    val target: TargetRef,
    val source: ArtefactRef,
    val variant: String?,
    val firstFrame: Long?,
    val lastFrame: Long?,
    val time: Duration?,
    val grant: ActionGrant?,
    val profile: String? = null,
    val renderChoice: MediaRenderChoice? = null,
    val savedFrame: SavedMediaFrame? = null,
)
