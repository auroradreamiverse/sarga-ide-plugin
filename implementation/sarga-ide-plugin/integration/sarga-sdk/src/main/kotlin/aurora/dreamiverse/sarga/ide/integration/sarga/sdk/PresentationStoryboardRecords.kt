package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BoardCutBinding
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BoardCutEntry
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BoardCutFile
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BoardCutKey
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BoardCutPin
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BoardCutReceipt
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Page
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationActiveCue
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationBoardRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationExportPlan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationPlaybackRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationPlaybackSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationPlaybackState
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationPreviewLink
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationReceiptRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationSessionRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationTimeline
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationTimelineItem
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationTimingSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardCatalogueLocation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardCatalogueModule
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardClock
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardCuePosition
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardGroup
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardIdentity
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardReceiptOwner
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardShot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardTickRange
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.requirePresentationViewUri
import com.fasterxml.jackson.databind.JsonNode
import java.net.URI
import java.net.URLEncoder
import java.nio.file.Path

/** Converts the standalone wire records without inferring identity from title or path names. */
internal class PresentationStoryboardRecords(private val session: PresentationSessionRef) {
    fun catalogue(result: JsonNode): Page<StoryboardView> {
        val revision = result.requiredText("revision")
        return Page(
            result.items("items").map { row ->
                val board = PresentationBoardRef(session, row.requiredText("boardId"), revision)
                val document = URI.create(row.requiredText("documentUri"))
                val subject = row.required("subject")
                val identity = StoryboardIdentity(
                    board.boardId, row.requiredText("boardType"), subject.requiredText("id"),
                    row.requiredText("libraryId"), "presentation-document", document, null, null, null,
                )
                StoryboardView(
                    artefact(document, "sarga.presentation.storyboard", revision),
                    row.requiredText("title"), revision, emptyList(), emptyList(), sdkIdentity = identity,
                    thumbnail = row.uri("coverUri")?.let { image(it, board.boardId) },
                    presentationBoard = board,
                    catalogueLocation = catalogueLocation(row),
                )
            },
            result.storyboardCursor(),
            revision,
        )
    }

    private fun catalogueLocation(row: JsonNode): StoryboardCatalogueLocation? {
        val moduleId = row.path("moduleId").textValue() ?: return null
        val version = row.path("version").textValue() ?: return null
        val path = moduleId.split('/').runningReduce { parent, segment -> "$parent/$segment" }
        val declared = row.path("modulePath").map { module ->
            StoryboardCatalogueModule(module.requiredText("id"), module.path("title").textValue())
        }
        require(declared.isEmpty() || declared.map { it.id } == path) {
            "Presentation returned a module path that does not match the board's module."
        }
        val modules = declared.ifEmpty { path.map { StoryboardCatalogueModule(it) } }
        return StoryboardCatalogueLocation(modules, row.requiredText("boardType"), version)
    }

    fun board(selection: PresentationBoardRef, summary: StoryboardView, pages: List<JsonNode>): StoryboardView {
        val header = pages.first().required("board")
        val revision = header.requiredText("boardRevision")
        require(header.requiredText("boardId") == selection.boardId && pages.all {
            it.requiredText("revision") == revision && it.required("board") == header
        }) { "Presentation changed the selection while returning storyboard entries." }
        val digest = header.requiredText("sourceDigest")
        val rows = pages.flatMap { it.items("items").toList() }
        val entry = selection.entryId?.let { rows.single() }
        require(entry == null || entry.requiredText("entryId") == selection.entryId)
        val current = selection.copy(boardRevision = revision, sourceDigest = digest, entryRevision = entry?.requiredText("entryRevision"))
        require(selection.boardRevision == null || selection.boardRevision == revision && selection.sourceDigest == digest)
        require(selection.entryRevision == null || selection.entryRevision == current.entryRevision)

        val groups = rows.filter { it.requiredText("kind") == "group" }.map { group ->
            val id = group.requiredText("entryId")
            val members = rows.filter { it.path("parentId").textValue() == id }.map { it.requiredText("entryId") }
            StoryboardGroup(id, group.path("title").asText(id), group.path("parentId").textValue(), members, group.path("description").asText(""))
        }
        val previews = header.get("savedPreviews")?.map { row ->
            PresentationPreviewLink(receipt(row), current, row.path("entryId").textValue())
        }.orEmpty()
        val native = header.get("nativeActions")?.associate { row ->
            row.requiredText("actionId") to row.strings("entryIds")
        }.orEmpty()
        return summary.copy(
            board = summary.board.copy(identity = revision),
            title = header.requiredText("title"),
            revision = revision,
            shots = rows.filter { it.requiredText("kind") == "panel" }.mapIndexed(::panel),
            groups = groups,
            sdkIdentity = summary.sdkIdentity?.copy(sourceDigest = digest, timelineDigest = header.path("timelineDigest").textValue()),
            presentationBoard = current,
            presentationTiming = header.get("timingSelection")?.let { timingSelection(current, it) },
            presentationPreviews = previews,
            nativeStoryboardActions = native,
        )
    }

