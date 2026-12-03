package aurora.dreamiverse.sarga.ide.contract.shared.contracts

enum class ReceiptProjectionKind(val wireId: String) {
    PLAN_DECLARATIONS("planDeclarations"), JVM_API("jvmApi"),
    NATIVE_INVENTORY("nativeInventory"), PREVIEW_CAPABILITIES("previewCapabilities"),
}

data class ReceiptProjectionSelection(
    val kind: ReceiptProjectionKind,
    val version: Int = 1,
    val limit: Int = 50,
    val cursor: String? = null,
) {
    init { require(version > 0 && limit in 1..100 && (cursor == null || cursor.isNotBlank())) }
}

enum class ReceiptProvenance { RECORDED, RECONSTRUCTED }

data class ReceiptSourceAnchor(
    val uri: Uri,
    val revision: String?,
    val range: ReceiptSourceRange?,
    val line: Int?,
    val column: Int?,
)

data class ReceiptSourceRange(val startLine: Int, val startCharacter: Int, val endLine: Int, val endCharacter: Int)

sealed interface ReceiptProjectionValue {
    val provenance: ReceiptProvenance
    val authored: List<ReceiptSourceAnchor>

    data class Declaration(val id: String, val kind: String,
        override val provenance: ReceiptProvenance, override val authored: List<ReceiptSourceAnchor>) : ReceiptProjectionValue

    data class JvmType(val binaryName: String, val memberSignatures: List<String>, val superclass: String?, val interfaces: List<String>,
        override val provenance: ReceiptProvenance, override val authored: List<ReceiptSourceAnchor>) : ReceiptProjectionValue

    data class NativeEntry(val id: String, val relativeLocator: String, val kind: String, val digest: String?, val childReceiptId: String?,
        override val provenance: ReceiptProvenance, override val authored: List<ReceiptSourceAnchor>) : ReceiptProjectionValue

    data class Preview(val mediaType: String, val sourceReceiptId: String, val availability: String,
        override val provenance: ReceiptProvenance, override val authored: List<ReceiptSourceAnchor>) : ReceiptProjectionValue
}
