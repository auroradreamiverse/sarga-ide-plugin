package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SavedStoryboardPreview
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardPreviewContent
import com.fasterxml.jackson.databind.JsonNode
import java.net.URI
import java.nio.file.Path

/** Joins preview evidence to the exact board, entry and saved bytes. */
internal class SdkStoryboardPreviews(
    private val root: Path,
) {
    fun read(
        row: JsonNode,
        board: ArtefactRef,
        media: List<ArtefactRef>,
    ): Pair<List<SavedStoryboardPreview>, List<ArtefactRef>> {
        val records = row.get("savedPreviews")?.let { row.items("savedPreviews").toList() }.orEmpty()
        val entry = sdkIdeText(row, "entryId")
        val evidence = records.map { readPreview(it, board, entry, media) }
        val displayable = evidence.filter { it.availability == "current" }
        val unavailable = evidence.filter { it.availability != "current" }.mapNotNull { it.content.receiptId }.toSet()
        val attachments = media.filterNot { it.receiptId in unavailable }
        val local = displayable.filter { it.content.receiptId == null }.mapNotNull { directContent(it.content, board) }
        return evidence to (attachments + local).distinct()
    }

    private fun readPreview(
        row: JsonNode,
        board: ArtefactRef,
        entry: String,
        media: List<ArtefactRef>,
    ): SavedStoryboardPreview {
        val id = sdkIdeText(row, "boardId")
        val revision = sdkIdeText(row, "boardRevision")
        val origin = sdkIdeText(row, "entryId")
        val shot = row.path("shotId").textValue()
        require(
            id == board.sdkBoardId() && revision == board.identity && origin == (shot ?: id) &&
                (entry == id || shot == entry),
        ) {
            "Sarga returned a saved preview for a different storyboard entry."
        }
        val content = readContent(row.required("content"))
        val operation = sdkIdeText(row, "operationId")
        require(
            content.receiptId == null ||
                media.any {
                    it.receiptId == content.receiptId && it.identity == content.digest && it.format == content.format &&
                        it.uri == content.uri && it.nativeOperationId == operation
                },
        ) { "Sarga returned a preview that differs from its attached receipt." }
        val timeline = row.get("timeline")
        return SavedStoryboardPreview(
            id,
            revision,
            origin,
            shot,
            row.strings("sourceRefs").map(::URI),
            content,
            sdkIdeText(row, "actionRevision"),
            sdkIdeText(row, "profileId"),
            sdkIdeText(row, "profileRevision"),
            sdkAssetSettings(row.required("effectiveSettings")),
            operation,
            sdkIdeText(row, "availability"),
            timeline?.required("timebase")?.let(::mediaTimebase),
            timeline?.items("ranges")?.map(::mediaRange).orEmpty(),
        )
    }

    private fun readContent(row: JsonNode): StoryboardPreviewContent =
        when (sdkIdeText(row, "kind")) {
            "receipt" -> {
                val receipt = row.required("receipt")
                StoryboardPreviewContent(
                    URI(sdkIdeText(receipt, "uri")),
                    sdkIdeText(receipt, "digest"),
                    sdkIdeText(receipt, "receiptId"),
                    sdkIdeText(receipt, "format"),
                )
            }

            "content" -> {
                StoryboardPreviewContent(URI(sdkIdeText(row, "uri")), sdkIdeText(row, "digest"))
            }

            else -> {
                error("Sarga returned an unknown storyboard preview content kind.")
            }
        }

    private fun directContent(
        content: StoryboardPreviewContent,
        board: ArtefactRef,
    ): ArtefactRef? =
        content.uri
            .takeIf { it.scheme == "file" }
            ?.let(Path::of)
            ?.takeIf { it.startsWith(root) }
            ?.let { verifiedStoryboardFile(root, root.relativize(it).toString()) }
            ?.takeIf { artefactDigest(it) == content.digest }
            ?.let { path ->
                val format =
                    path.fileName
                        .toString()
                        .substringAfterLast('.', "")
                        .lowercase()
                ArtefactRef(path.toUri(), format, content.digest, board.target, null, null)
            }
}
