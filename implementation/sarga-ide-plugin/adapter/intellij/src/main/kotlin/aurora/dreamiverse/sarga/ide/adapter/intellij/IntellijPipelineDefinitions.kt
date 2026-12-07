package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineConversionSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineSourceFormat
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineSourceSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import com.intellij.openapi.vfs.VirtualFile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.HexFormat

/** Presents saved definition operations through the same language server as the VS Code host. */
internal class IntellijPipelineDefinitions(
    private val requests: IntellijRequests,
    private val views: IntellijEvidenceViews,
) {
    suspend fun inspect(query: IntellijPipelineSourceQuery) {
        val result = requests.query<IntellijPipelineSourceInspection>(query, SargaWorkflowServer::inspectPipelineSource)
        check(result.source == query.source && result.workspace == query.workspace) {
            "The saved pipeline source changed. Open the definition again."
        }
        views.show("Sarga Pipeline Definition", result.text)
    }

    suspend fun validate(query: IntellijPipelineSourceQuery) {
        val messages =
            try {
                val issues = requests.query<List<Diagnostic>>(query, SargaWorkflowServer::validatePipelineSource)
                issues.map(Diagnostic::description).ifEmpty { listOf("Definition valid.") }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                listOf(failure.message ?: "Sarga could not validate the pipeline definition.")
            }
        views.show("Sarga Pipeline Validation", (listOf(query.source.uri.toString()) + messages).joinToString("\n"))
    }

    suspend fun convert(
        query: IntellijPipelineSourceQuery,
        format: PipelineSourceFormat,
    ) {
        requests.requireTrust()
        val source = Path.of(query.source.uri)
        val suggested =
            source.resolveSibling(
                "${source.fileName.toString().substringBeforeLast('.')}-converted.${format.id}",
            )
        val output =
            requests
                .text(
                    "Converted Pipeline Path",
                    "Enter an absolute path for the converted definition.",
                    "$suggested",
                )?.let(Path::of) ?: return
        require(output.isAbsolute) { "Choose an absolute conversion output path." }
        val selection = PipelineConversionSelection(query.workspace, query.source, format, output.normalize().toUri())
        val previous = outputDigest(Path.of(selection.output))
        val review =
            requests.query<IntellijPipelineConversionReview>(selection, SargaWorkflowServer::previewPipelineConversion)
        check(review.selection == selection && review.approvalFingerprint == selection.approvalFingerprint) {
            "Sarga returned a review for another conversion."
        }
        val description =
            buildString {
                appendLine(
                    if (previous ==
                        null
                    ) {
                        "Convert this saved pipeline definition?"
                    } else {
                        "Replace the saved conversion output?"
                    },
                )
                appendLine("Source · ${selection.source.uri}")
                appendLine("Source SHA-256 · ${selection.source.contentDigest}")
                appendLine("Output · ${selection.output}")
                appendLine("Format · ${selection.format.id}")
                append("SDK · ${review.sdk}")
            }
        val grant =
            requests.review(
                selection.workspace,
                PipelineConversionSelection.ACTION,
                review.approvalFingerprint,
                description,
            )
                ?: return
        check(outputDigest(Path.of(selection.output)) == previous) {
            "The conversion destination changed during review. Select it again."
        }
        val result =
            requests.query<ArtefactRef>(Confirmed(review, grant), SargaWorkflowServer::convertPipelineSource)
        check(result.uri.scheme == "file" && Path.of(result.uri).normalize() == Path.of(selection.output)) {
            "Sarga reported a different conversion output."
        }
        check(outputDigest(Path.of(result.uri)) == result.identity) {
            "The saved conversion digest does not match Sarga's result."
        }
        views.show("Sarga Converted Pipeline", "${result.uri}\nSHA-256 · ${result.identity}")
    }

    companion object {
        fun supports(file: VirtualFile): Boolean =
            !file.isDirectory && file.localPathOrNull() != null && file.extension?.lowercase() in extensions

        suspend fun savedSource(file: VirtualFile): PipelineSourceSelection {
            require(supports(file)) { "Select a saved Sarga or YAML pipeline definition." }
            check(!hasUnsavedChanges(file)) { "Save the pipeline definition before opening its actions." }
            val path = checkNotNull(file.localPathOrNull()).normalize()
            val digest = checkNotNull(outputDigest(path)) { "The saved pipeline definition is unavailable." }
            return PipelineSourceSelection(path.toUri(), digest)
        }

        private val extensions = setOf("sarga", "yaml", "yml")

        private suspend fun outputDigest(path: Path): String? =
            withContext(Dispatchers.IO) {
                try {
                    val digest = MessageDigest.getInstance("SHA-256")
                    check(Files.isRegularFile(path, NOFOLLOW_LINKS) || Files.notExists(path, NOFOLLOW_LINKS)) {
                        "Choose a regular file for the conversion output."
                    }
                    Files.newInputStream(path, NOFOLLOW_LINKS).use { input ->
                        DigestInputStream(input, digest).transferTo(java.io.OutputStream.nullOutputStream())
                    }
                    HexFormat.of().formatHex(digest.digest())
                } catch (_: NoSuchFileException) {
                    null
                }
            }
    }
}

internal data class IntellijPipelineSourceQuery(
    val workspace: WorkspaceRef,
    val source: PipelineSourceSelection,
)

internal data class IntellijPipelineSourceInspection(
    val source: PipelineSourceSelection,
    val workspace: WorkspaceRef,
    val text: String,
)

internal data class IntellijPipelineConversionReview(
    val selection: PipelineConversionSelection,
    val sdk: String,
    val approvalFingerprint: String,
)
