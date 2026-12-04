package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat
import java.util.jar.JarFile

/** Builds read-only previews for verified local archive and trace formats. */
internal object SdkArtefactPreview {
    fun receipt(view: ArtefactView): Result<ArtefactView> {
        val file = Path.of(view.ref.uri)
        return when {
            view.metadata["directory"] == "true" -> SdkUnrealArtefactPreview.open(file, view) ?: Result.success(view)
            artefactDigest(file) != view.ref.identity -> modifiedArtefact()
            else -> showSavedFile(file, view)
        }
    }

    private fun showSavedFile(
        file: Path,
        view: ArtefactView,
    ): Result<ArtefactView> {
        val verified = view.copy(metadata = view.metadata + ("bytes" to Files.size(file).toString()))
        return when {
            view.metadata["formatVersion"] != "1" -> {
                Result.success(verified)
            }

            view.ref.format in localArchiveFormats -> {
                val preview = archive(file, verified).copy(reconstructed = true)
                if (artefactDigest(file) == view.ref.identity) Result.success(preview) else modifiedArtefact()
            }

            view.ref.format in setOf(RUNTIME_TRACE_FORMAT, "sarga-unreal-log", "unreal-build-log") -> {
                plainEvidence(file, verified)
            }

            else -> {
                SdkUnrealArtefactPreview.open(file, verified) ?: Result.success(verified)
            }
        }
    }

    private fun plainEvidence(
        file: Path,
        verified: ArtefactView,
    ): Result<ArtefactView> {
        val contents = Files.newInputStream(file, NOFOLLOW_LINKS).use { it.readNBytes(MAX_TRACE_BYTES + 1) }
        if (contents.size > MAX_TRACE_BYTES) return Result.success(verified)
        val digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(contents))
        return if (digest == verified.ref.identity) {
            Result.success(
                verified.copy(
                    metadata = verified.metadata + ("inspectionSchema" to "1"),
                    representation = contents.toString(Charsets.UTF_8),
                ),
            )
        } else {
            modifiedArtefact()
        }
    }

    fun archive(
        path: Path,
        verified: ArtefactView,
    ): ArtefactView =
        JarFile(path.toFile(), false).use { archive ->
            val names =
                archive
                    .entries()
                    .asSequence()
                    .filterNot { it.isDirectory }
                    .map { it.name.replace('\n', ' ').replace('\r', ' ') }
                    .take(MAX_ARCHIVE_ENTRIES + 1)
                    .toList()
            val diagnostics =
                if (names.size > MAX_ARCHIVE_ENTRIES) {
                    listOf(
                        sdkDiagnostic(
                            "artefact.preview-truncated",
                            "Showing the first $MAX_ARCHIVE_ENTRIES archive entries.",
                        ).copy(severity = "warning"),
                    )
                } else {
                    emptyList()
                }
            verified.copy(
                metadata = verified.metadata + ("inspectionSchema" to "1"),
                representation = names.take(MAX_ARCHIVE_ENTRIES).joinToString("\n"),
                diagnostics = diagnostics,
            )
        }

    private const val MAX_ARCHIVE_ENTRIES = 200
    private const val MAX_TRACE_BYTES = 1024 * 1024
}

internal val localArchiveFormats = setOf("jvm-class-archive", "sarga-plan-archive")

internal fun modifiedArtefact(): Result<Nothing> =
    sdkFailure("artefact.modified", "The saved file differs from the selected artefact revision.")
