package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Page
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineEntry
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineGraph
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineRun
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkPipelineAccess
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path

internal class SdkPipelineProvider(
    private val channel: SdkConnection,
    private val reports: SdkResultMapper,
) : SdkPipelineAccess {
    private val root = Path.of(channel.workspace.root).toRealPath()
    private val catalogue = SdkPipelineCatalogue(channel, reports, root)
    private val graphReader = SdkPipelineGraphReader()

    override fun discover(query: PipelineQuery): Result<Page<PipelineEntry>> =
        if (approved(query.target, query.grant, "pipeline.discover")) {
            catalogue.page(query.target, query.term, query.cursor)
        } else {
            unapproved()
        }

    override fun graph(request: PipelineRequest): Result<PipelineGraph> = try {
        if (approved(request.target, request.grant, "pipeline.inspect")) {
            graph(request) { channel.execute(it) }
        } else {
            unapproved()
        }
    } catch (failure: Exception) {
        sdkFailure("pipeline.graph", failure.message ?: "The saved pipeline could not be inspected.")
    }

    override fun run(request: PipelineRequest): Operation<PipelineRun> = SdkOperation("pipeline") {
        val action = if (request.stageId == null) "pipeline.run" else "pipeline.stage"
        if (!approved(request.target, request.grant, action)) return@SdkOperation unapproved()
        val unsupported = unsupportedRun(request)
        if (unsupported != null) return@SdkOperation channel.unsupported(unsupported)
        val selected = request.registration
        if (selected == null || !selected.runnable || selected.ref != request.pipeline || !selected.id.startsWith(':')) {
            return@SdkOperation sdkFailure("pipeline.registration", "Select an exact runnable project pipeline from the CLI catalogue.")
        }
        val current = catalogue.find(request.target, selected.id) { execute(channel, it) }
        if (current is Result.Failure) return@SdkOperation current
        if ((current as Result.Success).value != selected) {
            return@SdkOperation sdkFailure("pipeline.registration-changed", "Review the updated pipeline registration before launching.")
        }
        val logDir = channel.outputDirectory("build/sarga/ide")
        val reply = execute(channel, projectCommand("run", "-pipeline", selected.id))
        val log = Files.createTempFile(logDir, "pipeline-$id-", ".log")
        val text = listOf(reply.output, reply.errors).filter(String::isNotBlank).joinToString("\n")
        Files.writeString(log, text)
        val receipt = ArtefactRef(log.toUri(), "log", artefactDigest(log), request.target, id, null)
        publish("pipeline", OperationPhase.RUNNING, outputs = listOf(receipt))
        if (reply.exitCode != 0) {
            return@SdkOperation reports.failure(reply, request.target, receipt.takeIf { text.isNotBlank() })
        }
        Result.success(PipelineRun(null, request.pipeline, emptyMap(), listOf(receipt), emptyList()))
    }

    private fun graph(request: PipelineRequest, execute: (List<String>) -> SdkReply): Result<PipelineGraph> {
        val unsupported =
            when {
                "convert" !in channel.commands -> {
                    "pipeline conversion for an authored graph"
                }

                request.pipeline.format.lowercase() !in supportedFormats -> {
                    "authored pipeline graph for this saved format"
                }

                else -> {
                    null
                }
            }
        if (unsupported != null) return channel.unsupported(unsupported)
        val origin = selectedSource(request) ?: return sdkFailure("pipeline.source", "Select a current pipeline source in the workspace.")
        val scratch = Files.createTempDirectory("sarga-ide-pipeline-").toRealPath()
        val canonical = scratch.resolve("pipeline.yaml")
        return try {
            val reply = execute(projectCommand("convert", "--pipeline", origin.toString(), "--to", "yaml", "--output", canonical.toString()))
            when {
                selectedSource(request) != origin -> {
                    sdkFailure("pipeline.source-changed", "The saved pipeline changed during inspection.")
                }

                reply.exitCode != 0 -> {
                    reports.failure(reply, request.target)
                }

                else -> {
                    Result.success(graphReader.read(canonical, request.pipeline))
                }
            }
        } finally {
            Files.deleteIfExists(canonical)
            Files.deleteIfExists(scratch)
        }
    }

    private fun selectedSource(request: PipelineRequest): Path? {
        val ref = request.pipeline
        if (ref.target != request.target || ref.uri.scheme != "file") return null
        return try {
            val path = Path.of(ref.uri).toRealPath()
            path.takeIf { it.startsWith(root) && Files.isRegularFile(it) && artefactDigest(it) == ref.identity }
        } catch (_: NoSuchFileException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    private fun unsupportedRun(request: PipelineRequest): String? =
        when {
            "run" !in channel.commands || "run pipeline" !in channel.commands -> {
                "registered pipeline execution with run -pipeline"
            }

            request.stageId != null || request.profile != null || request.inputs.isNotEmpty() -> {
                "pipeline stage execution or invocation-specific inputs and profiles"
            }

            else -> {
                null
            }
        }

    private fun approved(
        target: TargetRef,
        grant: ActionGrant?,
        action: String,
    ): Boolean = target.workspace == channel.workspace && grant?.approvesSdkAction(target, action) == true

    private fun unapproved(): Result<Nothing> =
        sdkFailure("pipeline.unapproved", "Approve the pipeline action for the selected Sarga workspace.")

    private fun projectCommand(vararg arguments: String): List<String> = listOf("-C", root.toString(), *arguments)

    private companion object {
        val supportedFormats = setOf("yaml", "yml", "sarga")
    }
}
