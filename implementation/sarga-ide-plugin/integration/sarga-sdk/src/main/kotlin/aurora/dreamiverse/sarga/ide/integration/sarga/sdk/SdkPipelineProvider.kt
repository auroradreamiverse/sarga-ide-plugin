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
        if ("run" !in channel.commands || request.stageId != null || request.profile != null || request.inputs.isNotEmpty()) {
            return@SdkOperation channel.unsupported("pipeline stage execution or invocation-specific inputs and profiles")
        }
        val selected = request.registration
        if (selected == null || !selected.runnable || selected.ref != request.pipeline || !selected.id.startsWith(':')) {
            return@SdkOperation sdkFailure("pipeline.registration", "Select an exact runnable project pipeline from the CLI catalogue.")
        }
        val current = find(request.target, selected.id) { execute(channel, it) }
        if (current is Result.Failure) return@SdkOperation current
        if ((current as Result.Success).value != selected) {
            return@SdkOperation sdkFailure("pipeline.registration-changed", "Review the updated pipeline registration before launching.")
        }
        val logDir = root.resolve("build/sarga/ide").also { Files.createDirectories(it) }.toRealPath()
        require(logDir.startsWith(root)) { "The pipeline log directory must be inside the workspace." }
        val reply = execute(channel, projectCommand("run", "-pipeline", selected.id))
        val log = Files.createTempFile(logDir, "pipeline-$id-", ".log")
        Files.writeString(log, listOf(reply.output, reply.errors).filter(String::isNotBlank).joinToString("\n"))
        val receipt = ArtefactRef(log.toUri(), "log", artefactDigest(log), request.target, id, null)
        publish("pipeline", OperationPhase.RUNNING, outputs = listOf(receipt))
        if (reply.exitCode != 0) return@SdkOperation reports.failure(reply, request.target)
        Result.success(PipelineRun(null, request.pipeline, emptyMap(), listOf(receipt), emptyList()))
    }

    private fun graph(request: PipelineRequest, execute: (List<String>) -> SdkReply): Result<PipelineGraph> {
        if ("convert" !in channel.commands || request.pipeline.format.lowercase() !in supportedFormats) {
            return channel.unsupported("authored pipeline graph for this saved format")
        }
        val origin = selectedSource(request) ?: return sdkFailure("pipeline.source", "Select a current pipeline source in the workspace.")
        val scratch = Files.createTempDirectory("sarga-ide-pipeline-").toRealPath()
        val canonical = scratch.resolve("pipeline.yaml")
        return try {
            val reply = execute(projectCommand("convert", "--pipeline", origin.toString(), "--to", "yaml", "--output", canonical.toString()))
            if (reply.exitCode != 0) reports.failure(reply, request.target)
            else if (artefactDigest(origin) != request.pipeline.identity) {
                sdkFailure("pipeline.source-changed", "The saved pipeline changed during inspection.")
            } else {
                Result.success(graphReader.read(canonical, request.pipeline))
            }
        } finally {
            Files.deleteIfExists(canonical)
            Files.deleteIfExists(scratch)
        }
    }

    private fun selectedSource(request: PipelineRequest): Path? {
        val ref = request.pipeline
        if (ref.target != request.target || ref.uri.scheme != "file") return null
        val path = Path.of(ref.uri).toRealPath()
        return path.takeIf { it.startsWith(root) && Files.isRegularFile(it) && artefactDigest(it) == ref.identity }
    }

    private fun find(target: TargetRef, id: String, execute: (List<String>) -> SdkReply): Result<PipelineEntry?> {
        var cursor: String? = null
        do {
            when (val result = catalogue.page(target, id, cursor, execute)) {
                is Result.Failure -> return result
                is Result.Success -> {
                    result.value.items.firstOrNull { it.id == id }?.let { return Result.success(it) }
                    cursor = result.value.next
                }
            }
        } while (cursor != null)
        return Result.success(null)
    }

    private fun approved(target: TargetRef, grant: ActionGrant?, action: String): Boolean =
        grant != null && grant.trusted && grant.action == action && grant.workspace == target.workspace &&
            target.workspace == channel.workspace && grant.selectionFingerprint == target.graphFingerprint &&
            grant.selectionFingerprint.isNotBlank() && grant.confirmation.isNotBlank()

    private fun unapproved(): Result<Nothing> =
        sdkFailure("pipeline.unapproved", "Approve the pipeline action for the selected Sarga workspace.")

    private fun projectCommand(vararg arguments: String): List<String> = listOf("-C", root.toString(), *arguments)

    private companion object {
        val supportedFormats = setOf("yaml", "yml", "sarga")
    }
}
