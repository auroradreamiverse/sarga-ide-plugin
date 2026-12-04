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

    private fun native(
        record: JsonNode,
        evidence: DebugSourceEvidence,
    ): SourceSpan? {
        val reported = record.get("nativeLocation") ?: return legacyNative(evidence)
        val fingerprint = selected.run.nativeBinding?.buildFingerprint ?: selected.review.buildFingerprint
        val location = reported.takeIf { record.path("buildFingerprint").textValue() == fingerprint }
        return location?.let { point(it, evidence.generatedDigest) }
    }

    private fun point(
        reported: JsonNode,
        digest: String?,
    ): SourceSpan? {
        val file = sdkIdeText(reported, "file")
        val line = reported.path("line").intValue()
        val column =
            reported
                .path("column")
                .intValue()
                .minus(1)
                .coerceAtLeast(0)
        return nativePoint(file, line, column, digest)
    }

    private fun legacyNative(evidence: DebugSourceEvidence): SourceSpan? {
        val line = evidence.firstLine?.takeIf { it > 0 } ?: return null
        val nativePath =
            if (evidence.unitId == selected.run.nativeRunId && evidence.nativeInputId == selected.run.processId) {
                // The Unreal LLDB bridge puts the native frame path in this legacy location field.
                evidence.authoredFile
            } else {
                evidence.nativeInputId.takeIf { evidence.generatedDigest != null }
            }
        val column = evidence.authoredColumn?.minus(1)?.coerceAtLeast(0) ?: 0
        return nativePath?.let { nativePoint(it, line, column, evidence.generatedDigest) }
    }

    private fun nativePoint(
        file: String,
        line: Int,
        column: Int,
        digest: String?,
    ): SourceSpan? =
        runCatching {
            require(line > 0) { "Sarga did not report a native source line." }
            val uri = localSourceUri(file)
            SdkEditorDocument.readSaved(selected.scope.root, uri, digest).point(line - 1, column)
        }.getOrNull()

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
