package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/**
 * Returns the asset’s provenance, dependencies, usages, variants and validation.
 *
 * @property provenance Native inventory relationships and the completeness of that inventory.
 * @property recipes Conversion choices admitted for this saved asset revision.
 */
data class AssetView(
    val asset: ArtefactRef,
    val dependencies: List<ArtefactRef>,
    val usedBy: List<ArtefactRef>,
    val variants: List<ArtefactRef>,
    val previews: List<ArtefactRef>,
    val diagnostics: List<Diagnostic>,
    val metadata: Map<String, String> = emptyMap(),
    val settings: Map<String, String> = emptyMap(),
    val provenance: AssetProvenance? = null,
    val recipes: List<AssetRecipe> = emptyList(),
)
