package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/**
 * Identifies generated source and any authored location reported by an SDK checkpoint.
 *
 * @property unitId Identifies the translation unit.
 * @property nativeInputId Identifies the generated input.
 * @property generatedDigest The digest recorded for the generated input.
 * @property firstLine The first generated line when available.
 * @property lastLine The last generated line when available.
 * @property authoredFile The authored location label from the SDK.
 * @property authoredLine The authored line from the SDK, when available.
 * @property authoredColumn The authored column from the SDK, when available.
 */
data class DebugSourceEvidence(
    val unitId: String,
    val nativeInputId: String,
    val generatedDigest: String?,
    val firstLine: Int?,
    val lastLine: Int?,
    val authoredFile: String?,
    val authoredLine: Int?,
    val authoredColumn: Int?,
)
