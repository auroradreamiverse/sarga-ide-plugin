package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Returns the asset’s provenance, dependencies, usages, variants and validation. */
data class AssetView(
    val asset: ArtefactRef,
    val dependencies: List<ArtefactRef>,
    val usedBy: List<ArtefactRef>,
    val variants: List<ArtefactRef>,
    val previews: List<ArtefactRef>,
    val diagnostics: List<Diagnostic>,
    val metadata: Map<String, String> = emptyMap(),
    val settings: Map<String, String> = emptyMap(),
)
