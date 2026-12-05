package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/**
 * SDK-reviewed application, patch or optional-content evidence.
 *
 * @property schemaVersion Version of the package evidence schema.
 * @property receiptId Receipt of the exact reviewed manifest.
 * @property digest Expected digest of the manifest bytes.
 * @property kind Package kind advertised by the SDK.
 * @property targetId Canonical target that produced the manifest.
 * @property identity Client, build and version identified by the evidence.
 * @property base Base build required by a patch or downloadable content.
 * @property content Verified chunks included in this package.
 * @property baseDigest Expected digest of the required base receipt when supplied.
 */
data class DeliveryPackageManifest(
    val schemaVersion: Int,
    val receiptId: String,
    val digest: String,
    val kind: String,
    val targetId: String,
    val identity: DeliveryBuildIdentity,
    val base: DeliveryBaseBuild?,
    val content: List<DeliveryContentEntry>,
    val baseDigest: String? = null,
)

/**
 * Identifies a client build for compatibility checks.
 *
 * @property clientId Identity shared by compatible releases.
 * @property buildId Exact application or content build.
 * @property version Version of the application, patch or optional content.
 */
data class DeliveryBuildIdentity(
    val clientId: String,
    val buildId: String,
    val version: String,
)

/**
 * Pins a prior build required by an update.
 *
 * @property receiptId Receipt of the compatible base build.
 * @property identity Exact compatible client, build and version.
 */
data class DeliveryBaseBuild(
    val receiptId: String,
    val identity: DeliveryBuildIdentity,
)

/**
 * Names one verified chunk in the manifest.
 *
 * @property chunkId Stable chunk identity within the package.
 * @property receiptId Receipt of the chunk bytes.
 * @property digest Digest used to verify the retained bytes.
 * @property byteSize Expected length of the saved chunk.
 * @property dependencies Chunk identities that this chunk requires.
 */
data class DeliveryContentEntry(
    val chunkId: String,
    val receiptId: String,
    val digest: String,
    val byteSize: Long,
    val dependencies: List<String>,
)
