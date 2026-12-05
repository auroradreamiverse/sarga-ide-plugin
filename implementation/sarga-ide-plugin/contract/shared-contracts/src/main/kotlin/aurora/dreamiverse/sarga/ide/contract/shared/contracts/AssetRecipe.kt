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
 * @property native Exact retained Unreal inputs and destination, when this is a native recipe.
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
    val native: NativeAssetRecipe? = null,
)

/**
 * Records the SDK-reviewed inputs for a native import or reimport.
 *
 * @property source The retained source asset selected by the SDK.
 * @property project The materialized Unreal project used for import.
 * @property prior The content revision selected for reimport.
 * @property packagePath The authored Unreal package destination.
 * @property settingsSchema The SDK's native importer settings schema.
 */
data class NativeAssetRecipe(
    val source: AssetInputReceipt,
    val project: AssetInputReceipt,
    val prior: AssetInputReceipt?,
    val packagePath: String,
    val settingsSchema: String,
)

/**
 * Pins a required asset recipe input to its SDK receipt.
 *
 * @property receiptId The retained SDK receipt ID.
 * @property digest The exact selected receipt digest.
 */
data class AssetInputReceipt(
    val receiptId: String,
    val digest: String,
)
