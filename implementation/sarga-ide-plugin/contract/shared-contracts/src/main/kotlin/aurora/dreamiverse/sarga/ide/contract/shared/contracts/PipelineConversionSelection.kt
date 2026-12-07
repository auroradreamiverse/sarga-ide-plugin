package aurora.dreamiverse.sarga.ide.contract.shared.contracts

import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat

/**
 * Output format IDs accepted by the Sarga pipeline converter.
 *
 * @property id Exact CLI option value.
 */
enum class PipelineSourceFormat(
    val id: String,
) {
    YAML("yaml"),
    SARGA("sarga"),
}

/**
 * Carries the exact standalone source and output selection reviewed in a trusted workspace.
 *
 * @property workspace Revision under which the host authorizes conversion.
 * @property source Source and saved content digest shown for review.
 * @property format Selected SDK output format.
 * @property output Exact approved output file.
 */
data class PipelineConversionSelection(
    val workspace: WorkspaceRef,
    val source: PipelineSourceSelection,
    val format: PipelineSourceFormat,
    val output: Uri,
) {
    init {
        require(output.scheme.equals("file", ignoreCase = true) && Path.of(output).isAbsolute) {
            "Select a local pipeline conversion output file."
        }
        require(Path.of(source.uri).normalize() != Path.of(output).normalize()) {
            "Select a conversion output distinct from the source."
        }
    }

    /** Identifies all inputs covered by the conversion review. */
    val approvalFingerprint: String
        get() {
            val fields =
                listOf(
                    workspace.id,
                    workspace.root.toASCIIString(),
                    workspace.revision.toString(),
                    source.uri.toASCIIString(),
                    source.contentDigest,
                    format.id,
                    output.toASCIIString(),
                )
            val bytes = fields.joinToString("\u0000").toByteArray(Charsets.UTF_8)
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))
        }

    /** Checks whether the grant authorizes this exact conversion selection. */
    fun isApprovedBy(grant: ActionGrant): Boolean =
        grant.workspace == workspace && grant.action == ACTION && grant.trusted &&
            grant.selectionFingerprint == approvalFingerprint && grant.confirmation.isNotBlank()

    companion object {
        /** Action ID used by the conversion review. */
        const val ACTION = "pipeline.convert"
    }
}
