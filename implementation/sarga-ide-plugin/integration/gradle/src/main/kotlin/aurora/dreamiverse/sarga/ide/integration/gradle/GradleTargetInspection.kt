package aurora.dreamiverse.sarga.ide.integration.gradle

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DependencyView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Uri
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import org.gradle.tooling.CancellationToken
import org.gradle.tooling.ProjectConnection
import java.io.ByteArrayOutputStream
import java.nio.file.Path

/** Reads declaration catalogues through the Gradle project's published target inspection task. */
internal class GradleTargetInspection(
    private val connection: ProjectConnection,
    private val cancellation: CancellationToken,
    private val environment: Map<String, String>?,
) {
    private val json = ObjectMapper()

    fun read(task: String, directory: Path, module: String, target: String): GradleTargetDetails {
        val sources = records(task, module, target, "sourceRoots").flatMap { row ->
            sequenceOf("sargaRoot", "kotlinRoot").map { name ->
                val source = directory.resolve(row.text(name)).normalize()
                require(source.startsWith(directory)) { "Sarga source root lies outside its Gradle module: $source" }
                source.toUri()
            }
        }.distinct().toList()
        val dependencies = sequenceOf("api", "implementation", "runtime").flatMap { scope ->
            records(task, module, target, "${scope}Libraries").map { dependency(it, scope) }
        }.distinct().toList()
        val profiles = records(task, module, target, "profileRequests").map { it.text("candidateId") }.distinct().toList()
        val summary = records(task, module, target, "summary").single()
        val resourceOnly =
            summary.get("resourceOnly")?.takeUnless(JsonNode::isNull)?.let {
                require(it.isBoolean) { "Expected a Boolean for the Sarga resource-only declaration." }
                it.booleanValue()
            }
        return GradleTargetDetails(sources, dependencies, profiles, summary.text("kind"), resourceOnly)
    }

    private fun records(task: String, module: String, target: String, field: String): Sequence<JsonNode> = sequence {
        var offset = 0L
        var catalogue: Pair<Long, String?>? = null
        do {
            val reply = ByteArrayOutputStream()
            connection.newBuild()
                .forTasks(task, "--field", field, "--offset", offset.toString(), "--limit", "100")
                .withArguments("--console=plain", "--quiet")
                .withCancellationToken(cancellation)
                .setStandardOutput(reply)
                .apply { environment?.let(::setEnvironmentVariables) }
                .run()
            val rows = reply.toString(Charsets.UTF_8).lineSequence()
                .filter { it.startsWith('{') }
                .map(json::readTree)
                .filter { it.path("kind").asText().startsWith("sarga.build.inspection") }
                .toList()
            val header = rows.firstOrNull() ?: error("No Sarga inspection response for $task ($field).")
            val id = header.path("target")
            val values = rows.drop(1)
            require(
                header.text("kind") == "sarga.build.inspection" && header.path("schemaVersion").intValue() == 1 &&
                    id.text("projectPath") == module && id.text("localId") == target && header.text("field") == field &&
                    header.text("offset").toLong() == offset && header.text("returned").toLong() == values.size.toLong(),
            ) { "Unexpected Sarga inspection response for $task ($field)." }
            val count = header.text("count").toLong()
            val contentId = header.get("contentId")?.takeUnless(JsonNode::isNull)?.textValue()
            val page = count to contentId
            require(catalogue == null || catalogue == page) { "Sarga changed $field during import of $task." }
            catalogue = page
            values.forEachIndexed { index, row ->
                require(row.text("kind") == "sarga.build.inspection.record" && row.text("index").toLong() == offset + index) {
                    "Unexpected Sarga inspection record for $task ($field)."
                }
                yield(row.required("value"))
            }
            val end = offset + values.size
            val next = header.get("nextOffset")?.takeUnless(JsonNode::isNull)?.asText()?.toLong()
            require(end <= count && next == end.takeIf { end < count } && (next == null || next > offset)) {
                "Invalid Sarga inspection cursor for $task ($field)."
            }
            offset = next ?: break
        } while (true)
    }

    private fun dependency(row: JsonNode, scope: String): DependencyView {
        val kind = row.text("kind")
        val coordinate = when (kind) {
            "projectComponent" -> row.required("target").let { "${it.text("projectPath").removeSuffix(":")}:${it.text("localId")}" }
            "moduleComponent", "jvmModule" -> row.required("coordinate").let {
                listOf(it.text("group"), it.text("module"), it.text("version")).joinToString(":")
            }
            else -> error("Unsupported Sarga dependency kind: $kind")
        }
        return DependencyView(coordinate, kind, null, null, scope)
    }

    private fun JsonNode.text(name: String): String =
        required(name).textValue() ?: error("Expected a text value for Sarga inspection field '$name'.")
}

internal data class GradleTargetDetails(
    val sources: List<Uri>,
    val dependencies: List<DependencyView>,
    val profileIds: List<String>,
    val kind: String,
    val resourceOnly: Boolean?,
)
