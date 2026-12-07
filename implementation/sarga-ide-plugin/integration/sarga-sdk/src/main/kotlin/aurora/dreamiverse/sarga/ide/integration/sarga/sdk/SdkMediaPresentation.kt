package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactProjectionQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CapabilitySet
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaHandoffSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaRange
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaTimebase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import com.fasterxml.jackson.databind.JsonNode
import java.net.URI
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
                    cursor = if (page.hasNonNull("nextCursor")) sdkIdeText(page, "nextCursor") else null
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
        require(selected?.matches(request) != false) { "Sarga returned a different media product or profile." }
        val preview =
            when (val result = selectedPreview(request, current, selected)) {
                is Result.Failure -> return result
                is Result.Success -> result.value
            }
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

    private fun selectedPreview(
        request: MediaRequest,
        current: ArtefactView,
        item: MediaItem?,
    ): Result<ArtefactRef?> {
        request.savedFrame?.let { frame ->
            return SdkMediaHandoff(scope, requests, MediaHandoffSelection(request.source, frame)).framePreview()
        }
        val frame = request.firstFrame?.takeIf { it == request.lastFrame }
        val bundle = item?.receipt
        return if (frame != null && item?.availability == "available" && bundle?.format == UNREAL_STORYBOARD_MEDIA) {
            openStoryboardFrame(bundle, item, frame)
        } else {
            Result.success(item?.preview ?: sourcePreview(request, current, item))
        }
    }

    private fun openStoryboardFrame(
        bundle: ArtefactRef,
        item: MediaItem,
        frame: Long,
    ): Result<ArtefactRef> {
        val retained = checkNotNull(item.retainedRange) { "Sarga omitted the retained Unreal frame range." }
        require(retained.unit == "frames" && frame in retained.start until retained.endExclusive) {
            "Sarga did not report the requested frame in the retained Unreal range."
        }
        val ordinal = Math.subtractExact(frame, retained.start)
        val pin = mapOf("receiptId" to checkNotNull(bundle.receiptId), "digest" to bundle.identity)
        val selection =
            mapOf(
                "bundle" to pin,
                "passId" to checkNotNull(item.pass),
                "profileId" to checkNotNull(item.profile),
                "ordinal" to ordinal,
            )
        return when (val response = requests.query("media.frames.open", selection)) {
            is Result.Failure -> response
            is Result.Success -> Result.success(readStoryboardFrame(bundle, response.value, frame, ordinal, item))
        }
    }

    private fun readStoryboardFrame(
        bundle: ArtefactRef,
        reply: JsonNode,
        frame: Long,
        ordinal: Long,
        item: MediaItem,
    ): ArtefactRef {
        val reference = reply.required("bundle")
        val position = reply.required("timelinePosition")
        val expected =
            mapOf(
                "passId" to item.pass,
                "profileId" to item.profile,
                "productId" to "main",
                "format" to "png",
            )
        require(
            sdkIdeText(reference, "receiptId") == bundle.receiptId &&
                sdkIdeText(reference, "digest") == bundle.identity &&
                expected.all { (key, value) -> sdkIdeText(reply, key) == value } &&
                reply.mediaLong("ordinal") == ordinal &&
                reply.mediaLong("sourceFrame") == frame &&
                position.mediaLong("tick") == frame &&
                position.mediaLong("nativeFrame") == frame &&
                mediaTimebase(position.required("clock")) == item.timebase,
        ) { "Sarga returned a different frame selection." }

        val content = reply.required("content")
        val uri = URI.create(sdkIdeText(content, "uri"))
        val file = Path.of(uri)
        val directory = Path.of(bundle.uri)
        val identity = sdkIdeText(content, "digest")
        require(
            directory.startsWith(scope.root) &&
                file.startsWith(directory) &&
                Files.isRegularFile(file, NOFOLLOW_LINKS) &&
                file.toRealPath() == file &&
                artefactDigest(file) == identity,
        ) { "The saved frame is unavailable or changed." }
        return ArtefactRef(
            file.toUri(),
            sdkIdeText(reply, "format"),
            identity,
            bundle.target,
            bundle.producer,
            bundle.source,
        )
    }

    private fun previewMessage(
        selected: MediaItem?,
        preview: ArtefactRef?,
    ): String? =
        when {
            preview != null -> null
            selected == null -> "Select a render product and profile for this media source."
            selected.availability != "available" -> "The selected SDK preview is ${selected.availability}."
            else -> "The SDK returned a saved media bundle without an individual preview file."
        }

    private fun renderCapabilities(source: ArtefactView): CapabilitySet {
        val unavailable = CapabilitySet(emptySet(), emptyMap(), source.ref.identity)
        if ("workflowGraphRevision" !in source.metadata) return unavailable
        val operation = "media.render"
        return when (val capabilities = requests.capabilities(setOf(operation))) {
            is Result.Failure -> unavailable
            is Result.Success -> capabilities.value.capabilities
        }
    }

    private fun sourcePreview(
        request: MediaRequest,
        source: ArtefactView,
        item: MediaItem?,
    ): ArtefactRef? {
        val original = request.variant == null && request.profile == null && request.firstFrame == null
        val selected = original && item != null
        val ref = source.ref
        if (!selected || source.metadata["directory"] != "false" || !localFile(ref)) return null
        val query = ArtefactProjectionQuery(ref, "previewCapabilities", limit = 1)
        val verified = (saved.project(scope, query) as? Result.Success)?.value?.projection
        val capability = verified?.items?.singleOrNull()
        return ref.takeIf {
            capability != null && capability.relatedReceiptId == it.receiptId &&
                capability.attributes["availability"] == "current" && artefactDigest(Path.of(it.uri)) == it.identity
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
            row.get("previewReceipt")?.takeUnless(JsonNode::isNull)?.let {
                val receipt = SdkReceiptRecord(it, scope, "current").summary(request.target, listOf(request.source))
                val linked =
                    if (receipt.ref.receiptId == source.receiptId) {
                        receipt.ref == source
                    } else {
                        source.receiptId in receipt.dependencyReceiptIds
                    }
                require(linked) { "Sarga returned a preview for a different media source." }
                receipt.ref
            }
        val preview =
            candidate?.takeIf {
                state == "available" && localFile(it) && saved.open(scope, it) is Result.Success &&
                    artefactDigest(Path.of(it.uri)) == it.identity
            }
        val timebase = row.get("timebase")?.takeUnless(JsonNode::isNull)?.let(::mediaTimebase)
        val ranges = row.items("availableRanges").map(::mediaRange)
        val retainedRange =
            candidate?.takeIf { it.format == UNREAL_STORYBOARD_MEDIA }?.let {
                val evidence = row.required("previewReceipt").required("media")
                evidence.items("ranges").singleOrNull()?.let(::mediaRange)
            }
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
            retainedRange,
        )
    }

    private fun localFile(ref: ArtefactRef): Boolean =
        ref.uri.takeIf { it.scheme == "file" }?.let { Files.isRegularFile(Path.of(it), NOFOLLOW_LINKS) } == true

    private companion object {
        const val UNREAL_STORYBOARD_MEDIA = "unreal.storyboard.media"
    }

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
        val retainedRange: MediaRange?,
    ) {
        fun matches(request: MediaRequest): Boolean =
            availability != "available" ||
                (request.variant?.let { it == pass } != false && request.profile?.let { it == profile } != false)
    }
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
