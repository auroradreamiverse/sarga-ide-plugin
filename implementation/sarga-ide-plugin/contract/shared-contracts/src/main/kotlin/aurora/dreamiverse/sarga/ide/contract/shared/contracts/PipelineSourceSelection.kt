package aurora.dreamiverse.sarga.ide.contract.shared.contracts

import java.nio.file.Path

/**
 * Selects exact saved pipeline source bytes without requiring a registered project target.
 *
 * @property uri Local file containing the saved definition.
 * @property contentDigest Lowercase SHA-256 of the saved source bytes.
 */
data class PipelineSourceSelection(
    val uri: Uri,
    val contentDigest: String,
) {
    init {
        require(uri.scheme.equals("file", ignoreCase = true) && Path.of(uri).isAbsolute) {
            "Select a local pipeline source file."
        }
        require(contentDigest.matches(sha256)) { "Select the SHA-256 revision of the saved pipeline source." }
    }

    private companion object {
        val sha256 = Regex("[0-9a-f]{64}")
    }
}

/** The standalone operations advertised by the selected SDK command catalogue. */
enum class PipelineSourceAction {
    VALIDATE,
    CONVERT,
}
