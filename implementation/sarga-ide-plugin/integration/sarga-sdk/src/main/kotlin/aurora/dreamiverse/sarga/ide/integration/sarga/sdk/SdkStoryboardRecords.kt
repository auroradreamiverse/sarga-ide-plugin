package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardGroup
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardIdentity
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardShot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardTiming
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import com.fasterxml.jackson.databind.JsonNode
import java.io.IOException
import java.math.BigInteger
import java.net.URI
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.time.Duration

/** Projects SDK catalogue rows while preserving their reported source, order and receipt identities. */
internal class SdkStoryboardRecords(
    private val scope: SdkBuildScope,
    private val target: TargetRef,
) {
    private val previews = SdkStoryboardPreviews(scope.root)

    fun board(
        header: JsonNode,
        entries: List<JsonNode>? = null,
    ): StoryboardView {
        val board = ref(header)
        require(sdkIdeText(header, "kind") == "board" && sdkIdeText(header, "entryId") == board.sdkBoardId()) {
            "Sarga did not return the requested storyboard header."
        }
        val rows = entries.orEmpty()
        checkEntries(header, rows)
        val (savedPreviews, outputs) = previews.read(header, board, attached(header, board, null))
        val diagnostics =
            header
                .get(
                    "timingPrerequisites",
                )?.let { sdkIdeDiagnostics(header, "timingPrerequisites") }
                .orEmpty()
                .toMutableList()
        val identity = identity(header)
        val timing =
            header.get("timingSelection")?.storyboardTimingSelection()?.let { selection ->
                require(
                    selection.boardId == identity.id && selection.boardRevision == board.identity &&
                        identity.sourceDigest?.let { it == selection.sourceDigest } != false &&
                        identity.timelineDigest?.let { it == selection.timelineDigest } != false &&
                        identity.profileDigest?.let { it == selection.profileDigest } != false,
                ) { "Sarga advertised timing for a different storyboard source or profile." }
                StoryboardTiming(selection)
            }
        val shots =
            rows.filter { it.path("kind").textValue() == "panel" }.mapIndexed { index, entry ->
                shot(entry, board, index, diagnostics)
            }
        val shotIds = shots.mapTo(hashSetOf()) { it.id }
        val groups =
            rows.filter { it.path("kind").textValue() == "group" }.map { group ->
                val declared = group.required("declared")
                StoryboardGroup(
                    sdkIdeText(group, "entryId"),
                    sdkIdeText(group, "title"),
                    declared.path("parent").textValue(),
                    group.strings("orderedChildren").filter { it in shotIds },
                    declared.path("description").textValue().orEmpty(),
                )
            }
        if (entries != null) checkTree(header, groups, entries, shotIds)
        val thumbnail = header.path("savedPreview").takeIf(JsonNode::isObject)?.let(::preview)
        return StoryboardView(
            board,
            sdkIdeText(header, "title"),
            board.identity,
            shots,
            outputs,
            groups,
            diagnostics,
            identity,
            timing,
            savedPreviews,
            thumbnail,
            header.path("declared").path("description").textValue(),
        )
    }

    private fun checkEntries(
        header: JsonNode,
        entries: List<JsonNode>,
    ) {
        val board = ref(header)
        require(
            entries.all {
                sdkIdeText(it, "boardId") == board.sdkBoardId() && sdkIdeText(it, "boardRevision") == board.identity
            },
        ) { "Sarga returned a different storyboard revision." }
        val ids = entries.map { sdkIdeText(it, "entryId") }
        require(ids.distinct().size == ids.size && board.sdkBoardId() !in ids) { "Sarga repeated a storyboard entry." }
    }

    private fun checkTree(
        header: JsonNode,
        groups: List<StoryboardGroup>,
        entries: List<JsonNode>,
        shotIds: Set<String>,
    ) {
        val count = header.required("childCount")
        require(count.isInt && count.intValue() == shotIds.size) {
            "Sarga returned an incomplete storyboard panel order."
        }
        val roots = groups.filter { it.parent == null }.map { it.id }
        require(header.strings("orderedChildren") == roots) { "Sarga returned inconsistent storyboard root groups." }
        for (group in groups) {
            val row = entries.single { sdkIdeText(it, "entryId") == group.id }
            val nested = groups.filter { it.parent == group.id }.map { it.id }
            require(row.strings("orderedChildren") == nested + group.entries) {
                "Sarga returned inconsistent storyboard group members."
            }
        }
    }

    private fun ref(row: JsonNode): ArtefactRef {
        val source = row.required("source")
        require(sdkIdeText(source, "targetId") == scope.target.sdkTargetId()) {
            "Sarga returned a storyboard from a different target."
        }
        return ArtefactRef(
            URI("sarga", "storyboard", "/" + sdkIdeText(row, "boardId"), null),
            "sdk-storyboard",
            sdkIdeText(row, "boardRevision"),
            target,
            null,
            null,
        )
    }

    private fun identity(row: JsonNode): StoryboardIdentity {
        val source = row.required("source")
        val declared = row.required("declared")
        val pin = source.path("digest").textValue()
        val path = source.path("path").textValue()?.let { verifiedStoryboardFile(scope.root, it) }
        val verified = path?.takeIf { pin != null && artefactDigest(it) == pin }
        return StoryboardIdentity(
            sdkIdeText(row, "boardId"),
            sdkIdeText(row, "boardType"),
            sdkIdeText(row, "subject"),
            row.path("libraryId").textValue(),
            sdkIdeText(source, "kind"),
            verified?.toUri(),
            pin,
            declared.path("timelineDigest").textValue(),
            declared.path("profileDigest").textValue(),
        )
    }

    private fun shot(
        row: JsonNode,
        board: ArtefactRef,
        position: Int,
        diagnostics: MutableList<Diagnostic>,
    ): StoryboardShot {
        val id = sdkIdeText(row, "entryId")
        val declared = row.required("declared")
        val range = declared.path("range")
        val start =
            range
                .path("start")
                .path("offset")
                .takeIf(JsonNode::isObject)
                ?.let(::boardDuration)
        val end =
            range
                .path("end")
                .path("offset")
                .takeIf(JsonNode::isObject)
                ?.let(::boardDuration)
        val hold =
            declared
                .path("hold")
                .takeIf { it.path("tag").textValue() == "duration" }
                ?.required("value")
                ?.let(::boardDuration)
        val (savedPreviews, media) = previews.read(row, board, attached(row, board, id))
        val saved = row.path("savedPreview")
        val preview = saved.takeIf(JsonNode::isObject)?.let(::preview)
        if (!saved.isMissingNode && preview == null && media.isEmpty()) {
            diagnostics +=
                sdkDiagnostic("storyboard.preview-unavailable", "The SDK has no directly readable preview for $id.")
        }
        return StoryboardShot(
            id,
            row.path("title").asText().ifBlank { id },
            position,
            start,
            if (start != null && end != null) end.minus(start) else hold,
            emptyList(),
            declared.path("cues").map(JsonNode::toString),
            (media + listOfNotNull(preview)).distinct(),
            null,
            declared.path("directionDigests").map(JsonNode::asText),
            declared.path("cueTiming").map(JsonNode::toString),
            savedPreviews = savedPreviews,
            panelId = declared.path("panelId").textValue(),
            notes = declared.path("notes").takeIf(JsonNode::isObject)?.let(::sdkAssetSettings).orEmpty(),
            dialogueLinkIds = declared.path("dialogueLinkIds").mapNotNull(JsonNode::textValue),
        )
    }

    private fun preview(row: JsonNode): ArtefactRef? {
        val format =
            when (row.path("type").textValue()) {
                "image/png" -> "png"
                "image/jpeg" -> "jpg"
                else -> null
            }
        val directory = row.path("root").textValue()?.let { scope.root.resolve(it).normalize() }
        if (format == null || directory == null || !directory.startsWith(scope.root)) return null
        return verifiedStoryboardFile(directory, sdkIdeText(row, "path"))?.let { path ->
            val digest = artefactDigest(path)
            val reported = row.path("sha256").textValue()
            if (reported == null || reported == digest) {
                ArtefactRef(path.toUri(), format, digest, target, null, null)
            } else {
                null
            }
        }
    }

    private fun attached(
        row: JsonNode,
        board: ArtefactRef,
        shot: String?,
    ): List<ArtefactRef> =
        row.items("mediaReceipts").map { receipt ->
            val details = receipt.required("board")
            require(
                sdkIdeText(details, "boardId") == board.sdkBoardId() &&
                    sdkIdeText(details, "boardRevision") == board.identity,
            ) { "Sarga attached media from a different storyboard." }
            require(
                shot == null || details.path("shotId").textValue() == shot,
            ) { "Sarga attached media from a different shot." }
            SdkReceiptRecord(receipt, scope, "current").summary(target, emptyList()).ref
        }
}

internal fun ArtefactRef.sdkBoardId(): String? =
    (uri.path ?: "").removePrefix("/").takeIf {
        format == "sdk-storyboard" && uri.scheme == "sarga" && uri.host == "storyboard" && it.isNotBlank()
    }

internal fun verifiedStoryboardFile(
    root: Path,
    relative: String,
): Path? {
    val input = Path.of(relative)
    val path = root.resolve(input).normalize()
    return try {
        path.takeIf {
            !input.isAbsolute && it.startsWith(root) && Files.isRegularFile(it, NOFOLLOW_LINKS) &&
                it.toRealPath() == it
        }
    } catch (_: IOException) {
        null
    }
}

private fun boardDuration(value: JsonNode): Duration {
    val numerator = sdkIdeText(value, "numerator").toBigInteger()
    val denominator = sdkIdeText(value, "denominator").toBigInteger()
    require(numerator.signum() >= 0 && denominator.signum() > 0) { "Sarga returned an invalid storyboard time." }
    val parts = numerator.divideAndRemainder(denominator)
    val nanos = parts[1] * BigInteger.valueOf(1_000_000_000L) / denominator
    return Duration.ofSeconds(parts[0].longValueExact(), nanos.longValueExact())
}
