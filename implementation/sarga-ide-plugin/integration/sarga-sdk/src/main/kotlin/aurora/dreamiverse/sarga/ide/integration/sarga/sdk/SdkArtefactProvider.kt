package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactProjectionQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Page
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkArtefactAccess
import java.io.IOException
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.HexFormat

/** Combines the SDK's durable receipt inventory with standalone outputs produced in this editor session. */
internal class SdkArtefactProvider(
    channel: SdkConnection,
) : SdkArtefactAccess {
    private val workspace = channel.workspace
    private val native = SdkSavedReceipts(channel)
    private val packageCompanions = SdkPackageCompanions(native)
    private val receipts = linkedSetOf<ArtefactRef>()

    @Synchronized
    fun record(ref: ArtefactRef) {
        receipts.add(ref)
    }

    @Suppress("TooGenericExceptionCaught")
    override fun browse(query: ArtefactQuery): Result<Page<ArtefactView>> =
        when {
            Thread.currentThread().isInterrupted -> {
                sdkCancelled()
            }

            query.target.workspace != workspace -> {
                wrongWorkspace()
            }

            else -> {
                try {
                    browseScoped(query, snapshot())
                } catch (failure: Exception) {
                    sdkFailure("artefact.inventory", failure)
                }
            }
        }

    private fun browseScoped(
        query: ArtefactQuery,
        known: List<ArtefactRef>,
    ): Result<Page<ArtefactView>> {
        val scope = native.scope(query.target)
        if (scope == null || (!query.usesNativeFilters() && !scope.declaresTarget())) {
            return standalonePage(query, known)
        }
        return when (val inventory = native.list(scope, query, known)) {
            is Result.Failure -> {
                inventory
            }

            is Result.Success -> {
                val standalone =
                    if (query.cursor == null && query.limit == null) {
                        known.filter { query.includesStandalone(it) }.map(::metadata)
                    } else {
                        emptyList()
                    }
                Result.success(inventory.value.copy(items = inventory.value.items + standalone))
            }
        }
    }

    private fun standalonePage(
        query: ArtefactQuery,
        known: List<ArtefactRef>,
    ): Result<Page<ArtefactView>> =
        if (query.cursor != null) {
            sdkFailure("artefact.cursor", "This IDE session's standalone outputs have no continuation.")
        } else {
            val outputs = known.filter { query.includesStandalone(it) }.map(::metadata)
            Result.success(Page(outputs, null, "ide-session:${known.size}"))
        }

    override fun open(ref: ArtefactRef): Result<ArtefactView> =
        when {
            Thread.currentThread().isInterrupted -> sdkCancelled()
            ref.target?.workspace != workspace -> wrongWorkspace()
            ref.uri.scheme != "file" -> sdkFailure("artefact.location", "Select a saved file in the workspace.")
            ref.receiptId != null -> openReceipt(ref)
            else -> openSavedFile(ref)
        }

    override fun project(query: ArtefactProjectionQuery): Result<ArtefactView> {
        val target = query.ref.target
        if (target?.workspace != workspace) return wrongWorkspace()
        return runCatching {
            val scope = native.scope(target)
            if (scope != null && query.ref.receiptId != null) {
                native.project(scope, query)
            } else {
                sdkFailure("artefact.projection-unavailable", "Select an SDK receipt for the requested projection.")
            }
        }.getOrElse { failure -> sdkFailure("artefact.projection", failure.message ?: failure.javaClass.simpleName) }
    }

    @Suppress("TooGenericExceptionCaught")
    private fun openReceipt(ref: ArtefactRef): Result<ArtefactView> =
        try {
            val scope = native.scope(checkNotNull(ref.target))
            if (scope == null) {
                sdkFailure("artefact.inventory", "Select the SDK project that published this receipt.")
            } else {
                when (val latest = native.open(scope, ref)) {
                    is Result.Failure -> {
                        latest
                    }

                    is Result.Success -> {
                        when (val opened = SdkArtefactPreview.receipt(latest.value)) {
                            is Result.Failure -> opened
                            is Result.Success -> packageCompanions.include(scope, opened.value)
                        }
                    }
                }
            }
        } catch (_: NoSuchFileException) {
            sdkFailure("artefact.removed", "The saved SDK output was removed during inspection.")
        } catch (failure: Exception) {
            sdkFailure("artefact.read", failure)
        }

    @Synchronized
    private fun snapshot(): List<ArtefactRef> = receipts.toList()

    private fun openSavedFile(ref: ArtefactRef): Result<ArtefactView> =
        try {
            val root = Path.of(workspace.root).toRealPath()
            val path = Path.of(ref.uri).toRealPath()
            when {
                !path.startsWith(root) || !Files.isRegularFile(path) -> {
                    sdkFailure("artefact.location", "Select a regular saved file in the workspace.")
                }

                artefactDigest(path) != ref.identity -> {
                    modifiedArtefact()
                }

                else -> {
                    val verified = metadata(ref, Files.size(path))
                    if (ref.format.equals("jar", ignoreCase = true) || ref.format in localArchiveFormats) {
                        val view = SdkArtefactPreview.archive(path, verified)
                        if (artefactDigest(path) == ref.identity) Result.success(view) else modifiedArtefact()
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

    private fun metadata(
        ref: ArtefactRef,
        size: Long? = null,
    ): ArtefactView {
        val fields =
            mapOf("format" to ref.format, "sha256" to ref.identity) +
                listOfNotNull(
                    ref.producer?.let { "producer" to it },
                    ref.receiptId?.let { "receiptId" to it },
                    ref.nativeOperationId?.let { "nativeOperationId" to it },
                    size?.let { "bytes" to it.toString() },
                )
        return ArtefactView(ref, fields, emptyList(), emptyList(), null, false, emptyList())
    }

    private fun wrongWorkspace(): Result<Nothing> =
        sdkFailure("artefact.workspace", "The artefact request belongs to a different workspace revision.")
}

private fun ArtefactQuery.includesStandalone(ref: ArtefactRef): Boolean =
    ref.receiptId == null && ref.target == target &&
        (format == null || format == ref.format) && (producer == null || producer == ref.producer) &&
        !usesNativeFilters()

private fun ArtefactQuery.usesNativeFilters(): Boolean =
    listOf(operationId, producerId, stageId, variantId, toolchainId).any { it != null }

internal fun artefactDigest(file: Path): String {
    val digest = MessageDigest.getInstance("SHA-256")
    DigestInputStream(Files.newInputStream(file), digest).use { it.transferTo(OutputStream.nullOutputStream()) }
    return HexFormat.of().formatHex(digest.digest())
}
