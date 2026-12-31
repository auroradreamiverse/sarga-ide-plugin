package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildMeasurementBinding
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildMeasurementQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildMeasurementSection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildMeasurementSet
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildMeasurementValue
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildMeasurementVariant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.FileHash
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import com.fasterxml.jackson.databind.JsonNode
import org.snakeyaml.engine.v2.api.Load
import org.snakeyaml.engine.v2.api.LoadSettings
import org.snakeyaml.engine.v2.exceptions.YamlEngineException
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat

/** Reads measurement declarations attached to one published Sarga operation. */
internal class SdkBuildMeasurements {
    private val yaml =
        LoadSettings
            .builder()
            .setCodePointLimit(MAX_BYTES)
            .setMaxAliasesForCollections(0)
            .build()

    fun read(query: BuildMeasurementQuery): Result<BuildMeasurementSet> =
        try {
            val root = Path.of(query.workspace.root).toRealPath()
            val project = requireNotNull(SdkPublishedProject.open(root)) { "No published Sarga project is available." }
            val declarations = project.runDeclarations()
            val operation =
                declarations?.path("operations").orEmpty().singleOrNull {
                    publishedRunSelector(it.required("declaration").required("task")) == query.itemSelector
                }
            val pipeline =
                declarations?.path("pipelines").orEmpty().singleOrNull {
                    publishedRunSelector(it.required("id")) == query.itemSelector
                }
            require(
                query.input in operation?.let(::declaredMeasurementInputs).orEmpty() ||
                    query.input in pipeline?.let(::pipelineMeasurementInputs).orEmpty(),
            ) {
                "The selected build item no longer declares this measurement input."
            }
            val input = root.resolve(query.input).normalize()
            val measured = readFile(input, root)
            val group = input.parent
            val variants = variants(query, root, measured, group)
            require(project.isCurrent()) { "The build-item registration changed while reading the measurement set." }
            Result.success(BuildMeasurementSet(display(group.fileName.toString()), variants))
        } catch (failure: IOException) {
            sdkFailure("project.measurement-set", failure)
        } catch (failure: YamlEngineException) {
            sdkFailure("project.measurement-set", failure)
        } catch (failure: IllegalArgumentException) {
            sdkFailure("project.measurement-set", failure)
        } catch (failure: IllegalStateException) {
            sdkFailure("project.measurement-set", failure)
        }

    private fun variants(
        query: BuildMeasurementQuery,
        root: Path,
        declared: MeasurementFile,
        group: Path,
    ): List<BuildMeasurementVariant> {
        val catalog = group.parent.parent
        val groupName = group.fileName
        val candidates =
            Files.list(catalog).use { paths ->
                paths
                    .filter { Files.isDirectory(it, NOFOLLOW_LINKS) && it != group.parent }
                    .map { it.resolve(groupName).resolve(declared.file.fileName) }
                    .filter { Files.isRegularFile(it, NOFOLLOW_LINKS) && it.toRealPath() == it }
                    .sorted()
                    .toList()
            }
        val siblings =
            candidates.mapNotNull { candidate ->
                runCatching { readFile(candidate, root) }.getOrNull()?.takeIf { it.component == declared.component }
            }
        val files = listOf(declared) + siblings
        return files.mapIndexed { index, file ->
            val sameId = files.count { it.id == file.id } > 1
            val label =
                if (index == 0 || !sameId) {
                    file.id
                } else {
                    file.file.parent.parent.fileName
                        .toString()
                }
            BuildMeasurementVariant(
                label,
                BuildMeasurementBinding(query, file.file.toUri(), FileHash("sha256", file.digest)),
                sections(file.values),
            )
        }
    }

