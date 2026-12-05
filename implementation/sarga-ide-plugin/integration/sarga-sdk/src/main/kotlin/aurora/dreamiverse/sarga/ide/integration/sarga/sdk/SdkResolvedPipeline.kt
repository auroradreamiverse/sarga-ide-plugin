package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineGraph
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineRun
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineSlot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import java.util.UUID

/** Uses the installed CLI to inspect and execute the graph admitted for the selected registration. */
internal class SdkResolvedPipeline(
    private val channel: SdkConnection,
) {
    private val saved = SdkSavedReceipts(channel)

    fun graph(
        scope: SdkBuildScope,
        request: PipelineRequest,
    ): Result<PipelineGraph> {
        val pipeline = checkNotNull(request.registration).id
        val separateTarget = scope.target.sdkTargetId() != pipeline
        val requests = channel.ideAt(scope.root).discoveryRequests(scope.target, includeTarget = separateTarget)
        return graph(requests, request)
    }

    fun scope(
        request: PipelineRequest,
        discovery: Boolean = false,
    ): SdkBuildScope? {
        if (request.registration?.runnable != true || "ide" !in channel.commands) return null
        return if (discovery) SdkBuildScope.resolve(request.target) else saved.scope(request.target)
    }

    fun run(
        scope: SdkBuildScope,
        request: PipelineRequest,
        operation: SdkOperation<PipelineRun>,
        sourceCurrent: () -> Boolean,
    ): Result<PipelineRun> {
        val requests = pipelineRequests(scope, request)
        val pipeline = checkNotNull(request.registration).id
        return when (val live = graph(requests, request)) {
            is Result.Failure -> {
                live
            }

            is Result.Success -> {
                val graph = live.value
                if (graph.revision != request.graphRevision || !sourceCurrent()) {
                    sdkFailure("pipeline.graph-changed", "Review the current resolved pipeline before running it.")
                } else {
                    when (val verified = bindings(scope, pipeline, graph, request)) {
                        is Result.Failure -> verified
                        is Result.Success -> start(scope, request, graph, verified.value, requests, operation)
                    }
                }
            }
        }
    }

    private fun pipelineRequests(
        scope: SdkBuildScope,
        request: PipelineRequest,
    ): SdkIdeRequests {
        val pipeline = checkNotNull(request.registration).id
        val hasSeparateTarget = scope.target.sdkTargetId() != pipeline
        return channel.ideAt(scope.root).projectRequests(scope.target, includeTarget = hasSeparateTarget)
    }

    private fun start(
        scope: SdkBuildScope,
        request: PipelineRequest,
        graph: PipelineGraph,
        bindings: Map<String, String>,
        requests: SdkIdeRequests,
        operation: SdkOperation<PipelineRun>,
    ): Result<PipelineRun> {
        val pipeline = checkNotNull(request.registration).id
        val payload =
            buildMap {
                put("pipelineRef", pipeline)
                put("graphRevision", graph.revision)
                put("inputBindings", bindings)
                put(
                    "review",
                    mapOf(
                        "planId" to pipeline,
                        "planRevision" to graph.revision,
                        "authorizationRef" to UUID.randomUUID().toString(),
                    ),
                )
                request.stageId?.let { put("stageId", it) }
                request.profile?.let { put("profileId", it) }
            }
        if (operation.isCancelled) return sdkCancelled()
        return when (val admitted = requests.start("pipeline.start", payload)) {
            is Result.Failure -> {
                admitted
            }

            is Result.Success -> {
                val native = admitted.value
                operation.cancelThrough(native::cancel)
                val events = SdkPipelineRunEvents(scope, pipeline, graph, native.id, operation, request.stageId)
                events.finish(native.observe(events::event))
            }
        }
    }

    fun graph(
        requests: SdkIdeRequests,
        request: PipelineRequest,
    ): Result<PipelineGraph> {
        val registration = checkNotNull(request.registration).id
        val decoder = SdkResolvedPipelineGraph(request.pipeline)
        val selection =
            buildMap {
                put("pipelineRef", registration)
                request.profile?.let { put("profileId", it) }
            }
        val cursors = mutableSetOf<String>()
        var cursor: String? = null
        var revision: String? = null
        var inputRevision: String? = null
        var profile: String? = null
        do {
            val payload = selection + cursor?.let { mapOf("cursor" to it) }.orEmpty()
            val page =
                when (val result = requests.query("pipeline.graph", payload)) {
                    is Result.Failure -> return result
                    is Result.Success -> result.value
                }
            require(sdkIdeText(page, "pipelineRef") == registration && requests.matchesScope(page.required("scope"))) {
                "Sarga resolved a different pipeline or target."
            }
            if (revision == null) {
                revision = sdkIdeText(page, "graphRevision")
                inputRevision = sdkIdeText(page, "inputRevision")
                profile = page.path("profileId").textValue()
                require(request.profile == null || profile == request.profile) {
                    "Sarga resolved a different pipeline profile."
                }
            } else {
                require(
                    sdkIdeText(page, "graphRevision") == revision &&
                        sdkIdeText(page, "inputRevision") == inputRevision &&
                        page.path("profileId").textValue() == profile,
                ) {
                    "Sarga changed the resolved graph or its declared inputs while paging."
                }
            }
            decoder.add(page)
            cursor = if (page.hasNonNull("nextCursor")) sdkIdeText(page, "nextCursor") else null
            require(cursor == null || cursors.add(cursor)) { "Sarga repeated a graph cursor." }
        } while (cursor != null)
        return Result.success(decoder.build(checkNotNull(revision), checkNotNull(inputRevision), profile))
    }

    private fun bindings(
        scope: SdkBuildScope,
        pipeline: String,
        graph: PipelineGraph,
        request: PipelineRequest,
    ): Result<Map<String, String>> {
        val stage = graph.nodes.singleOrNull { it.id == request.stageId }?.sdkStage
        val required = stage?.inputs.orEmpty().filter { it.producer?.kind == "stage" }
        val selected = request.inputBindings
        return when {
            request.stageId != null && stage == null -> {
                sdkFailure("pipeline.stage", "Select an exact stage in the reviewed graph.")
            }

            request.inputs.isNotEmpty() || selected.keys != required.map { it.id }.toSet() -> {
                sdkFailure(
                    "pipeline.inputs",
                    "Select one saved receipt for each stage output used by the reviewed stage.",
                )
            }

            selected.values.any { it.target != request.target } -> {
                sdkFailure("pipeline.input-target", "Select saved receipts from the reviewed pipeline target.")
            }

            else -> {
                verifyInputs(scope, pipeline, graph.revision, required, selected)
            }
        }
    }

    private fun verifyInputs(
        scope: SdkBuildScope,
        pipeline: String,
        revision: String,
        required: List<PipelineSlot>,
        selected: Map<String, ArtefactRef>,
    ): Result<Map<String, String>> {
        val receiptIds = linkedMapOf<String, String>()
        for (port in required) {
            when (val id = verifyInput(scope, pipeline, revision, port, selected.getValue(port.id))) {
                is Result.Failure -> return id
                is Result.Success -> receiptIds[port.id] = id.value
            }
        }
        return Result.success(receiptIds)
    }

    private fun verifyInput(
        scope: SdkBuildScope,
        pipeline: String,
        revision: String,
        port: PipelineSlot,
        ref: ArtefactRef,
    ): Result<String> {
        val receipt =
            ref.receiptId?.takeIf(String::isNotBlank)
                ?: return sdkFailure("pipeline.input-receipt", "Select the saved SDK receipt for ${port.id}.")
        val producer = checkNotNull(port.producer)
        val expected =
            mapOf(
                "pipelineRef" to pipeline,
                "workflowGraphRevision" to revision,
                "stageId" to producer.identity,
                "workflowOutputId" to producer.outputId,
                "formatVersion" to port.version?.toString(),
            )
        return when (val result = saved.open(scope, ref)) {
            is Result.Failure -> {
                result
            }

            is Result.Success -> {
                if (ref.format == port.type && expected.all { (key, value) -> result.value.metadata[key] == value }) {
                    Result.success(receipt)
                } else {
                    sdkFailure(
                        "pipeline.input-producer",
                        "The receipt for ${port.id} differs from the reviewed producer or contract.",
                    )
                }
            }
        }
    }
}
