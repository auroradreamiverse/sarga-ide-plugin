package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.LaunchArtefact
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import com.fasterxml.jackson.databind.JsonNode
import java.net.URI

/** Projects SDK receipt identity and metadata without reading the saved output. */
internal class SdkReceiptRecord(
    private val record: JsonNode,
    private val scope: SdkBuildScope,
    private val availability: String,
) {
    val directory: Boolean =
        record.path("directory").asBoolean() || record.path("workflow").path("directory").asBoolean()

    fun summary(
        target: TargetRef,
        known: List<ArtefactRef>,
    ): ArtefactView {
        val id = sdkIdeText(record, "receiptId")
        val digest = sdkIdeText(record, "digest")
        val operation = sdkIdeText(record, "operationId")
        val format = sdkIdeText(record, "format")
        val uri = URI(sdkIdeText(record, "uri"))
        require(
            sdkIdeText(record, "targetId") == scope.target.sdkTargetId() && uri.isAbsolute &&
                SHA256.matches(digest) && availability in states,
        ) { "Sarga returned an unrelated or invalid artefact receipt." }
        val variant = record.path("variantId").textValue()
        val profile = record.path("profileId").textValue()
        val launch =
            record.get("launch")?.let { selection ->
                require(
                    sdkIdeText(selection, "receiptId") == id && sdkIdeText(selection, "digest") == digest &&
                        sdkIdeText(selection, "format") == format && sdkIdeText(selection, "variantId") == variant,
                ) { "Sarga returned an unrelated archive launch record." }
                LaunchArtefact(
                    selection.strings("entryIds"),
                    selection.strings("roleIds"),
                    checkNotNull(variant),
                    checkNotNull(profile),
                )
            }
        val observed =
            known.firstOrNull {
                it.receiptId == id && it.identity == digest && it.target == target && it.nativeOperationId == operation
            }
        val ref =
            ArtefactRef(
                uri,
                format,
                digest,
                target,
                observed?.producer ?: operation,
                observed?.source,
                id,
                operation,
                launch,
            )
        return ArtefactView(
            ref,
            metadata(),
            emptyList(),
            emptyList(),
            null,
            false,
            emptyList(),
            record.strings("sourceRefs").map(::URI),
            record.strings("dependencyReceiptIds"),
        )
    }

    private fun metadata(): Map<String, String> =
        buildMap {
            put("availability", availability)
            put("sha256", sdkIdeText(record, "digest"))
            put("directory", directory.toString())
            val version = record.required("formatVersion")
            require(version.isInt && version.intValue() > 0) { "Sarga returned an invalid receipt format version." }
            put("formatVersion", version.asText())
            for (field in fields) record.path(field).textValue()?.let { put(field, it) }
            for (field in extensions) record.get(field)?.let { put(field, it.toString()) }
        }

    private companion object {
        val SHA256 = Regex("[0-9a-f]{64}")
        val states = setOf("current", "replaced", "moved", "removed", "unavailable")
        val fields =
            listOf(
                "receiptId",
                "operationId",
                "producerId",
                "targetId",
                "format",
                "producedOrReused",
                "stageId",
                "variantId",
                "profileId",
                "toolchainId",
            )
        val extensions = listOf("workflow", "media", "board", "measurements")
    }
}
