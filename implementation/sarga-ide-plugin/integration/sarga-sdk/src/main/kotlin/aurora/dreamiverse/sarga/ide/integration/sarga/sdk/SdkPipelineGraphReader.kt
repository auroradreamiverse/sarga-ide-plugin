package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineGraph
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineHandoff
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineNode
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import org.snakeyaml.engine.v2.api.Load
import org.snakeyaml.engine.v2.api.LoadSettings
import java.nio.file.Files
import java.nio.file.Path

/** Projects the documented Sarga CLI conversion output. The SDK owns source parsing and resolution. */
internal class SdkPipelineGraphReader {
    private val yaml = LoadSettings.builder().setCodePointLimit(2_000_000).setMaxAliasesForCollections(0).build()
    private val json = ObjectMapper()

    fun read(file: Path, ref: ArtefactRef): PipelineGraph {
        val raw = Files.newInputStream(file).use { Load(yaml).loadFromInputStream(it) }
        val document = json.valueToTree<JsonNode>(raw)
        val pipeline = document.path("pipeline")
        require(document.path("schema_version").intValue() == 1 && type(pipeline) != null) {
            "The CLI returned an unsupported pipeline document."
        }
        val steps = pipeline.path("steps").properties().map { it.key to it.value }
        val compositions = pipeline.path("compose").properties().map { it.key to it.value }
        val declared = steps + compositions
        val ids = declared.map { it.first }.toSet()
        require(declared.size == ids.size) { "The pipeline declaration contains duplicate node IDs." }
        val inputTypes = inputTypes(pipeline)
        val bindings = declared.associate { (id, node) -> id to bindings(node) }
        val nodes = declared.map { (id, node) ->
            val operation = type(node.path("uses")) ?: type(node.path("pipeline"))
            val typedInputs = bindings.getValue(id).mapNotNull { (slot, binding) ->
                val actual = binding.path("input").textValue() ?: binding.path("parameter").textValue()
                val declaredType = inputTypes[actual] ?: type(binding.path("literal").path("type"))
                declaredType?.let { slot to it }
            }.toMap()
            PipelineNode(id, operation?.let { "$id ($it)" } ?: id, typedInputs, emptyMap(), null, ref.source)
        }
        val handoffs = bindings.flatMap { (consumer, inputs) ->
            inputs.flatMap { (slot, binding) ->
                val references = if (binding.isArray) binding.toList() else listOf(binding)
                references.mapNotNull { reference ->
                    val producer = reference.path("step").textValue()
                    val output = reference.path("output").textValue()
                    if (producer != null && producer in ids && output != null) {
                        PipelineHandoff(producer, output, consumer, slot, null)
                    } else {
                        null
                    }
                }
            }
        }
        val dependencies = declared.associate { (id, node) ->
            id to node.path("needs").mapNotNull(JsonNode::textValue).filter(ids::contains)
        }.filterValues(List<String>::isNotEmpty)
        val diagnostic = sdkDiagnostic(
            "pipeline.authored-graph",
            "Showing authored declarations. Expanded compositions, inherited stages, overrides and resolved contracts require a CLI graph.",
        ).copy(severity = "info")
        return PipelineGraph(ref, artefactDigest(file), nodes, handoffs, false, dependencies, listOf(diagnostic))
    }

    private fun inputTypes(pipeline: JsonNode): Map<String, String> {
        val parameters = pipeline.path("parameters").properties().mapNotNull { (id, value) ->
            type(value.path("type"))?.let { id to it }
        }
        val declarations = (pipeline.path("inputs").properties() + pipeline.path("tools").properties()).mapNotNull { (id, value) ->
            val contract = value.path("contract")
            val signature = type(contract) ?: type(contract.path("type")) ?: type(contract.path("contract"))
            signature?.let { id to it }
        }
        return (parameters + declarations).toMap()
    }

    private fun bindings(node: JsonNode): List<Pair<String, JsonNode>> {
        val sections = if (node.has("pipeline")) listOf("parameters", "inputs") else listOf("bindings")
        val named = sections.flatMap { section -> node.path(section).properties().map { it.key to it.value } }
        return if (!node.has("pipeline") && node.has("parameters")) named + ("parameters" to node.path("parameters")) else named
    }

    private fun type(value: JsonNode): String? {
        val id = value.path("id").textValue() ?: return null
        val version = value.path("version").intValue()
        return if (id.isNotBlank() && version > 0) "$id@$version" else null
    }
}
