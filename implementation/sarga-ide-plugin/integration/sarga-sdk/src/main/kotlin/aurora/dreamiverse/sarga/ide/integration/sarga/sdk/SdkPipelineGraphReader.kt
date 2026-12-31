package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildHierarchyKind
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineAuthoredPort
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineAuthoredTarget
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineGraph
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineHandoff
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineNode
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import org.snakeyaml.engine.v2.api.Load
import org.snakeyaml.engine.v2.api.LoadSettings
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat

/** Projects the saved YAML declaration without evaluating targets or resolving SDK contracts. */
internal class SdkPipelineGraphReader {
    private val yaml =
        LoadSettings
            .builder()
            .setCodePointLimit(2_000_000)
            .setMaxAliasesForCollections(0)
            .build()
    private val json = ObjectMapper()

    fun read(
        file: Path,
        ref: ArtefactRef,
    ): PipelineGraph {
        val bytes = Files.newInputStream(file).use { it.readNBytes(MAX_BYTES + 1) }
        require(bytes.size <= MAX_BYTES) { "The saved pipeline is too large to preview." }
        val raw = bytes.inputStream().use { Load(yaml).loadFromInputStream(it) }
        val document = json.valueToTree<JsonNode>(raw)
        val revision = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))
        if (document.path("pipeline").isTextual) return orderedGraph(document, ref, revision)
        return structuredGraph(document, ref, revision)
    }

    private fun structuredGraph(
        document: JsonNode,
        ref: ArtefactRef,
        revision: String,
    ): PipelineGraph {
        val pipeline = document.path("pipeline")
        require(positiveVersion(document.path("schema_version")) == 1 && type(pipeline) != null) {
            "The CLI returned an unsupported pipeline document."
        }
        val declared = fields(pipeline.path("steps")) + fields(pipeline.path("compose"))
        val ids = declared.map { it.first }.toSet()
        require(declared.size == ids.size) { "The pipeline declaration contains duplicate node IDs." }
        val inputTypes = inputTypes(pipeline)
        val parameterTypes = parameterTypes(pipeline)
        val bindings =
            declared.associate { (id, node) ->
                val section = if (node.has("pipeline")) "inputs" else "bindings"
                id to fields(node.path(section))
            }
        val nodes =
            declared.map { (id, node) ->
                val operation = type(node.path("uses")) ?: type(node.path("pipeline"))
                val typedInputs = bindingTypes(bindings.getValue(id), inputTypes, parameterTypes)
                val parameters = node.path("parameters")
                val parameterBindings =
                    when {
                        node.has("pipeline") -> fields(parameters)
                        parameters.isMissingNode -> emptyList()
                        else -> listOf("parameters" to parameters)
                    }
                val typedParameters = bindingTypes(parameterBindings, inputTypes, parameterTypes)
                PipelineNode(
                    id,
                    operation?.let { "$id ($it)" } ?: id,
                    typedInputs,
                    emptyMap(),
                    null,
                    ref.source,
                    typedParameters,
                    authoredInputs = bindings.getValue(id).map { (name, value) -> authoredPort(name, value) },
                    authoredOutputs = fields(node.path("outputs")).map { (name, value) -> authoredPort(name, value) },
                )
            }
        val dependencies =
            declared
                .associate { (id, node) ->
                    id to node.path("needs").mapNotNull(JsonNode::textValue).filter(ids::contains)
                }.filterValues(List<String>::isNotEmpty)
        val diagnostic =
            sdkDiagnostic(
                "pipeline.authored-graph",
                "Showing authored declarations. Expanded compositions, inherited stages, overrides and resolved contracts require a CLI graph.",
            ).copy(severity = "info")
        return PipelineGraph(
            ref,
            revision,
            nodes,
            handoffs(bindings),
            false,
            dependencies,
            listOf(diagnostic),
        )
    }

    private fun handoffs(bindings: Map<String, List<Pair<String, JsonNode>>>): List<PipelineHandoff> =
        bindings.flatMap { (consumer, inputs) ->
            inputs.flatMap { (slot, binding) ->
                bindingItems(binding).mapNotNull { reference ->
                    val producer = reference.path("step").textValue()
                    val output = reference.path("output").textValue()
                    if (producer != null && producer in bindings && output != null) {
                        PipelineHandoff(producer, output, consumer, slot, null)
                    } else {
                        null
                    }
                }
            }
        }

    private fun inputTypes(pipeline: JsonNode): Map<String, String> =
        (fields(pipeline.path("inputs")) + fields(pipeline.path("tools")))
            .mapNotNull { (id, value) ->
                val contract = value.path("contract")
                val signature =
                    type(contract)
                        ?: type(contract.path("type"))
                        ?: type(contract.path("contract"))
                        ?: type(contract.path("portContract"))
                signature?.let { id to it }
            }.toMap()

    private fun parameterTypes(pipeline: JsonNode): Map<String, String> =
        fields(pipeline.path("parameters"))
            .mapNotNull { (id, value) -> type(value.path("type"))?.let { id to it } }
            .toMap()

    private fun bindingTypes(
        bindings: List<Pair<String, JsonNode>>,
        inputs: Map<String, String>,
        parameters: Map<String, String>,
    ): Map<String, String> =
        bindings
            .mapNotNull { (slot, binding) ->
                val types =
                    bindingItems(binding)
                        .map { item ->
                            when {
                                item.has("input") -> inputs[item.path("input").textValue()]
                                item.has("parameter") -> parameters[item.path("parameter").textValue()]
                                else -> type(item.path("literal").path("type"))
                            }
                        }.distinct()
                types.singleOrNull()?.let { slot to it }
            }.toMap()

    private fun bindingItems(binding: JsonNode): List<JsonNode> =
        if (binding.isArray) binding.toList() else listOf(binding)

    private fun type(value: JsonNode): String? {
        val id = value.path("id").textValue()?.takeIf(String::isNotBlank) ?: return null
        return positiveVersion(value.path("version"))?.let { version -> "$id@$version" }
    }

    private fun positiveVersion(value: JsonNode): Int? {
        if (!value.isIntegralNumber || !value.canConvertToInt()) return null
        return value.intValue().takeIf { it > 0 }
    }

    private companion object {
        const val MAX_BYTES = 8_000_000
    }
}

