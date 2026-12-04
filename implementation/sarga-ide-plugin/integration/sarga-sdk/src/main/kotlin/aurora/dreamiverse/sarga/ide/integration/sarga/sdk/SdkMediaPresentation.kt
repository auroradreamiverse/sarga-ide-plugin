package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CapabilitySet
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaRange
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaTimebase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import com.fasterxml.jackson.databind.JsonNode
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path

/** Projects receipt identity, available ranges and the verified local resource selection. */
internal class SdkMediaPresentation(
    private val scope: SdkBuildScope,
    private val requests: SdkIdeRequests,
    private val saved: SdkSavedReceipts,
) {
    fun preview(
        request: MediaRequest,
        current: ArtefactView,
        range: MediaRange?,
    ): Result<MediaView> {
        val payload =
            buildMap {
                put("sourceReceiptId", checkNotNull(request.source.receiptId))
                request.variant?.let { put("passId", it) }
                request.profile?.let { put("profileId", it) }
                range?.let { put("range", it.payload()) }
            }
        return when (val page = mediaPages(payload)) {
            is Result.Failure -> page
            is Result.Success -> present(request, current, page.value)
        }
    }

    private fun mediaPages(payload: Map<String, Any>): Result<MediaPages> {
        var cursor: String? = null
        var revision: String? = null
        val seen = hashSetOf<String>()
        val rows = mutableListOf<JsonNode>()
        do {
            val selection = payload + cursor?.let { mapOf("cursor" to it) }.orEmpty()
            when (val response = requests.query("media.query", selection)) {
                is Result.Failure -> {
                    return response
                }

                is Result.Success -> {
                    val page = response.value
                    val pin = sdkIdeText(page, "revision")
                    require(revision == null || revision == pin) { "Sarga changed the media selection while paging." }
                    revision = pin
                    rows.addAll(page.items("items").toList())
                    cursor = page.path("nextCursor").textValue()
                    require(cursor == null || seen.add(cursor)) { "Sarga repeated a media cursor." }
                }
            }
        } while (cursor != null)
        require(rows.isNotEmpty()) { "Sarga omitted the source from the media selection." }
        return Result.success(MediaPages(checkNotNull(revision), rows))
    }

    private fun present(
        request: MediaRequest,
        current: ArtefactView,
        pages: MediaPages,
    ): Result<MediaView> {
        val items = pages.rows.map { mediaItem(request, it) }
        val available = items.filter { it.availability == "available" }
        val selected = available.singleOrNull() ?: items.singleOrNull()
        val preview = selected?.preview ?: sourcePreview(request, current, selected)
        val variants = available.mapNotNull { it.receipt }.distinct()
        val nativeRender = renderCapabilities(current)
        val playback = selected?.controls.orEmpty() + nativeRender.available
        val message = previewMessage(selected, preview)
        val info = message?.let { sdkDiagnostic("media.preview-unavailable", it).copy(severity = "info") }
        val timebase = selected?.timebase
        val diagnostics = listOfNotNull(info)
        val metadata =
            current.metadata +
                listOfNotNull(
                    selected?.availability?.let { "mediaAvailability" to it },
                    selected?.pass?.let { "pass" to it },
                    timebase?.let { "timeline" to it.timelineId },
                    selected?.ranges?.takeIf { it.isNotEmpty() }?.let { ranges ->
                        "availableRanges" to ranges.joinToString { "${it.start}–${it.endExclusive - 1} ${it.unit}" }
                    },
                )
        return Result.success(
            MediaView(
                request.source,
                preview?.uri,
                "media",
                CapabilitySet(
                    playback,
                    info?.let { mapOf("preview" to it) }.orEmpty() + nativeRender.unavailable,
                    pages.revision,
                ),
                null,
                timebase?.takeIf { it.unit == "frames" }?.let { "${it.denominator}/${it.numerator}" },
                variants,
                diagnostics,
                variant = request.variant,
                metadata = metadata,
                settings = selected?.settings.orEmpty(),
                preview = preview,
                profile = selected?.profile ?: request.profile,
                timebase = timebase,
                availableRanges = selected?.ranges.orEmpty(),
            ),
        )
    }

    private fun previewMessage(
        selected: MediaItem?,
        preview: ArtefactRef?,
    ): String? =
        when {
            selected == null -> "Select a render product and profile for this media source."
            selected.availability != "available" -> "The selected SDK preview is ${selected.availability}."
            preview == null -> "The SDK returned a saved media bundle without an individual preview file."
            else -> null
        }

    private fun renderCapabilities(source: ArtefactView): CapabilitySet {
        val unavailable = CapabilitySet(emptySet(), emptyMap(), source.ref.identity)
        if ("workflowGraphRevision" !in source.metadata) return unavailable
        val operation = "media.render"
        return when (val capabilities = requests.capabilities(setOf(operation))) {
            is Result.Failure -> unavailable
            is Result.Success -> capabilities.value
        }
    }

    private fun sourcePreview(
        request: MediaRequest,
        source: ArtefactView,
        item: MediaItem?,
    ): ArtefactRef? {
        val original = request.variant == null && request.profile == null && request.firstFrame == null
        return source.ref.takeIf {
            original && item != null && source.metadata["directory"] == "false" &&
                localFile(
                    it,
                )
        }
    }

    private fun mediaItem(
        request: MediaRequest,
        row: JsonNode,
    ): MediaItem {
        val source =
            SdkReceiptRecord(row.required("sourceReceipt"), scope, sdkIdeText(row, "sourceAvailability"))
                .summary(request.target, listOf(request.source))
                .ref
        require(
            source.receiptId == request.source.receiptId &&
                source.identity == request.source.identity &&
                source.uri == request.source.uri &&
                source.format == request.source.format,
        ) { "Sarga returned a different media source." }
        val state = sdkIdeText(row, "availability")
        val candidate =
            row.get("previewReceipt")?.let {
                SdkReceiptRecord(it, scope, "current").summary(request.target, listOf(request.source)).ref
            }
        val preview =
            candidate?.takeIf {
                state == "available" && localFile(it) && saved.open(scope, it) is Result.Success
            }
        val timebase = row.get("timebase")?.let(::mediaTimebase)
        val ranges = row.items("availableRanges").map(::mediaRange)
        require(ranges.all { it.unit == timebase?.unit }) { "Sarga returned a different media timebase." }
        return MediaItem(
            state,
            preview,
            candidate,
            row.path("passId").textValue(),
            row.path("profileId").textValue(),
            timebase,
            ranges,
            row.strings("controls").toSet(),
            sdkAssetSettings(row.required("effectiveSettings")),
        )
    }

    private fun localFile(ref: ArtefactRef): Boolean =
        ref.uri.takeIf { it.scheme == "file" }?.let { Files.isRegularFile(Path.of(it), NOFOLLOW_LINKS) } == true

    private data class MediaPages(
        val revision: String,
        val rows: List<JsonNode>,
    )

    private data class MediaItem(
        val availability: String,
        val preview: ArtefactRef?,
        val receipt: ArtefactRef?,
        val pass: String?,
        val profile: String?,
        val timebase: MediaTimebase?,
        val ranges: List<MediaRange>,
        val controls: Set<String>,
        val settings: Map<String, String>,
    )
}

internal fun mediaRange(row: JsonNode): MediaRange =
    MediaRange(sdkIdeText(row, "unit"), row.mediaLong("start"), row.mediaLong("endExclusive"))

internal fun mediaTimebase(row: JsonNode): MediaTimebase =
    MediaTimebase(
        sdkIdeText(row, "timelineId"),
        sdkIdeText(row, "unit"),
        row.mediaLong("numerator"),
        row.mediaLong("denominator"),
    )

private fun JsonNode.mediaLong(field: String): Long =
    required(field).let {
        require(it.isIntegralNumber && it.canConvertToLong()) { "Sarga returned an invalid media $field." }
        it.longValue()
    }