    private fun readFile(
        file: Path,
        root: Path,
    ): MeasurementFile {
        require(file.startsWith(root) && Files.isRegularFile(file, NOFOLLOW_LINKS) && file.toRealPath() == file) {
            "The measurement input must be a regular file in the same project."
        }
        val bytes = Files.newInputStream(file, NOFOLLOW_LINKS).use { it.readNBytes(MAX_BYTES + 1) }
        require(bytes.size in 1..MAX_BYTES) { "A measurement file exceeds the supported document size." }
        val document =
            if (file.fileName.toString().endsWith(".json")) {
                sdkIdeJson.readTree(bytes)
            } else {
                sdkIdeJson.valueToTree<JsonNode>(Load(yaml).loadFromInputStream(bytes.inputStream()))
            }
        val values = document.path("values")
        val component = document.path("component")
        require(document.path("schema_version").asInt() == 1 && values.isObject && component.isObject) {
            "Unsupported measurement-set declaration."
        }
        val owner = sdkIdeText(component, "id") to sdkIdeText(component, "version")
        val digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))
        return MeasurementFile(file, sdkIdeText(document, "measurement_id"), owner, values, digest)
    }

    private data class MeasurementFile(
        val file: Path,
        val id: String,
        val component: Pair<String, String>,
        val values: JsonNode,
        val digest: String,
    )
}

internal fun declaredMeasurementInputs(operation: JsonNode): List<String> =
    operation.path("planInputs").mapNotNull { input -> declaredMeasurementPath(input.textValue()) }

internal fun pipelineMeasurementInputs(pipeline: JsonNode): List<String> =
    pipeline.path("inputs").mapNotNull { input -> declaredMeasurementPath(input.path("path").textValue()) }

private fun declaredMeasurementPath(value: String?): String? =
    value?.takeIf { path ->
        val segments = path.split('/')
        val position = segments.indexOf("measurement-sets")
        position >= 0 && segments.size == position + MEASUREMENT_PATH_FIELDS &&
            path.substringAfterLast('.') in MEASUREMENT_FORMATS &&
            !path.startsWith('/') && segments.none { it in setOf("", ".", "..") }
    }

private fun JsonNode?.orEmpty(): Iterable<JsonNode> = this ?: emptyList()

private fun sections(values: JsonNode): List<BuildMeasurementSection> =
    values.properties().flatMap { (key, value) ->
        when {
            key in setOf("schema_version", "component") -> {
                emptyList()
            }

            key == "parameters" -> {
                value.properties().flatMap { (parameter, group) ->
                    parameterGroups(parameter, group)
                }
            }

            else -> {
                listOf(
                    BuildMeasurementSection(display(key), flatten(value, key.takeUnless { value.isObject }.orEmpty())),
                )
            }
        }
    }

private fun parameterGroups(
    key: String,
    value: JsonNode,
): List<BuildMeasurementSection> {
    if (!value.isObject) return listOf(BuildMeasurementSection(display(key), flatten(value, key)))
    val groups =
        value.properties().filter {
            it.value.isObject ||
                (it.value.isArray && it.value.firstOrNull()?.isObject == true)
        }
    val fields = value.properties().filterNot(groups::contains).flatMap { (name, field) -> flatten(field, name) }
    return groups.map { (name, group) -> BuildMeasurementSection(display(name), flatten(group, "")) } +
        listOf(BuildMeasurementSection(display(key), fields)).filter { it.values.isNotEmpty() }
}

private fun flatten(
    value: JsonNode,
    name: String,
): List<BuildMeasurementValue> =
    when {
        value.isObject -> {
            value.properties().flatMap { (key, child) -> flatten(child, joined(name, key)) }
        }

        value.isArray && value.any { it.isContainerNode } -> {
            value.flatMapIndexed { index, child ->
                flatten(child, joined(name, (index + 1).toString()))
            }
        }

        else -> {
            val suffix = name.substringAfterLast('_', "")
            val unit = UNITS[suffix]
            val label = if (unit == null) name else name.substringBeforeLast('_')
            val text = if (value.isArray) value.joinToString(", ", transform = JsonNode::asText) else value.asText()
            listOf(BuildMeasurementValue(display(label), text, unit))
        }
    }

private fun joined(
    parent: String,
    child: String,
): String = if (parent.isEmpty()) child else "$parent · $child"

private fun display(value: String): String = value.replace('_', ' ').replace('-', ' ').replaceFirstChar(Char::uppercase)

private val MEASUREMENT_FORMATS = setOf("json", "yaml", "yml")
private val UNITS = mapOf("mm" to "mm", "cm" to "cm", "deg" to "°", "rad" to "rad", "fps" to "fps")
private const val MAX_BYTES = 2_000_000
private const val MEASUREMENT_PATH_FIELDS = 4
