package aurora.dreamiverse.sarga.ide.contract.shared.contracts

import java.security.MessageDigest
import java.util.HexFormat

data class NativeBuildDetails(
    val engine: String,
    val engineBaseline: String,
    val role: String,
    val toolchainRevision: String,
    val entryIds: List<String>,
    val inputIds: List<String>,
)

data class BuildInputReceipt(val receiptId: String, val digest: String) {
    init {
        require(receiptId.isNotBlank() && digest.matches(Regex("[0-9a-f]{64}")))
    }
}

/**
 * An exact build selection offered by the installed SDK for the selected target.
 *
 * @property id The native action identifier.
 * @property variant The variant to build.
 * @property roles All product roles included in the action.
 * @property platform The declared build platform.
 * @property architecture The platform ABI.
 * @property profile The declared build profile.
 * @property toolchain The selected SDK toolchain.
 * @property inputRevision The native revision of the build inputs.
 * @property stages The stages advertised for the action.
 * @property prerequisites Diagnostics to resolve before starting the action.
 * @property selectionFingerprint The approval identity for this action and target.
 */
data class BuildAction(
    val id: String,
    val variant: String,
    val roles: List<String>,
    val platform: String,
    val architecture: String,
    val profile: String,
    val toolchain: String,
    val inputRevision: String,
    val stages: List<String>,
    val prerequisites: List<Diagnostic>,
    val selectionFingerprint: String,
    val native: NativeBuildDetails? = null,
) {
    fun approvalFingerprint(inputs: Map<String, BuildInputReceipt>): String {
        if (inputs.isEmpty()) return selectionFingerprint
        val digest = MessageDigest.getInstance("SHA-256")
        fun add(value: String) {
            val bytes = value.toByteArray(Charsets.UTF_8)
            digest.update(java.nio.ByteBuffer.allocate(Int.SIZE_BYTES).putInt(bytes.size).array())
            digest.update(bytes)
        }
        add(selectionFingerprint)
        for ((slot, receipt) in inputs.toSortedMap()) {
            add(slot)
            add(receipt.receiptId)
            add(receipt.digest)
        }
        return HexFormat.of().formatHex(digest.digest())
    }

    /** Checks the request fields shared with the one-shot and Gradle build routes. */
    fun matches(request: BuildRequest): Boolean =
        request.action == id && request.variant == variant && request.role == roles.firstOrNull() &&
            request.platform == platform && request.architecture == architecture && request.profile == profile
}
