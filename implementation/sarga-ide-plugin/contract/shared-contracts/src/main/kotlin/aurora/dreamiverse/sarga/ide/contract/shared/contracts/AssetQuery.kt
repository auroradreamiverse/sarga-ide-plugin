package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Searches assets for one selected target and optional graph usage. */
data class AssetQuery(
    val target: TargetRef,
    val text: String?,
    val kind: String?,
    val usedBy: ArtefactRef?,
    val cursor: String?,
    val locations: List<Uri> = emptyList(),
)
