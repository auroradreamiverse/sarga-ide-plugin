package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/**
 * A conversion choice declared for one saved asset revision.
 *
 * @property id SDK recipe identity.
 * @property revision SDK revision of the recipe and source selection.
 * @property action Declared operation category.
 * @property profile SDK tool profile.
 * @property destination SDK destination identity.
 * @property inputs Typed input slots.
 * @property outputs Typed output slots.
 * @property settings Effective SDK settings for the reviewed recipe.
 * @property prerequisites Diagnostics the SDK reported for this choice.
 */
data class AssetRecipe(
    val id: String,
    val revision: String,
    val action: String,
    val profile: String,
    val destination: String,
    val inputs: List<PipelineSlot>,
    val outputs: List<PipelineSlot>,
    val settings: Map<String, String>,
    val prerequisites: List<Diagnostic>,
    val native: NativeAssetRecipeDetails? = null,
)

data class NativeAssetRecipeDetails(
    val source: BuildInputReceipt,
    val project: BuildInputReceipt,
    val prior: BuildInputReceipt?,
    val packagePath: String,
    val settingsSchema: String,
)
