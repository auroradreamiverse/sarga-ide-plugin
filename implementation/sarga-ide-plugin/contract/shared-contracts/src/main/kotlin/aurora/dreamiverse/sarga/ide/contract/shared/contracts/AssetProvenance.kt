package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/**
 * Preserves the SDK's retained asset relationships and catalogue completeness.
 *
 * @property sources Authored references attested by the receipt.
 * @property graphUsages Workflow identities reported by the selected SDK.
 * @property dependencies Input receipts, including unavailable and unverified attachments.
 * @property derivedVariants Receipts that declare the selected asset as an input.
 * @property dependencyCatalogueAvailable Whether the SDK could resolve all dependency revisions.
 * @property derivedVariantsComplete Whether its response contains every derived variant.
 */
data class AssetProvenance(
    val sources: List<Uri>,
    val graphUsages: List<String>,
    val dependencies: List<AssetReceiptLink>,
    val derivedVariants: List<AssetReceiptLink>,
    val dependencyCatalogueAvailable: Boolean,
    val derivedVariantsComplete: Boolean,
)

/**
 * The SDK’s exact reference to another retained output.
 *
 * @property receiptId Inventory identity of the related output.
 * @property digest Recorded output revision, when the inventory could provide it.
 * @property availability Availability reported by the inventory.
 */
data class AssetReceiptLink(
    val receiptId: String,
    val digest: String?,
    val availability: String,
)
