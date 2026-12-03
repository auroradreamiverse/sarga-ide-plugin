package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/**
 * Searches assets for one selected target and optional graph usage.
 *
 * @property graphUsage Native pipeline registration or stage identity.
 * @property operationId Native operation that produced the asset.
 * @property version Native asset contract version.
 * @property profileId SDK tool profile that produced the asset.
 * @property producerId SDK producer that recorded the asset.
 */
data class AssetQuery(
    val target: TargetRef,
    val text: String?,
    val kind: String?,
    val usedBy: ArtefactRef?,
    val cursor: String?,
    val locations: List<Uri> = emptyList(),
    val graphUsage: String? = null,
    val operationId: String? = null,
    val version: Int? = null,
    val profileId: String? = null,
    val producerId: String? = null,
)