    fun timeline(selection: PresentationTimingSelection, result: JsonNode): PresentationTimeline {
        require(timingSelection(selection.board, result.required("selection")) == selection)
        val items = result.items("items").map { row ->
            val entryId = row.requiredText("entryId")
            when (row.requiredText("kind")) {
                "entry" -> PresentationTimelineItem.Entry(entryId, row.required("range").tickRange())
                "cue" -> PresentationTimelineItem.Cue(
                    entryId,
                    StoryboardCuePosition(row.requiredText("cueId"), row.requiredText("trackId"),
                        row.long("tick"), row.optionalLong("durationTicks")),
                    row.optionalLong("sourceStartTick"),
                )
                else -> error("Presentation returned an unknown timeline item.")
            }
        }
        return PresentationTimeline(
            selection, result.requiredText("timelineDigest"), result.required("clock").clock(),
            result.required("range").tickRange(), result.get("window")?.tickRange(),
            Page(items, result.storyboardCursor(), result.requiredText("revision")),
        )
    }

    fun playback(board: PresentationBoardRef, record: JsonNode): PresentationPlaybackSnapshot {
        val reference = record.required("playback")
        require(reference.requiredText("hostKind") == "presentation" && reference.requiredText("hostGeneration") == session.hostGeneration)
        require(reference.requiredText("boardId") == board.boardId && reference.requiredText("boardRevision") == board.boardRevision)
        val ref = PresentationPlaybackRef(board, reference.requiredText("timelineDigest"), reference.requiredText("playbackId"))
        val state = when (record.requiredText("state")) {
            "paused" -> PresentationPlaybackState.PAUSED
            "waitingForOutput" -> PresentationPlaybackState.WAITING_FOR_OUTPUT
            "buffering" -> PresentationPlaybackState.BUFFERING
            "playing" -> PresentationPlaybackState.PLAYING
            "ended" -> PresentationPlaybackState.ENDED
            "closed" -> PresentationPlaybackState.CLOSED
            else -> error("Presentation returned an unknown playback state.")
        }
        val active = record.items("activeCues").map { cue ->
            PresentationActiveCue(cue.requiredText("cueId"), cue.requiredText("trackId"),
                cue.long("sourceTick"), cue.required("effectiveGain").doubleValue())
        }
        return PresentationPlaybackSnapshot(
            ref, record.requiredText("stateRevision"), state, record.required("clock").clock(),
            record.required("range").tickRange(), record.long("tick"), record.get("loop")?.tickRange(),
            record.long("audioEpoch"), active,
        )
    }

    fun receipt(record: JsonNode): PresentationReceiptRef {
        val owner = StoryboardReceiptOwner.entries.single { it.wireId == record.requiredText("ownerKind") }
        return PresentationReceiptRef(owner, session.workspace.root, record.requiredText("receiptId"), record.requiredText("digest"))
    }

