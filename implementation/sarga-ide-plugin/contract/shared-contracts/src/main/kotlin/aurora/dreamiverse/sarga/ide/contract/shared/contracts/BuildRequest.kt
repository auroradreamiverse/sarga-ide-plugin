package aurora.dreamiverse.sarga.ide.contract.shared.contracts

import java.security.MessageDigest
import java.util.HexFormat

/**
 * Selects the exact target and the requested validated build action.
 *
 * @property declaredAction The SDK catalogue selection approved for a native build.
 * @property inputReceipts The exact saved outputs selected for each SDK-declared input slot.
 * @property destinationId The SDK destination selected before reviewing a Run Game build.
 * @property itemReview Current source and typed inputs when building an authored producer.
 * @property refreshScope Exact scope of a reviewed Cold build. Absence means Warm.
 */
data class BuildRequest(
    val target: TargetRef,
    val variant: String,
    val role: String,
    val platform: String,
    val architecture: String,
    val profile: String?,
    val action: String,
    val grant: ActionGrant,
    val declaredAction: BuildAction? = null,
    val inputReceipts: Map<String, ArtefactRef>? = null,
    val destinationId: String? = null,
    val itemReview: BuildItemReview? = null,
    val refreshScope: Uri? = null,
) {
    /** The selection identity includes all saved receipt IDs and digests shown at approval. */
    val approvalFingerprint: String
        get() {
            val selection = itemReview?.fingerprint ?: declaredAction?.selectionFingerprint ?: target.graphFingerprint
            val action = cacheApprovalFingerprint(selection, refreshScope)
            val inputs = inputReceipts.orEmpty()
            if (inputs.isEmpty()) return action
            val digest = MessageDigest.getInstance("SHA-256")
            digest.update(action.toByteArray(Charsets.UTF_8))
            for ((slot, ref) in inputs.toSortedMap()) {
                for (field in listOf(slot, ref.receiptId.orEmpty(), ref.identity)) {
                    val bytes = field.toByteArray(Charsets.UTF_8)
                    digest.update(bytes.size.toString().toByteArray(Charsets.US_ASCII))
                    digest.update(':'.code.toByte())
                    digest.update(bytes)
                }
            }
            return HexFormat.of().formatHex(digest.digest())
        }
}

/** Binds a Cold execution approval to its exact public CLI cache scope. */
fun cacheApprovalFingerprint(
    selection: String,
    refreshScope: Uri?,
): String {
    if (refreshScope == null) return selection
    val bytes =
        listOf(
            selection,
            "cold",
            refreshScope.toASCIIString(),
        ).joinToString("\u0000").toByteArray(Charsets.UTF_8)
    return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))
}
