package aurora.dreamiverse.sarga.ide.service.creative.storyboards

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardGroup
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardShot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardView
import com.fasterxml.jackson.databind.JsonNode
import java.io.IOException
import java.math.BigInteger
import java.nio.file.Path
import java.time.Duration

/** Presents the persisted board's ordinary document fields without resolving Sarga models or timelines. */
internal class SavedStoryboardView(private val files: SavedStoryboardFiles, private val roots: Map<String, Path>) {
    fun project(document: JsonNode, ref: ArtefactRef): StoryboardView {
        require(document.path("schemaVersion").intValue() == 2) { "Unsupported saved storyboard document version." }
        val issues = mutableListOf(storyboardDiagnostic(
            "storyboard.authored", "Showing saved board entries. Timeline positions, bound panels and generated outputs require Sarga.", "info",
        ))
        val entries = indexed(document, "entries")
        val panels = indexed(document, "panels")
        val overrides = document.path("playback").path("holdOverrides").associate { it.field("entryId") to it.path("hold") }
        val media = indexed(document, "images")
        val retainedMedia = mutableMapOf<String, List<ArtefactRef>>()
        val order = document.path("order").map { it.textValue() }
        require(order.size == entries.size && order.toSet() == entries.keys) { "The saved storyboard entry order does not match the document." }
        val shots = order.mapIndexed { position, id ->
            val entry = entries.getValue(id)
            val panel = panels[entry.field("panel")] ?: throw IllegalArgumentException("The board entry $id has no saved panel.")
            val image = panel.text("image")
            val linked = if (image == null) emptyList() else retainedMedia.getOrPut(image) {
                val mediaRow = media[image]?.path("resource")
                val attached = mediaRow?.let { resource(it, ref) }
                if (attached == null) {
                    issues += storyboardDiagnostic("storyboard.media-unavailable", "The saved media $image could not be resolved.", "warning")
                }
                listOfNotNull(attached)
            }
            val notes = panel.path("notes")
            val annotations = listOf("framing", "action", "camera").mapNotNull { notes.text(it) } +
                panel.path("annotations").mapNotNull { it.text("text") ?: it.text("id") }
            val cues = (panel.path("audioCues").toList() + panel.path("dialogueLinks").toList()).mapNotNull { it.text("id") }
            val hold = overrides[id] ?: panel.path("hold").takeIf { it.text("tag") == "duration" }?.path("value")
            StoryboardShot(id, notes.text("caption") ?: panel.field("id"), position, null,
                hold?.let(::duration), annotations, cues, linked, null)
        }
        val groups = document.path("groups").map { row ->
            val members = row.path("members").map(JsonNode::asText)
            require(entries.keys.containsAll(members)) { "The saved storyboard group contains an unknown entry." }
            StoryboardGroup(row.field("id"), row.field("title"), row.text("parent"), members, row.text("description").orEmpty())
        }
        val title = document.path("metadata").text("title") ?: document.field("id")
        return StoryboardView(ref, title, ref.identity, shots, emptyList(), groups, issues)
    }

    private fun indexed(document: JsonNode, key: String): Map<String, JsonNode> {
        val rows = document.path(key)
        require(rows.isArray) { "The saved board lacks the '$key' list." }
        val records = rows.associateBy { it.field("id") }
        require(records.size == rows.size()) { "Duplicate saved storyboard IDs occur in $key." }
        return records
    }

    private fun resource(node: JsonNode, board: ArtefactRef): ArtefactRef? {
        val root = roots[node.text("rootId")] ?: return null
        return try {
            val path = files.resolve(root, node.field("path"))
            val format = path.fileName.toString().substringAfterLast('.', "file").lowercase()
            ArtefactRef(path.toUri(), format, files.fingerprint(path), board.target, null, null)
        } catch (_: IOException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    private fun duration(node: JsonNode): Duration {
        val numerator = node.path("numerator").asText().toBigInteger()
        val denominator = node.path("denominator").asText().toBigInteger()
        require(numerator.signum() >= 0 && denominator.signum() > 0) { "The saved storyboard hold is invalid." }
        val parts = numerator.divideAndRemainder(denominator)
        return try {
            Duration.ofSeconds(parts[0].longValueExact(), parts[1].multiply(nanos).divide(denominator).longValueExact())
        } catch (failure: ArithmeticException) {
            throw IllegalArgumentException("The saved storyboard hold is out of range.", failure)
        }
    }

    private companion object {
        val nanos: BigInteger = BigInteger.valueOf(1_000_000_000)
    }
}
