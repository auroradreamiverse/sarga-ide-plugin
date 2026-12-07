package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildAction
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Range
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceSpan
import com.fasterxml.jackson.databind.JsonNode
import java.security.MessageDigest
import java.util.HexFormat

/**
 * An SDK-confirmed native build for the selected authored source.
 *
 * @property build Exact build action and input revision.
 * @property entryId Native launch entry chosen by Sarga.
 * @property role Native build and launch role qualified for this entry.
 * @property location Exact authored point when Sarga supplied one.
 */
data class SdkNativeSourceEntry(
    val build: BuildAction,
    val entryId: String,
    val role: String,
    val location: SourceSpan?,
)

/** Pins the source reply to the request and its exact build action, including across catalogue pages. */
internal class SdkBuildSourceSelection(
    source: SourceSnapshot,
    range: Range?,
    private val targetId: String,
    private val graphRevision: String,
) {
    private val document = SdkEditorDocument(source)
    private val digest =
        HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(source.text.encodeToByteArray()))
    val payload: Map<String, Any> =
        mapOf("source" to document.payload()) + listOfNotNull(range?.let { "sourceRange" to document.wireRange(it) })
    private var received = false
    private var selection: JsonNode? = null

    fun accept(page: JsonNode) {
        val record = page.get("sourceSelection")
        require(!received || selection == record) { "Sarga changed the selected source while paging build actions." }
        received = true
        selection = record
    }

    fun bind(actions: List<BuildAction>): SdkNativeSourceEntry? {
        val record = selection ?: return null
        document.verifyDocument(record)
        require(sdkIdeText(record, "targetId") == targetId && sdkIdeText(record, "graphRevision") == graphRevision) {
            "Sarga resolved the source against a different target or graph revision."
        }
        return if (sdkIdeText(record, "state") == "entry") nativeEntry(record, actions) else null
    }

    private fun nativeEntry(
        record: JsonNode,
        actions: List<BuildAction>,
    ): SdkNativeSourceEntry {
        require(sdkIdeText(record, "sourceSha256") == digest) { "Sarga returned a different authored source digest." }
        val entry = record.required("entry")
        val actionId = sdkIdeText(entry, "actionId")
        val variant = sdkIdeText(entry, "variantId")
        val revision = sdkIdeText(entry, "inputRevision")
        val entryId = sdkIdeText(entry, "entryId")
        val role = sdkIdeText(entry, "roleId")
        val build =
            requireNotNull(
                actions.singleOrNull { it.id == actionId && it.variant == variant && it.inputRevision == revision },
            ) {
                "Sarga returned an entry for a different build action revision."
            }
        require(entryId in build.native?.entryIds.orEmpty() && role in build.roles && build.native?.role == role) {
            "Sarga returned an entry or role the selected build does not declare."
        }
        val location = entry.get("location")?.takeUnless(JsonNode::isNull)?.let(document::span)
        return SdkNativeSourceEntry(build, entryId, role, location)
    }
}
