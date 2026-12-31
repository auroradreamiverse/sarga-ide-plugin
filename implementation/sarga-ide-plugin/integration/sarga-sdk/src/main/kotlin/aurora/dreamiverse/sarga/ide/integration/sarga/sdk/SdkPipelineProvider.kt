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
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PublicPipelineLaunch
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkPipelineAccess
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SharedRunAccess
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path

internal class SdkPipelineProvider(
    private val channel: SdkConnection,
    private val reports: SdkResultMapper,
) : SdkPipelineAccess,
    SharedRunAccess by SdkSharedRunProgress(channel) {
    private val root = Path.of(channel.workspace.root).toRealPath()
    private val catalogue = SdkPipelineCatalogue(channel, reports)
    private val graphReader = SdkPipelineGraphReader()
    private val resolved = SdkResolvedPipeline(channel)

    override fun list(
        target: TargetRef,
        cursor: String?,
    ): Result<Page<PipelineEntry>> =
        if (target.workspace == channel.workspace) {
            catalogue.page(target, null, cursor)
        } else {
            sdkFailure("sdk.workspace", "Select the active IDE workspace revision.")
        }

    override fun discover(query: PipelineQuery): Result<Page<PipelineEntry>> =
        if (channel.approvedPipeline(query.target, query.grant, "pipeline.discover")) {
            catalogue.page(query.target, query.term, query.cursor)
        } else {
            unapprovedPipeline()
        }

    override fun graph(request: PipelineRequest): Result<PipelineGraph> =
        try {
            if (channel.approvedPipeline(request.target, request.grant, "pipeline.inspect")) {
                inspect(request)
            } else {
                unapprovedPipeline()
            }
        } catch (failure: Exception) {
            sdkFailure("pipeline.graph", failure, "The saved pipeline could not be inspected.")
        }

    override fun run(request: PipelineRequest): Operation<PipelineRun> =
        SdkOperation("pipeline") {
            val action = if (request.stageId == null) "pipeline.run" else "pipeline.stage"
            if (!channel.approvedPipeline(request.target, request.grant, action)) {
                return@SdkOperation unapprovedPipeline()
            }
            if (request.authoredPreview) {
                return@SdkOperation sdkFailure(
                    "pipeline.preview",
                    "Choose a runnable registration to start a pipeline.",
                )
            }
            val current = registration(request) { execute(channel, it) }
            if (current is Result.Failure) return@SdkOperation current
            val scope =
                if (request.graphRevision != null ||
                    hasReviewedInputs(request)
                ) {
                    resolved.scope(request)
                } else {
                    null
                }
            if (request.graphRevision != null || scope != null) {
                if (scope == null || request.graphRevision == null) {
                    return@SdkOperation sdkFailure(
                        "pipeline.graph-required",
                        "Review the resolved SDK graph before running the pipeline.",
                    )
                }
                return@SdkOperation resolved.run(scope, request, this) { selectedSource(request) != null }
            }
            val unsupported = unsupportedRun(request)
            if (unsupported != null) return@SdkOperation channel.unsupported(unsupported)
            runPublicPipeline(request, channel, reports)
        }

    private fun inspect(request: PipelineRequest): Result<PipelineGraph> {
        if (request.authoredPreview) return previewSavedYaml(request)
        return resolved.scope(request, discovery = true)?.let { scope ->
            when (val current = registration(request) { channel.execute(it) }) {
                is Result.Failure -> {
                    current
                }

                is Result.Success -> {
                    val graph = resolved.graph(scope, request)
                    if (selectedSource(request) != null) {
                        graph
                    } else {
                        sdkFailure("pipeline.source-changed", "The saved pipeline changed during inspection.")
                    }
                }
            }
        } ?: authoredGraph(request)
    }

    private fun previewSavedYaml(request: PipelineRequest): Result<PipelineGraph> {
        val origin =
            selectedSource(request)
                ?: return sdkFailure("pipeline.source-changed", "Choose the current saved YAML definition.")
        val format =
            origin.fileName
                .toString()
                .substringAfterLast('.')
                .lowercase()
        return if (format !in yamlFormats) {
            sdkFailure("pipeline.source-format", "Choose a saved YAML pipeline definition.")
        } else {
            val owner = SdkBuildScope.resolve(request.target).root
            val registration = request.registration
            when {
                !origin.startsWith(owner) -> {
                    sdkFailure("pipeline.source", "Choose a pipeline in the selected Sarga project.")
                }

                registration != null &&
                    (registration.ref != request.pipeline || registration.revision != catalogue.revision(owner)) -> {
                    sdkFailure("pipeline.registration-changed", "Refresh the current pipeline registration.")
                }

                else -> {
                    val graph = graphReader.read(origin, request.pipeline)
                    if (graph.revision == request.pipeline.identity && selectedSource(request) == origin) {
                        Result.success(graph)
                    } else {
                        sdkFailure("pipeline.source-changed", "The saved pipeline changed during inspection.")
                    }
                }
            }
        }
    }

    private fun registration(
        request: PipelineRequest,
        execute: (List<String>) -> SdkReply,
    ): Result<Unit> {
        val selected =
            request.registration
                ?.takeIf { it.ref == request.pipeline && it.runnable && it.id.startsWith(':') }
                ?: return sdkFailure(
                    "pipeline.registration",
                    "Select an exact runnable project pipeline from the CLI catalogue.",
                )
        return when (val current = catalogue.find(request.target, selected.id, execute)) {
            is Result.Failure -> {
                current
            }

            is Result.Success -> {
                if (current.value == selected && selectedSource(request) != null) {
                    Result.success(Unit)
                } else {
                    sdkFailure(
                        "pipeline.registration-changed",
                        "Review the updated pipeline registration before launching.",
                    )
                }
            }
        }
    }

    private fun authoredGraph(request: PipelineRequest): Result<PipelineGraph> {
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
        val origin = selectedSource(request)
        return when {
            unsupported != null -> channel.unsupported(unsupported)
            origin == null -> sdkFailure("pipeline.source", "Select a current pipeline source in the workspace.")
            else -> convertSource(request, origin)
        }
    }

    private fun convertSource(
        request: PipelineRequest,
        origin: Path,
    ): Result<PipelineGraph> {
        val scratch = Files.createTempDirectory("sarga-ide-pipeline-").toRealPath()
        val canonical = scratch.resolve("pipeline.yaml")
        return try {
            val reply =
                channel.execute(
                    projectCommand(
                        request.target,
                        "convert",
                        "--pipeline",
                        origin.toString(),
                        "--to",
                        "yaml",
                        "--output",
                        canonical.toString(),
                    ),
                )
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
            "run" !in channel.commands || channel.commands.none { it in publicPipelineCommands } -> {
                "registered pipeline execution with run -pipeline"
            }

            hasReviewedInputs(request) -> {
                "pipeline stage execution or invocation-specific inputs and profiles"
            }

            else -> {
                null
            }
        }

    private companion object {
        val publicPipelineCommands = setOf("run pipeline", "run pipeline list")
        val yamlFormats = setOf("yaml", "yml")
        val supportedFormats = setOf("yaml", "yml", "sarga")
    }
}

private fun unapprovedPipeline(): Result<Nothing> =
    sdkFailure("pipeline.unapproved", "Approve the pipeline action for the selected Sarga workspace.")

private fun SdkConnection.approvedPipeline(
    target: TargetRef,
    grant: ActionGrant?,
    action: String,
): Boolean = target.workspace == workspace && grant?.approvesSdkAction(target, action) == true

private fun SdkOperation<PipelineRun>.runPublicPipeline(
    request: PipelineRequest,
    channel: SdkConnection,
    reports: SdkResultMapper,
): Result<PipelineRun> {
    val selector = checkNotNull(request.registration).id
    val owner = SdkBuildScope.resolve(request.target).root
    val invocation =
        PipelineRun(
            null,
            request.pipeline,
            emptyMap(),
            emptyList(),
            emptyList(),
            launch = PublicPipelineLaunch(owner.toUri(), channel.handle, selector),
        )
    val logDir = channel.outputDirectory("build/sarga/ide")
    val reply =
        execute(channel, listOf("-C", owner.toString(), "run", "-pipeline", selector)) {
            publish("pipeline", OperationPhase.RUNNING, snapshot = invocation)
        }
    val log = Files.createTempFile(logDir, "pipeline-$id-", ".log")
    val text = listOf(reply.output, reply.errors).filter(String::isNotBlank).joinToString("\n")
    Files.writeString(log, text)
    val receipt = ArtefactRef(log.toUri(), "log", artefactDigest(log), request.target, id, null)
    val outcome = publicPipelineOutcome(reply, receipt)
    val completed = invocation.copy(evidence = listOf(receipt), outcome = outcome)
    publish("pipeline", OperationPhase.RUNNING, snapshot = completed, outputs = listOf(receipt))
    return if (reply.exitCode != 0) {
        reports.failure(reply, request.target, receipt.takeIf { text.isNotBlank() })
    } else {
        Result.success(completed)
    }
}

private fun hasReviewedInputs(request: PipelineRequest): Boolean =
    request.stageId != null || request.profile != null ||
        request.inputs.isNotEmpty() || request.inputBindings.orEmpty().isNotEmpty()

private fun projectCommand(
    target: TargetRef,
    vararg arguments: String,
): List<String> = listOf("-C", SdkBuildScope.resolve(target).root.toString(), *arguments)
