package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/**
 * Requests an eligible import, reimport or conversion of the exact source.
 *
 * @property destination Output URI for explicit recipes that accept a file destination.
 * @property reviewedRecipe Exact SDK choice when the destination and settings come from the recipe.
 */
data class AssetConversion(
    val source: ArtefactRef,
    val target: TargetRef,
    val recipe: String,
    val destination: Uri?,
    val grant: ActionGrant,
    val reviewedRecipe: AssetRecipe? = null,
)