    fun exportedReceipt(
        plan: PresentationExportPlan,
        operationId: String,
        terminal: JsonNode,
    ): PresentationReceiptRef {
        val selected = plan.selection
        val board = selected.timing.board
        val reference = receipt(terminal.required("result").required("receipt"))
        val published = terminal.items("receipts").single()
        val destination = Path.of(session.workspace.root).resolve(plan.destination).toUri()
        require(reference.ownerKind == StoryboardReceiptOwner.PRESENTATION && receipt(published) == reference) {
            "The completed animatic does not match the published Presentation receipt."
        }
        require(published.requiredText("operationId") == operationId) {
            "The animatic receipt belongs to a different export operation."
        }
        require(
            published.requiredText("boardId") == board.boardId &&
                published.requiredText("boardRevision") == board.boardRevision &&
                published.requiredText("timelineDigest") == selected.timelineDigest &&
                published.requiredText("inputDigest") == plan.inputDigest &&
                published.required("clock").clock() == plan.clock &&
                published.required("selectedRange").tickRange() == selected.selectedRange &&
                published.required("encoding") == sdkIdeJson.valueToTree<JsonNode>(selected.encoding.wire()) &&
                published.uri("uri") == destination,
        ) {
            "The animatic receipt does not match the reviewed export selection."
        }
        return reference
    }

    fun binding(record: JsonNode): BoardCutBinding {
        require(record.path("schemaVersion").intValue() == 1)
        val key = record.required("boardKey")
        return BoardCutBinding(
            BoardCutKey(key.requiredText("libraryId"), key.requiredText("moduleId"), key.requiredText("id"), key.requiredText("version")),
            record.requiredText("boardRevision"),
            record.required("catalogue").filePin(),
            record.required("document").filePin(),
            record.items("entries").map { row ->
                BoardCutEntry(row.requiredText("entryId"), row.requiredText("entryRevision"), row.path("shotId").textValue())
            },
            record.required("media").properties().associate { it.key to it.value.pin() },
            record.get("retained")?.let { BoardCutReceipt(it.requiredText("receiptId"), it.requiredText("digest")) },
        )
    }

    private fun timingSelection(board: PresentationBoardRef, record: JsonNode): PresentationTimingSelection {
        require(record.requiredText("boardId") == board.boardId && record.requiredText("boardRevision") == board.boardRevision)
        require(record.requiredText("sourceDigest") == board.sourceDigest)
        return PresentationTimingSelection(board, record.requiredText("timingRevision"))
    }

    private fun panel(index: Int, row: JsonNode): StoryboardShot {
        val id = row.requiredText("entryId")
        val notes = row.path("notes").properties().associate { it.key to it.value.asText() }
        return StoryboardShot(
            id, row.path("caption").asText(id), index, null, null, emptyList(), emptyList(),
            listOfNotNull(row.uri("imageUri")?.let { image(it, row.requiredText("entryRevision")) }),
            null, panelId = id, notes = notes,
        )
    }

    private fun image(uri: URI, identity: String): ArtefactRef {
        requirePresentationViewUri(uri)
        return artefact(uri, "sarga.presentation.image", identity)
    }

    private fun artefact(uri: URI, format: String, identity: String): ArtefactRef =
        ArtefactRef(uri, format, identity, target = null, producer = null, source = null)

    private fun JsonNode.filePin(): BoardCutFile = BoardCutFile(requiredText("path"), pin())

    private fun JsonNode.pin(): BoardCutPin = BoardCutPin(requiredText("sha256"), long("byteLength"))
}

internal fun JsonNode.uri(name: String): URI? = path(name).textValue()?.let(URI::create)

internal fun JsonNode.long(name: String): Long = path(name).let { value ->
    require(value.isIntegralNumber && value.canConvertToLong()) { "Presentation did not return an integer $name." }
    value.longValue()
}

internal fun JsonNode.optionalLong(name: String): Long? = if (hasNonNull(name)) long(name) else null

internal fun JsonNode.tickRange(): StoryboardTickRange = StoryboardTickRange(long("start"), long("endExclusive"))

internal fun JsonNode.clock(): StoryboardClock = StoryboardClock(long("ticksPerSecond"), long("originTick"))

internal fun BoardCutKey.qualifiedId(): String = listOf(libraryId, moduleId, id, version).joinToString("/") {
    URLEncoder.encode(it, Charsets.UTF_8).replace("+", "%20").replace("*", "%2A").replace("%7E", "~")
}
