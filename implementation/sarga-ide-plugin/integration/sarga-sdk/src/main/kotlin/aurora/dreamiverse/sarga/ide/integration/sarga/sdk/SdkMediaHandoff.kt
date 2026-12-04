package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.NativeMediaTool
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SavedFrameSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SavedFrameView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SavedMediaSelection
import com.fasterxml.jackson.databind.JsonNode
import java.net.URI
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path

internal fun SavedMediaSelection.nativePayload(): Map<String, Any> {
    val receipt = mapOf("receiptId" to checkNotNull(source.receiptId), "digest" to source.identity)
    val sample = frame ?: return mapOf("kind" to "savedMedia", "receipt" to receipt)
    return buildMap {
        put("kind", "savedFrame")
        put("bundle", receipt)
        put("passId", sample.passId)
        put("profileId", sample.profileId)
        put("ordinal", sample.ordinal)
        sample.productId?.let { put("productId", it) }
    }
}

internal fun requireMediaSelection(row: JsonNode, expected: SavedMediaSelection, resolved: Boolean = false) {
    val sample = expected.frame
    if (!resolved) require(sdkIdeText(row, "kind") == if (sample == null) "savedMedia" else "savedFrame")
    val receipt = row.required(if (sample == null) "receipt" else "bundle")
    require(sdkIdeText(receipt, "receiptId") == expected.source.receiptId &&
        sdkIdeText(receipt, "digest") == expected.source.identity)
    if (sample != null) {
        require(sdkIdeText(row, "passId") == sample.passId && sdkIdeText(row, "profileId") == sample.profileId &&
            exactLong(row, "ordinal") == sample.ordinal)
        if (!resolved || sample.productId != null) require(row.path("productId").textValue() == sample.productId)
    }
}

internal fun decodeSavedMediaFrame(
    row: JsonNode, selection: SavedMediaSelection, requested: SavedFrameSelection, root: Path,
): SavedFrameView {
    require(selection.frame == requested)
    requireMediaSelection(row, selection, resolved = true)
    val content = row.required("content")
    val timing = row.required("timelinePosition")
    val digest = sdkIdeText(content, "digest")
    require(digest.matches(Regex("[0-9a-f]{64}")) && sdkIdeText(content, "kind") == "content")
    return SavedFrameView(selection, sdkIdeText(row, "productId"), exactLong(row, "sourceFrame"),
        checkedMediaUri(sdkIdeText(content, "uri"), root), digest, sdkIdeText(row, "format"),
        mediaTimebase(timing.required("clock")), exactLong(timing, "tick"),
        if (timing.has("nativeFrame")) exactLong(timing, "nativeFrame") else null)
}

internal fun nativeMediaTool(row: JsonNode) =
    NativeMediaTool(sdkIdeText(row, "toolId"), sdkIdeText(row, "profileId"), sdkIdeText(row, "profileRevision"))

internal fun checkedMediaUri(value: String, root: Path): URI =
    URI(value).also { uri ->
        val file = Path.of(uri)
        require(file.startsWith(root) && file.toRealPath() == file && Files.isRegularFile(file, NOFOLLOW_LINKS))
    }

private fun exactLong(row: JsonNode, field: String): Long = row.required(field).let {
    require(it.isIntegralNumber && it.canConvertToLong())
    it.longValue()
}
