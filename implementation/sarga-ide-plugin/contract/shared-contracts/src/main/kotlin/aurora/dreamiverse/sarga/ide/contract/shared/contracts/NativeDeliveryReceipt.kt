package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/**
 * Identifies the SDK journal entry and the exact output location reported by the provider.
 *
 * @property id The SDK journal receipt identity.
 * @property idempotencyKey The key used for the unchanged approved delivery.
 * @property providerReceiptId The acceptance or publication receipt returned by the provider.
 * @property destination The output location reported by the provider.
 */
data class NativeDeliveryReceipt(
    val id: String,
    val idempotencyKey: String,
    val providerReceiptId: String?,
    val destination: Uri?,
)
