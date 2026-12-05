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
    private val exports = linkedMapOf<String, PipelineExport>()

    fun add(page: JsonNode) {
        for (stage in page.items("stages")) {
            val node = node(stage)
            require(stages.putIfAbsent(node.id, node) == null) { "Sarga repeated a pipeline stage." }
        }
        for (edge in page.items("edges")) {
            dependencies.getOrPut(sdkIdeText(edge, "consumer"), ::mutableListOf).add(sdkIdeText(edge, "producer"))
        }
        for (export in page.items("exports")) {
            val id = sdkIdeText(export, "id")
            val entry =
                PipelineExport(
                    id,
                    sdkPipelineProducer(export.required("producer")),
                    export.path("destination").textValue(),
                )
            require(exports.putIfAbsent(id, entry) == null) { "Sarga repeated a pipeline export." }
        }
    }

    fun build(
        revision: String,
        inputRevision: String,
        profile: String?,
    ): PipelineGraph {
        require(
            dependencies.all { (consumer, producers) ->
                consumer in stages && producers.all(stages::containsKey)
            },
        ) {
            "Sarga returned a dependency for an undisclosed pipeline stage."
        }
        exports.values.forEach { if (it.producer.kind == "stage") declaredOutput(it.producer) }
        val handoffs =
            stages.values.flatMap { node ->
                checkNotNull(node.sdkStage).inputs.mapNotNull { input ->
                    input.producer?.takeIf { it.kind == "stage" }?.let { producer ->
                        val output = declaredOutput(producer)
                        require(
                            output.type == input.type && (input.version == null || output.version == input.version),
                        ) {
                            "Sarga returned incompatible contracts for a pipeline handoff."
                        }
                        PipelineHandoff(producer.identity, output.id, node.id, input.id, input.type)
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
            exports = exports.values.toList(),
        )
    }

    private fun declaredOutput(producer: PipelineProducer): PipelineSlot {
        val outputs = stages[producer.identity]?.sdkStage?.outputs.orEmpty()
        return requireNotNull(outputs.singleOrNull { it.id == producer.outputId }) {
            "Sarga returned a reference to an undisclosed pipeline output."
        }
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
                sdkPipelineSlots(stage, "inputs"),
                sdkPipelineSlots(stage, "outputs"),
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
}

private fun JsonNode.optionalInt(field: String): Int? =
    get(field)?.takeUnless(JsonNode::isNull)?.let {
        require(it.isInt && it.intValue() > 0) { "Sarga returned an invalid pipeline $field." }
        it.intValue()
    }

internal fun sdkPipelineSlots(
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
                slot.get("producer")?.takeUnless(JsonNode::isNull)?.let(::sdkPipelineProducer),
            )
        }.also { slots ->
            require(slots.distinctBy(PipelineSlot::id).size == slots.size) { "Sarga repeated a pipeline slot." }
        }

private fun sdkPipelineProducer(value: JsonNode): PipelineProducer =
    PipelineProducer(sdkIdeText(value, "kind"), sdkIdeText(value, "identity"), value.path("outputId").textValue())
