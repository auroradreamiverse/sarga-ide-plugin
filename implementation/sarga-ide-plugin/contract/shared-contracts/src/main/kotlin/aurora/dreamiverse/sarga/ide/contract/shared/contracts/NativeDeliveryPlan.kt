package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/**
 * Keeps the SDK package selection pinned to the provider plan and build variant.
 *
 * @property id Plan identity returned by the SDK.
 * @property actionId The reviewed provider action.
 * @property variantId Build variant common to the selected receipts.
 * @property packages Exact SDK package list and their names at the destination.
 * @property packageManifests Typed package evidence bound to the reviewed channel and plan.
 */
data class NativeDeliveryPlan(
    val id: String,
    val actionId: String,
    val variantId: String,
    val packages: List<DeliveryPackage>,
    val packageManifests: List<DeliveryPackageManifest> = emptyList(),
)

/**
 * Identifies the input and the name it will have at the reviewed destination.
 *
 * @property receiptId Original package receipt identity.
 * @property digest The reviewed digest of the package.
 * @property format The exact format admitted by the provider.
 * @property artifactName Name of the package in the provider's proposed output.
 */
data class DeliveryPackage(
    val receiptId: String,
    val digest: String,
    val format: String,
    val artifactName: String,
)

enum class DeliveryPackageKind(val wireId: String) {
    APPLICATION("application"),
    PLATFORM_PATCH("platformPatch"),
    OPTIONAL_CONTENT("optionalContent"),
}

data class DeliveryBuildIdentity(val clientId: String, val buildId: String, val version: String)

data class DeliveryBaseBuild(val receiptId: String, val digest: String, val identity: DeliveryBuildIdentity)

data class DeliveryContentEntry(
    val chunkId: String,
    val receiptId: String,
    val digest: String,
    val byteSize: Long,
    val dependencies: List<String>,
)

data class DeliveryPackageManifest(
    val receiptId: String,
    val digest: String,
    val kind: DeliveryPackageKind,
    val targetId: String,
    val identity: DeliveryBuildIdentity,
    val base: DeliveryBaseBuild?,
    val content: List<DeliveryContentEntry>,
)
