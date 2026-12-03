package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineExport
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineGraph
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineHandoff
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineNode
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineProducer
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineSlot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineSource
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineStageDetails
import com.fasterxml.jackson.databind.JsonNode

/** Combines reviewed pages of the SDK graph, including producer addresses for repeatable inputs. */
internal class SdkResolvedPipelineGraph(
    private val pipeline: ArtefactRef,
) {
    private val stages = linkedMapOf<String, PipelineNode>()
    private val dependencies = linkedMapOf<String, MutableList<String>>()
    private val exports = mutableListOf<PipelineExport>()

    fun add(page: JsonNode) {
        for (stage in page.items("stages")) {
            val node = node(stage)
            require(stages.putIfAbsent(node.id, node) == null) { "Sarga repeated a pipeline stage." }
        }
        for (edge in page.items("edges")) {
            dependencies.getOrPut(sdkIdeText(edge, "consumer"), ::mutableListOf).add(sdkIdeText(edge, "producer"))
        }
        for (export in page.items("exports")) {
            exports +=
                PipelineExport(
                    sdkIdeText(export, "id"),
                    producer(export.required("producer")),
                    export.path("destination").textValue(),
                )
        }
    }

    fun build(
        revision: String,
        inputRevision: String,
        profile: String?,
    ): PipelineGraph {
        val handoffs =
            stages.values.flatMap { node ->
                checkNotNull(node.sdkStage).inputs.mapNotNull { input ->
                    input.producer?.takeIf { it.kind == "stage" }?.let {
                        PipelineHandoff(it.identity, checkNotNull(it.outputId), node.id, input.id, input.type)
                    }
                }
            }
        return PipelineGraph(
            pipeline,
            revision,
            stages.values.toList(),
            handoffs,
            dependencies = dependencies.mapValues { (_, producers) -> producers.distinct() },
            inputRevision = inputRevision,
            profile = profile,
            exports = exports.toList(),
        )
    }

    private fun node(stage: JsonNode): PipelineNode {
        val id = sdkIdeText(stage, "stageId")
        val details =
            PipelineStageDetails(
                sdkIdeText(stage, "taskId"),
                sdkIdeText(stage, "operationId"),
                checkNotNull(stage.optionalInt("operationVersion")),
                sdkIdeText(stage, "executorId"),
                stage.path("toolId").textValue(),
                stage.optionalInt("toolContractVersion"),
                stage.path("profileId").textValue(),
                stage.path("modelTarget").textValue(),
                slots(stage, "inputs"),
                slots(stage, "outputs"),
                stage.get("source")?.takeUnless(JsonNode::isNull)?.let {
                    PipelineSource(sdkIdeText(it, "file"), it.optionalInt("line"), it.optionalInt("column"))
                },
            )
        return PipelineNode(
            id,
            id,
            details.inputs.associate { it.id to it.type },
            details.outputs.associate { it.id to it.type },
            null,
            null,
            sdkStage = details,
        )
    }

    private fun slots(
        stage: JsonNode,
        field: String,
    ): List<PipelineSlot> =
        stage
            .items(field)
            .map { slot ->
                PipelineSlot(
                    sdkIdeText(slot, "id"),
                    sdkIdeText(slot, "typeId"),
                    slot.optionalInt("version"),
                    sdkIdeText(slot, "shape"),
                    slot.get("producer")?.takeUnless(JsonNode::isNull)?.let(::producer),
                )
            }.also { slots ->
                require(slots.distinctBy(PipelineSlot::id).size == slots.size) { "Sarga repeated a pipeline slot." }
            }

    private fun producer(value: JsonNode): PipelineProducer =
        PipelineProducer(sdkIdeText(value, "kind"), sdkIdeText(value, "identity"), value.path("outputId").textValue())

    private fun JsonNode.optionalInt(field: String): Int? =
        get(field)?.takeUnless(JsonNode::isNull)?.let {
            require(it.isInt) { "Sarga returned an invalid pipeline $field." }
            it.intValue()
        }
}
