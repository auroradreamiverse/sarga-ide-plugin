package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Page
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkArtefactAccess
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import java.io.IOException
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.HexFormat
import java.util.jar.JarFile

/** Reads standard archives and lists the compilation receipts observed by this CLI connection. */
internal class SdkArtefactProvider(private val workspace: WorkspaceRef) : SdkArtefactAccess {
    private val receipts = linkedSetOf<ArtefactRef>()

    @Synchronized
    fun record(ref: ArtefactRef) {
        receipts.add(ref)
    }

    @Synchronized
    override fun browse(query: ArtefactQuery): Result<Page<ArtefactView>> {
        if (query.target.workspace != workspace) return wrongWorkspace()
        if (query.cursor != null) return sdkFailure("artefact.cursor", "This IDE session's receipts have no continuation.")
        val matches = receipts.filter { ref ->
            ref.target == query.target && (query.format == null || ref.format == query.format) &&
                (query.producer == null || ref.producer == query.producer)
        }
        return Result.success(Page(matches.map { metadata(it) }, null, "ide-session:${receipts.size}"))
    }

    override fun open(ref: ArtefactRef): Result<ArtefactView> =
        when {
            Thread.currentThread().isInterrupted -> sdkCancelled()
            ref.target?.workspace != workspace -> wrongWorkspace()
            ref.uri.scheme != "file" -> sdkFailure("artefact.location", "Select a saved file in the workspace.")
            else -> openSavedFile(ref)
        }

    private fun openSavedFile(ref: ArtefactRef): Result<ArtefactView> =
        try {
            val root = Path.of(workspace.root).toRealPath()
            val path = Path.of(ref.uri).toRealPath()
            when {
                !path.startsWith(root) || !Files.isRegularFile(path) -> {
                    sdkFailure("artefact.location", "Select a regular saved file in the workspace.")
                }

                artefactDigest(path) != ref.identity -> {
                    modified()
                }

                else -> {
                    val verified = metadata(ref, Files.size(path))
                    if (ref.format.equals("jar", ignoreCase = true) || ref.format in BUILD_ARCHIVE_FORMATS) {
                        val view = jar(path, verified)
                        if (artefactDigest(path) == ref.identity) Result.success(view) else modified()
                    } else {
                        Result.success(verified)
                    }
                }
            }
        } catch (failure: IOException) {
            sdkFailure("artefact.read", failure, "The saved artefact could not be read.")
        } catch (_: IllegalArgumentException) {
            sdkFailure("artefact.location", "The saved artefact has an invalid local file location.")
        }

    private fun jar(path: Path, verified: ArtefactView): ArtefactView =
        JarFile(path.toFile(), false).use { archive ->
            val names = archive.entries().asSequence().filterNot { it.isDirectory }
                .map { it.name.replace('\n', ' ').replace('\r', ' ') }
                .take(MAX_ARCHIVE_ENTRIES + 1).toList()
            val diagnostics = if (names.size > MAX_ARCHIVE_ENTRIES) {
                listOf(sdkDiagnostic("artefact.preview-truncated", "Showing the first $MAX_ARCHIVE_ENTRIES archive entries.")
                    .copy(severity = "warning"))
            } else {
                emptyList()
            }
            verified.copy(
                metadata = verified.metadata + ("inspectionSchema" to "1"),
                representation = names.take(MAX_ARCHIVE_ENTRIES).joinToString("\n"),
                diagnostics = diagnostics,
            )
        }

    private fun metadata(ref: ArtefactRef, size: Long? = null): ArtefactView {
        val fields = mapOf("format" to ref.format, "sha256" to ref.identity) + listOfNotNull(
            ref.producer?.let { "producer" to it },
            ref.receiptId?.let { "receiptId" to it },
            ref.nativeOperationId?.let { "nativeOperationId" to it },
            size?.let { "bytes" to it.toString() },
        )
        return ArtefactView(ref, fields, emptyList(), emptyList(), null, false, emptyList())
    }

    private fun wrongWorkspace(): Result<Nothing> =
        sdkFailure("artefact.workspace", "The artefact request belongs to a different workspace revision.")

    private fun modified(): Result<Nothing> =
        sdkFailure("artefact.modified", "The saved file differs from the selected artefact revision.")

    private companion object {
        const val MAX_ARCHIVE_ENTRIES = 200
        val BUILD_ARCHIVE_FORMATS = setOf("jvm-class-archive", "sarga-plan-archive")
    }
}

internal fun artefactDigest(file: Path): String {
    val digest = MessageDigest.getInstance("SHA-256")
    DigestInputStream(Files.newInputStream(file), digest).use { it.transferTo(OutputStream.nullOutputStream()) }
    return HexFormat.of().formatHex(digest.digest())
}
