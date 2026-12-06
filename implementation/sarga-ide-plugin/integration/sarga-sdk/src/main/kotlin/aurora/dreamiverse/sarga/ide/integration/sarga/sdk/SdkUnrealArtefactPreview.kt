package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import com.fasterxml.jackson.core.JsonProcessingException
import com.fasterxml.jackson.databind.JsonNode
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat

/** Reads native metadata from the bytes covered by the saved SDK receipt. */
internal object SdkUnrealArtefactPreview {
    fun open(
        path: Path,
        view: ArtefactView,
    ): Result<ArtefactView>? {
        if (view.metadata["formatVersion"] != "1" || !supports(view)) return null
        return when {
            view.metadata["directory"] == "true" -> directory(path, view)
            path.suffix() in setOf("uproject", "uplugin", "json") -> document(path, view)
            else -> binary(path, view)
        }
    }

    private fun supports(view: ArtefactView): Boolean =
        view.ref.format.startsWith("sarga.unreal.") ||
            view.ref.format in setOf("unreal-cooked-file", "unreal-symbols") ||
            (view.ref.format == "sarga.artifact.uri" && "workflow" in view.metadata)

    private fun binary(
        path: Path,
        view: ArtefactView,
    ): Result<ArtefactView>? {
        val extension = path.suffix()
        val kind =
            packageFiles[extension] ?: when (view.ref.format) {
                "unreal-cooked-file" -> "Unreal cooked file"
                "unreal-symbols" -> "Native debug symbols"
                else -> return null
            }
        return kind
            .takeIf { extension !in objectPackages || hasPackageTag(path) }
            ?.let { Result.success(view.withKind(it)) }
    }

    private fun hasPackageTag(path: Path): Boolean {
        val tag = Files.newInputStream(path, NOFOLLOW_LINKS).use { it.readNBytes(PACKAGE_TAG_BYTES) }
        return HexFormat.of().formatHex(tag) in packageTags
    }

    private fun document(
        path: Path,
        view: ArtefactView,
    ): Result<ArtefactView>? {
        val bytes = Files.newInputStream(path, NOFOLLOW_LINKS).use { it.readNBytes(MAX_DOCUMENT_BYTES + 1) }
        if (bytes.size > MAX_DOCUMENT_BYTES) return null
        return if (HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)) != view.ref.identity) {
            modifiedArtefact()
        } else {
            parse(bytes)?.let { documentPreview(it, path.suffix(), view) }
        }
    }

    private fun documentPreview(
        record: JsonNode,
        extension: String,
        view: ArtefactView,
    ): Result<ArtefactView>? {
        val version = record.path("FileVersion")
        val descriptorVersion = version.isIntegralNumber && version.canConvertToInt() && version.intValue() > 0
        val kind =
            when {
                extension == "json" && record.isUnrealBuild() -> "Unreal build receipt"
                descriptorVersion -> descriptors[extension]
                else -> null
            } ?: return null
        val verified = view.withKind(kind)
        return Result.success(
            verified.copy(
                metadata = verified.metadata + ("inspectionSchema" to "1"),
                representation = record.toPrettyString(),
            ),
        )
    }

    private fun parse(bytes: ByteArray): JsonNode? =
        try {
            sdkIdeJson.readTree(bytes)?.takeIf(JsonNode::isObject)
        } catch (_: JsonProcessingException) {
            null
        }

    private fun JsonNode.isUnrealBuild(): Boolean =
        path("schemaVersion").isInt && path("schemaVersion").intValue() == 1 &&
            path("engine").textValue()?.startsWith("unreal-") == true &&
            path("launch").isArray && path("content").isArray && path("symbols").isArray &&
            path("buildDigest").asText().matches(sha256)

    private fun directory(
        path: Path,
        view: ArtefactView,
    ): Result<ArtefactView>? {
        val nativeFormat = view.ref.format.startsWith("sarga.unreal.") || view.ref.format == "unreal-symbols"
        val extension = path.suffix()
        val kind =
            when (extension) {
                "unreal-project" -> "Unreal project bundle"
                "unreal-content" -> "Unreal content bundle"
                else -> packageFiles[extension] ?: "Unreal output directory".takeIf { nativeFormat } ?: return null
            }
        val members =
            Files.walk(path).use { paths ->
                paths
                    .skip(1)
                    .limit(MAX_MEMBERS + 1)
                    .map { file ->
                        path
                            .relativize(file)
                            .toString()
                            .replace('\n', ' ')
                            .replace('\r', ' ')
                    }.toList()
            }
        val verified = view.withKind(kind)
        return Result.success(
            verified.copy(
                metadata = verified.metadata + ("inspectionSchema" to "1"),
                representation =
                    buildList {
                        addAll(members.take(MAX_MEMBERS.toInt()).sorted())
                        if (members.size > MAX_MEMBERS) add("More entries are available in the saved directory.")
                    }.joinToString("\n"),
            ),
        )
    }

    private fun Path.suffix(): String = fileName.toString().substringAfterLast('.', "").lowercase()

    private fun ArtefactView.withKind(kind: String): ArtefactView = copy(metadata = metadata + ("nativeKind" to kind))

    private val descriptors = mapOf("uproject" to "Unreal project descriptor", "uplugin" to "Unreal plugin descriptor")
    private val objectPackages = setOf("umap", "uasset")
    private val packageTags = setOf("c1832a9e", "9e2a83c1")
    private const val PACKAGE_TAG_BYTES = 4
    private val sha256 = Regex("[0-9a-f]{64}")
    private val packageFiles =
        mapOf(
            "umap" to "Unreal map",
            "uasset" to "Unreal asset",
            "pak" to "Unreal Pak container",
            "utoc" to "Unreal IoStore index",
            "ucas" to "Unreal IoStore data",
            "dsym" to "Native debug symbols",
            "pdb" to "Native debug symbols",
            "app" to "Packaged application",
            "log" to "Unreal log",
        )
    private const val MAX_DOCUMENT_BYTES = 1024 * 1024
    private const val MAX_MEMBERS = 200L
}
