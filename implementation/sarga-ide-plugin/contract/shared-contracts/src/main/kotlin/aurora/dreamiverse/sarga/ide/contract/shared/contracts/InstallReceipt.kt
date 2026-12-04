package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/**
 * Identifies the SDK installation before launch.
 *
 * @property receiptId Identity carried in the reviewed launch request.
 * @property buildReceiptId Retained build installed by the SDK.
 * @property inputDigest Digest of the build bytes that were installed.
 * @property entryId Entry chosen in the reviewed plan.
 * @property roleId Authoring role selected for installation.
 * @property destinationId Destination selected for installation.
 * @property applicationId Application registered by the native installer when reported.
 * @property nativeDeviceId Physical or virtual device reported by the installer.
 */
data class InstallReceipt(
    val receiptId: String,
    val buildReceiptId: String,
    val inputDigest: String,
    val entryId: String,
    val roleId: String,
    val destinationId: String,
    val applicationId: String? = null,
    val nativeDeviceId: String? = null,
)
