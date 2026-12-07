package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineConversionSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineSourceAction
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineSourceSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkPipelineAccess
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.util.concurrent.ExecutionException

internal class SdkPipelineSourceOperations(
    private val channel: SdkConnection,
    reports: SdkResultMapper,
) : SdkPipelineAccess by SdkPipelineProvider(channel, reports) {
    private val root = Path.of(channel.workspace.root).toRealPath()

    override val sourceActions: Set<PipelineSourceAction> =
        buildSet {
            if ("validate --pipeline" in channel.commands) add(PipelineSourceAction.VALIDATE)
            if ("convert" in channel.commands) add(PipelineSourceAction.CONVERT)
        }

    override fun validateSource(source: PipelineSourceSelection): Result<List<Diagnostic>> {
        if (PipelineSourceAction.VALIDATE !in sourceActions) {
            return channel.unsupported("standalone pipeline source validation")
        }
        return withCurrentSource(source) { path ->
            val reply = channel.execute(listOf("validate", "--pipeline", path.toString()), directory = root)
            if (reply.exitCode != 0) commandFailure(reply) else Result.success(emptyList())
        }
    }

    override fun convertSource(
        selection: PipelineConversionSelection,
        grant: ActionGrant,
    ): Result<ArtefactRef> =
        when {
            selection.workspace != channel.workspace || !selection.isApprovedBy(grant) -> {
                sdkFailure("pipeline.unapproved", "Approve conversion for the exact saved source and destination.")
            }

            PipelineSourceAction.CONVERT !in sourceActions -> {
                channel.unsupported("standalone pipeline source conversion")
            }

            else -> {
                withCurrentSource(selection.source) { path -> convert(path, selection) }
            }
        }

    private fun convert(
        path: Path,
        selection: PipelineConversionSelection,
    ): Result<ArtefactRef> {
        val output = Path.of(selection.output).normalize()
        val reply =
            channel.execute(
                listOf(
                    "convert",
                    "--pipeline",
                    path.toString(),
                    "--to",
                    selection.format.id,
                    "--output",
                    output.toString(),
                ),
                directory = root,
            )
        return when {
            reply.exitCode != 0 -> {
                commandFailure(reply)
            }

            !Files.isRegularFile(output, NOFOLLOW_LINKS) -> {
                sdkFailure("pipeline.convert-output", "Sarga did not produce the reviewed output file.")
            }

            else -> {
                Result.success(
                    ArtefactRef(
                        output.toUri(),
                        selection.format.id,
                        artefactDigest(output),
                        null,
                        "pipeline.convert",
                        null,
                    ),
                )
            }
        }
    }

    private inline fun <T> withCurrentSource(
        selection: PipelineSourceSelection,
        action: (Path) -> Result<T>,
    ): Result<T> =
        try {
            val path = Path.of(selection.uri).normalize()
            val canonical =
                if (path.startsWith(root) &&
                    Files.isRegularFile(path, NOFOLLOW_LINKS)
                ) {
                    path.toRealPath()
                } else {
                    null
                }
            if (canonical == path && artefactDigest(path) == selection.contentDigest) {
                action(path)
            } else {
                sdkFailure(
                    "pipeline.source-changed",
                    "Select the current saved pipeline source inside the Sarga project.",
                )
            }
        } catch (failure: IOException) {
            sdkFailure("pipeline.source", failure)
        } catch (failure: InterruptedException) {
            sdkFailure("pipeline.source", failure)
        } catch (failure: ExecutionException) {
            sdkFailure("pipeline.source", failure)
        }

    private fun commandFailure(reply: SdkReply): Result<Nothing> =
        sdkFailure(
            "sdk.command",
            reply.errors.ifBlank { reply.output }.ifBlank { "Sarga exited with code ${reply.exitCode}." },
        )
}