private val orderedTargets =
    mapOf(
        "component" to BuildHierarchyKind.COMPONENT,
        "assembly" to BuildHierarchyKind.ASSEMBLY,
        "pipeline" to BuildHierarchyKind.PIPELINE,
    )

private fun orderedGraph(
    document: JsonNode,
    ref: ArtefactRef,
    revision: String,
): PipelineGraph {
    val stages = document.path("steps")
    require(document.path("pipeline").textValue().isNotBlank() && stages.isArray) {
        "The saved pipeline must declare an ordered steps sequence."
    }
    val declared =
        stages.associateBy { stage ->
            requireNotNull(stage.path("id").textValue()?.takeIf(String::isNotBlank)) {
                "A pipeline step has no authored ID."
            }
        }
    require(declared.size == stages.size()) { "The pipeline declaration contains duplicate node IDs." }
    val diagnostics = mutableListOf<Diagnostic>()
    val edges = declared.flatMap { (id, stage) -> orderedHandoffs(id, stage, declared, diagnostics) }
    val nodes =
        declared.map { (id, stage) ->
            val target =
                orderedTargets.entries.firstNotNullOfOrNull { (field, kind) ->
                    stage.path(field).textValue()?.let { PipelineAuthoredTarget(kind, it) }
                }
            PipelineNode(
                id,
                target?.let { "$id (${it.selector})" } ?: id,
                emptyMap(),
                emptyMap(),
                null,
                ref.source,
                authoredInputs = fields(stage.path("inputs")).map { (name, value) -> authoredPort(name, value) },
                authoredOutputs = fields(stage.path("outputs")).map { (name, value) -> authoredPort(name, value) },
                authoredTarget = target,
            )
        }
    val dependencies =
        edges.groupBy(PipelineHandoff::toNode) { it.fromNode }.mapValues { (_, producers) ->
            producers.distinct()
        }
    return PipelineGraph(ref, revision, nodes, edges, false, dependencies, diagnostics)
}

private fun authoredPort(
    name: String,
    value: JsonNode,
): PipelineAuthoredPort = PipelineAuthoredPort(name, value.path("path").textValue())

private fun orderedHandoffs(
    consumer: String,
    stage: JsonNode,
    declarations: Map<String, JsonNode>,
    diagnostics: MutableList<Diagnostic>,
): List<PipelineHandoff> =
    fields(stage.path("inputs")).mapNotNull { (slot, binding) ->
        val producer = binding.path("step").textValue()
        val output = binding.path("output").textValue()
        if (producer == null && output == null && binding.path("path").isTextual) return@mapNotNull null
        val upstream = producer?.takeUnless { it == consumer }
        val outputs = declarations[upstream]?.path("outputs")
        if (upstream != null && output != null && outputs?.has(output) == true) {
            PipelineHandoff(upstream, output, consumer, slot, null)
        } else {
            diagnostics.add(
                sdkDiagnostic(
                    "pipeline.authored-reference",
                    "Step '$consumer' input '$slot' references an unresolved producer or output.",
                ).copy(severity = "warning"),
            )
            null
        }
    }

private fun fields(node: JsonNode): List<Pair<String, JsonNode>> = node.properties().map { it.key to it.value }
