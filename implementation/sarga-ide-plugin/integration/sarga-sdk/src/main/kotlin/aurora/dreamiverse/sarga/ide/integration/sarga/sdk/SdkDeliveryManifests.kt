package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DeliveryBaseBuild
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DeliveryBuildIdentity
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DeliveryContentEntry
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DeliveryPackage
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DeliveryPackageManifest
import com.fasterxml.jackson.databind.JsonNode

/** Binds the SDK's typed package evidence to the exact reviewed target and packages. */
internal fun JsonNode.deliveryManifests(
    targetId: String,
    packages: List<DeliveryPackage>,
): List<DeliveryPackageManifest> {
    val selected = packages.associateBy { it.receiptId }
    val manifests = get("packageManifests")?.let { items("packageManifests").map { it.deliveryManifest() } }.orEmpty()
    require(manifests.distinctBy { it.receiptId }.size == manifests.size) {
        "Sarga repeated a reviewed delivery manifest."
    }
    for (manifest in manifests) {
        val source = selected[manifest.receiptId]
        require(
            manifest.targetId == targetId &&
                source?.format == DELIVERY_MANIFEST_FORMAT &&
                source.digest == manifest.digest,
        ) {
            "Sarga returned delivery evidence for a different target or package."
        }
        require(manifest.content.all { selected[it.receiptId]?.digest == it.digest }) {
            "Sarga returned content evidence for a different package selection."
        }
    }
    return manifests
}

private fun JsonNode.deliveryManifest(): DeliveryPackageManifest {
    require(required("schemaVersion").isIntegralNumber && path("schemaVersion").longValue() == 1L) {
        "The selected SDK returned an unsupported delivery evidence schema."
    }
    val kind = sdkIdeText(this, "kind")
    val base = get("base")?.let { DeliveryBaseBuild(sdkIdeText(it, "receiptId"), it.buildIdentity()) }
    val baseDigest = get("baseDigest")?.let { digest("baseDigest") }
    require(
        kind in manifestKinds && (kind == "application") == (base == null) && (base == null) == (baseDigest == null),
    ) {
        "Sarga returned an inconsistent delivery manifest kind or base build."
    }
    val content = items("content").map { it.contentEntry() }
    require(
        content.isNotEmpty() && content.distinctBy { it.chunkId }.size == content.size &&
            content.distinctBy { it.receiptId }.size == content.size,
    ) { "Sarga returned an empty or ambiguous delivery content list." }
    return DeliveryPackageManifest(
        1,
        sdkIdeText(this, "receiptId"),
        digest("digest"),
        kind,
        sdkIdeText(this, "targetId"),
        required("identity").buildIdentity(),
        base,
        content,
        baseDigest,
    )
}

private fun JsonNode.buildIdentity(): DeliveryBuildIdentity =
    DeliveryBuildIdentity(sdkIdeText(this, "clientId"), sdkIdeText(this, "buildId"), sdkIdeText(this, "version"))

private fun JsonNode.contentEntry(): DeliveryContentEntry {
    val size = required("byteSize")
    require(size.isIntegralNumber && size.canConvertToLong() && size.longValue() in 0..MAX_SAFE_JSON_INTEGER) {
        "Sarga returned an invalid content byte size."
    }
    return DeliveryContentEntry(
        sdkIdeText(this, "chunkId"),
        sdkIdeText(this, "receiptId"),
        digest("digest"),
        size.longValue(),
        strings("dependencies"),
    )
}

private fun JsonNode.digest(field: String): String =
    sdkIdeText(this, field).also {
        require(sha256.matches(it)) { "Sarga returned an invalid delivery evidence digest." }
    }

internal const val DELIVERY_MANIFEST_FORMAT = "sarga-delivery-manifest"
private const val MAX_SAFE_JSON_INTEGER = 9_007_199_254_740_991L
private val manifestKinds = setOf("application", "platformPatch", "optionalContent")
private val sha256 = Regex("[0-9a-f]{64}")
