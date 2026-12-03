package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugSourceEvidence
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugSourceMapping
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceSpan
import com.fasterxml.jackson.databind.JsonNode
import java.net.URI
import java.nio.file.Path

/** Resolves saved source only when the SDK supplies a usable native location or an authored range. */
internal class SdkDebugSources(
    private val selected: SdkRunBinding,
) {
    fun resolve(record: JsonNode): SdkDebugLocation {
        val evidence = sdkSourceEvidence(record, "authored")
        val authoredRange = record.get("authoredRange")
        val build = record.path("buildFingerprint").textValue()
        if (build != null && build != selected.binding().getValue("buildFingerprint")) {
            return SdkDebugLocation(null, null, null, evidence)
        }
        val native = native(record, evidence)
        val authored =
            authoredRange
                ?.let { range ->
                    runCatching { SdkEditorDocument.readSaved(selected.scope.root, range).span(range) }.getOrNull()
                }?.takeUnless { it.uri == native?.uri }
        val mapping =
            if (authored != null && native != null && evidence.generatedDigest != null) {
                DebugSourceMapping(selected.run.build.identity, native, authored)
            } else {
                null
            }
        return SdkDebugLocation(native, authored.takeIf { native == null || mapping != null }, mapping, evidence)
    }

    private fun native(record: JsonNode, evidence: DebugSourceEvidence): SourceSpan? {
        val reported = record.path("nativeLocation")
        if (!reported.isMissingNode) {
            val file = reported.path("file").textValue() ?: return null
            val line = reported.path("line").takeIf(JsonNode::isInt)?.intValue()?.takeIf { it > 0 } ?: return null
            val column = reported.path("column").takeIf(JsonNode::isInt)?.intValue()?.minus(1)?.coerceAtLeast(0) ?: 0
            return runCatching {
                SdkEditorDocument.readSaved(selected.scope.root, localSourceUri(file), null).point(line - 1, column)
            }.getOrNull()
        }
        val generated = record.path("generatedUri").textValue()
        if (generated != null && evidence.generatedDigest != null) {
            val line = evidence.firstLine?.takeIf { it > 0 } ?: return null
            return runCatching {
                SdkEditorDocument.readSaved(selected.scope.root, localSourceUri(generated), evidence.generatedDigest)
                    .point(line - 1, 0)
            }.getOrNull()
        }
        val line = evidence.firstLine?.takeIf { it > 0 } ?: return null
        val nativePath =
            if (evidence.unitId == selected.run.nativeRunId && evidence.nativeInputId == selected.run.processId) {
                // The Unreal LLDB bridge puts the native frame path in this legacy location field.
                evidence.authoredFile
            } else {
                evidence.nativeInputId.takeIf { evidence.generatedDigest != null }
            }
        return runCatching {
            val uri = localSourceUri(checkNotNull(nativePath))
            val column = evidence.authoredColumn?.minus(1)?.coerceAtLeast(0) ?: 0
            SdkEditorDocument.readSaved(selected.scope.root, uri, evidence.generatedDigest).point(line - 1, column)
        }.getOrNull()
    }

    private fun localSourceUri(input: String): URI {
        if (input.startsWith("file:")) return URI.create(input)
        val path = Path.of(input)
        require(path.isAbsolute)
        return path.toUri()
    }
}

internal data class SdkDebugLocation(
    val native: SourceSpan?,
    val authored: SourceSpan?,
    val mapping: DebugSourceMapping?,
    val evidence: DebugSourceEvidence,
)
