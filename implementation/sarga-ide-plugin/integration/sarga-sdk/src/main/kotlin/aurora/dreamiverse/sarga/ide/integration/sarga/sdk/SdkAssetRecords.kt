package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.AssetInputReceipt
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.AssetProvenance
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.AssetReceiptLink
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.AssetRecipe
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.AssetView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.NativeAssetRecipe
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import com.fasterxml.jackson.databind.JsonNode
import java.net.URI
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path

/** Projects the installed SDK's asset views and exact retained revisions. */
internal class SdkAssetRecords(
    private val scope: SdkBuildScope,
    private val target: TargetRef,
) {
    fun asset(
        row: JsonNode,
        selected: ArtefactRef? = null,
    ): AssetView {
        val availability = sdkIdeText(row, "availability")
        val item = receipt(row.required("receipt"), availability, listOfNotNull(selected))
        val ref = item.ref
        require(sdkIdeText(row, "assetId") == ref.receiptId && sdkIdeText(row, "assetRevision") == ref.identity) {
            "Sarga returned an inconsistent asset revision."
        }
        require(selected == null || ref == selected) { "Sarga returned a different saved asset." }
        val sources = row.strings("source").map(::URI)
        require(sources == item.sources) { "Sarga returned inconsistent authored references." }
        return AssetView(
            ref,
            emptyList(),
            emptyList(),
            emptyList(),
            preview(row, ref, availability),
            item.diagnostics,
            metadata = item.metadata + ("name" to sdkIdeText(row, "name")),
            provenance =
                AssetProvenance(
                    sources,
                    row.strings("graphUsages"),
                    related(row, "dependencies"),
                    related(row, "derivedVariants"),
                    row.flag("dependencyCatalogueAvailable"),
                    row.flag("derivedVariantsComplete"),
                ),
        )
    }

    fun receipt(
        record: JsonNode,
        availability: String,
        known: List<ArtefactRef>,
    ) = SdkReceiptRecord(record, scope, availability).summary(target, known)

    private fun preview(
        row: JsonNode,
        ref: ArtefactRef,
        availability: String,
    ): List<ArtefactRef> {
        val saved =
            row.items("previewChoices").any {
                it.path("kind").textValue() == "saved-content" && it.path("uri").textValue()?.let(::URI) == ref.uri
            }
        val path = ref.uri.takeIf { it.scheme == "file" }?.let(Path::of)
        val raster =
            path
                ?.fileName
                ?.toString()
                ?.substringAfterLast('.')
                ?.lowercase() in rasterExtensions
        val localRaster =
            raster && path?.startsWith(scope.root) == true && Files.isRegularFile(path, NOFOLLOW_LINKS) &&
                runCatching { path.toRealPath() == path && artefactDigest(path) == ref.identity }.getOrDefault(false)
        return if (saved && availability == "current" && localRaster) {
            listOf(ref)
        } else {
            emptyList()
        }
    }

    private fun related(
        row: JsonNode,
        field: String,
    ): List<AssetReceiptLink> =
        row.items(field).map {
            AssetReceiptLink(sdkIdeText(it, "receiptId"), it.path("digest").textValue(), sdkIdeText(it, "availability"))
        }

    private fun JsonNode.flag(field: String): Boolean =
        required(
            field,
        ).also { require(it.isBoolean) { "Sarga returned an invalid asset catalogue flag." } }.booleanValue()

    private companion object {
        val rasterExtensions = setOf("png", "jpg", "jpeg", "gif", "webp")
    }
}

internal fun sdkAssetRecipe(row: JsonNode): AssetRecipe =
    AssetRecipe(
        sdkIdeText(row, "recipeId"),
        sdkIdeText(row, "recipeRevision"),
        sdkIdeText(row, "action"),
        sdkIdeText(row, "profileId"),
        sdkIdeText(row, "destinationId"),
        sdkPipelineSlots(row, "inputs"),
        sdkPipelineSlots(row, "outputs"),
        sdkAssetSettings(row.required("settings")),
        sdkIdeDiagnostics(row, "prerequisites"),
        row.get("native")?.takeUnless(JsonNode::isNull)?.let(::nativeRecipe),
    )

private fun nativeRecipe(record: JsonNode): NativeAssetRecipe {
    fun pin(item: JsonNode) = AssetInputReceipt(sdkIdeText(item, "receiptId"), sdkIdeText(item, "digest"))
    return NativeAssetRecipe(
        pin(record.required("source")),
        pin(record.required("project")),
        record.get("prior")?.takeUnless(JsonNode::isNull)?.let(::pin),
        sdkIdeText(record, "packagePath"),
        sdkIdeText(record, "settingsSchema"),
    )
}

internal fun sdkAssetSettings(value: JsonNode): Map<String, String> {
    require(value.isObject) { "Sarga returned invalid asset settings." }
    return value.properties().associate { (name, setting) ->
        name to requireNotNull(setting.textValue()) { "Sarga returned a non-text asset setting." }
    }
}
