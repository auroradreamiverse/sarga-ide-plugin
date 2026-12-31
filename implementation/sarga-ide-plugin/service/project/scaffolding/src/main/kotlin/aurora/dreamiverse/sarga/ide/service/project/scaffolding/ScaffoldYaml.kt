package aurora.dreamiverse.sarga.ide.service.project.scaffolding

import org.snakeyaml.engine.v2.api.Load
import org.snakeyaml.engine.v2.api.LoadSettings

private const val MAX_YAML_CODE_POINTS = 256 * 1024
private val stableId = Regex("[a-z][a-z0-9]*(?:-[a-z0-9]+)*")
private val folderName = Regex("[a-zA-Z0-9][a-zA-Z0-9_-]*")
private val placeholder = Regex("\\{([a-z][a-z0-9-]*)}")

internal class ScaffoldYaml(
    private val context: String,
    private val fields: Map<*, *>,
) {
    fun enforce(vararg supported: String) {
        val unexpected = fields.keys - supported.toSet()
        require(unexpected.isEmpty()) { "$context contains unknown fields: ${unexpected.joinToString()}." }
    }

    fun text(key: String): String = checkNotNull(optionalText(key)) { "$context requires $key." }

    fun optionalText(key: String): String? =
        fields[key]?.let { value ->
            require(value is String && value.isNotBlank()) { "$context field $key must be nonempty text." }
            value
        }

    fun revision(key: String): Int {
        val value = fields[key]
        require(value is Int && value > 0) { "$context field $key must be a positive integer." }
        return value
    }

    fun flag(key: String): Boolean {
        val value = fields[key]
        require(value is Boolean) { "$context field $key must be a boolean." }
        return value
    }

    fun texts(key: String): List<String> =
        items(key).mapIndexed { index, value ->
            require(value is String && value.isNotBlank()) { "$context $key entry $index must be nonempty text." }
            value
        }

    fun entries(key: String): List<ScaffoldYaml> =
        items(key).mapIndexed { index, value ->
            node("$context.$key[$index]", value)
        }

    private fun items(key: String): List<*> {
        val value = fields[key] ?: return emptyList<Any>()
        require(value is List<*>) { "$context field $key must be a list." }
        return value
    }

    companion object {
        private val settings =
            LoadSettings
                .builder()
                .setAllowDuplicateKeys(false)
                .setMaxAliasesForCollections(0)
                .setCodePointLimit(MAX_YAML_CODE_POINTS)
                .build()

        fun parse(
            path: String,
            data: ByteArray,
        ): ScaffoldYaml = node(path, Load(settings).loadFromString(data.decodeToString(throwOnInvalidSequence = true)))

        private fun node(
            context: String,
            value: Any?,
        ): ScaffoldYaml {
            require(value is Map<*, *>) { "$context must be a YAML mapping." }
            return ScaffoldYaml(context, value)
        }
    }
}

internal fun scaffoldId(id: String): String {
    require(stableId.matches(id)) { "Invalid scaffold ID '$id'." }
    return id
}

internal fun scaffoldFolder(name: String): String {
    require(folderName.matches(name)) { "Invalid suggested folder name '$name'." }
    return name
}

internal fun scaffoldRelative(path: String): String {
    require(
        path.split('/').all { part ->
            part.isNotBlank() && part != "." && part != ".." && part.none { it in "\\:" || it.isISOControl() }
        },
    ) { "Scaffold path '$path' must stay relative to its owner." }
    return path
}

internal fun scaffoldPlacement(
    path: String,
    folderIds: Set<String>,
): String {
    val relative = scaffoldRelative(path)
    val identifiers = placeholder.findAll(path).map { it.groupValues[1] }.toList()
    val literals = placeholder.replace(path, "")
    require(folderIds.containsAll(identifiers) && '{' !in literals && '}' !in literals) {
        "Scaffold path '$path' specifies an unknown folder field."
    }
    return relative
}

internal fun <T> List<T>.unique(
    field: String,
    identity: (T) -> String,
): List<T> {
    require(map(identity).distinct().size == size) { "Duplicate scaffold $field." }
    return this
}

internal fun resolveScaffoldPath(
    rule: String,
    folders: Map<String, String>,
): String =
    scaffoldRelative(
        placeholder.replace(rule) { match ->
            checkNotNull(folders[match.groupValues[1]]) { "A required scaffold folder name is missing." }
        },
    )
