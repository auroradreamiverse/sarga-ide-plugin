package aurora.dreamiverse.sarga.ide.service.authoring.completion

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CompletionItem
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Range
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import com.fasterxml.jackson.databind.JsonNode

/** Decodes the indexed columns emitted by the schema 2 catalogue generator. */
internal class CatalogueTable(payload: JsonNode, private val dialect: SourceDialect) {
    private val columns = columns(payload)
    private val strings = payload.array("strings")
    private val parameters = payload.array("parameters")
    private val imports = payload.array("imports")
    private val placeholders = payload.array("placeholders")
    private val modules = payload.array("modules")

    fun fingerprints(): Map<String, String> = buildMap {
        for (module in modules) {
            val id = module.text("id")
            val fingerprint = module.text("exportFingerprint")
            require(id.isNotBlank() && fingerprint.matches(sha256) && put(id, fingerprint) == null) {
                "Invalid or duplicate catalogue module $id."
            }
        }
    }

    fun entries(): Map<String, TemplateEntry> = buildMap {
        for (module in modules) {
            val moduleId = module.text("id")
            for (row in module.array("entries")) {
                require(row.isArray && row.size() == columns.size) { "Invalid completion row for $moduleId." }
                val entry = entry(moduleId, row)
                require(put(entry.exportId, entry) == null) { "Duplicate completion export ${entry.exportId}." }
            }
        }
    }

    private fun entry(moduleId: String, row: JsonNode): TemplateEntry {
        val owner = row.string("owner")
        val name = row.column("name").textValue() ?: error("Missing completion name.")
        val labelNode = row.column("label")
        val label = if (labelNode.isNull) name else labelNode.textValue() ?: error("Invalid completion label for $name.")
        val kind = row.column("kind").textValue()
        require(kind in kinds) { "Invalid completion kind for $name." }

        val input =
            parameters
                .indexed(row.column("parameters"))
                ?.map { parameter ->
                    require(
                        parameter.isArray && parameter.size() == 3 &&
                            parameter[2].isInt && parameter[2].intValue() in 0..3,
                    ) {
                        "Invalid parameter for $name."
                    }
                    val type = strings.indexed(parameter[1])?.textValue() ?: error("Missing parameter type for $name.")
                    val argument = if (parameter[2].intValue() and 2 != 0) "vararg:$type" else type
                    val parameterName = parameter[0].textValue() ?: error("Missing parameter name for $name.")
                    argument to parameterName
                }.orEmpty()
        val qualifiedName = listOfNotNull(owner, name).joinToString(".")
        val receiver = row.string("receiver")
        val arguments = input.joinToString(",") { whitespace.replace(it.first, "") }
        val publicName = "${dialect.id}:$moduleId:$kind:$qualifiedName"
        val id = "$publicName:${receiver.orEmpty()}($arguments)"
        val exportId = if (kind == "type") publicName else id
        val declaredType = row.string("returnType")
        val call = row.string("insertion") ?: label
        val markers = placeholders.indexed(row.column("placeholders"))
        val (text, ranges) = snippet(call, markers)
        val importPaths =
            imports
                .indexed(row.column("imports"))
                ?.map { index ->
                    strings.indexed(index)?.textValue() ?: error("Missing import for $name.")
                }.orEmpty()

        val signature = signature(kind, label, input, declaredType)
        val item = CompletionItem(id, label, signature, text, importPaths, ranges, row.string("documentation"), null)
        return TemplateEntry(id, moduleId, exportId, dialect, owner, receiver, declaredType, item)
    }

    private fun signature(
        kind: String,
        label: String,
        input: List<Pair<String, String>>,
        type: String?,
    ): String? =
        if (kind == "function" || kind == "constructor") {
            label + input.joinToString(", ", "(", ")") { (argument, parameter) -> "$parameter: $argument" } +
                type?.let { ": $it" }.orEmpty()
        } else {
            type
        }

    private fun snippet(template: String, expected: JsonNode?): Pair<String, List<Range>> {
        val output = StringBuilder()
        val ranges = mutableListOf<Range>()
        var previous = 0
        for (marker in placeholder.findAll(template)) {
            val index = ranges.size
            val row = expected?.get(index)
            val value = escape.replace(marker.groupValues[2]) { it.groupValues[1] }
            require(row?.isArray == true && row.size() == 2 && row[0].isInt &&
                row[0].intValue() == index + 1 && row[0].asText() == marker.groupValues[1] && row[1].textValue() == value) {
                "Unexpected placeholder in completion snippet."
            }
            output.append(template, previous, marker.range.first)
            val start = output.length
            output.append(value)
            ranges += Range(start, output.length)
            previous = marker.range.last + 1
        }
        require(ranges.size == (expected?.size() ?: 0)) { "Missing completion snippet placeholder." }
        output.append(template, previous, template.length)
        return output.toString() to ranges
    }

    private fun JsonNode.column(name: String): JsonNode = get(columns.getValue(name))

    private fun JsonNode.string(name: String): String? =
        strings.indexed(column(name))?.let { value -> value.textValue() ?: error("Invalid string index for $name.") }

    private fun JsonNode.indexed(index: JsonNode): JsonNode? {
        if (index.isNull) return null
        require(index.isInt && index.intValue() in 0 until size()) { "Catalogue table index is out of range." }
        return get(index.intValue())
    }

    companion object {
        private val sha256 = Regex("[0-9a-f]{64}")
        private val whitespace = Regex("\\s+")
        private val placeholder = Regex("""\$\{([1-9][0-9]*):((?:\\.|[^\\}])*)}""")
        private val escape = Regex("""\\([\\$}])""")
        private val kinds = setOf("type", "constructor", "function", "value")
        private val fields = setOf(
            "owner", "name", "kind", "label", "parameters", "returnType", "insertion",
            "imports", "placeholders", "receiver", "documentation",
        )

        private fun columns(payload: JsonNode): Map<String, Int> {
            val names = payload.array("columns").map { it.textValue() ?: error("Invalid completion column.") }
            require(names.size == fields.size && names.toSet() == fields) { "Unsupported catalogue completion columns." }
            return names.withIndex().associate { it.value to it.index }
        }

        private fun JsonNode.array(name: String): JsonNode =
            required(name).also { require(it.isArray) { "Expected catalogue array '$name'." } }
    }
}
