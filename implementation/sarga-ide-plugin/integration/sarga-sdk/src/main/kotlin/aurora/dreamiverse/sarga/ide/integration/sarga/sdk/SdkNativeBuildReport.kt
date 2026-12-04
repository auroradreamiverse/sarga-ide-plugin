package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.NativeBuildReport
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.NativeCookedFile
import com.fasterxml.jackson.core.JsonProcessingException
import com.fasterxml.jackson.databind.JsonNode
import java.net.URI
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat

/** Reads native package metadata from the bytes covered by the SDK receipt. */
internal class SdkNativeBuildReport(
    private val root: Path,
    private val engine: String,
) {
    fun read(
        file: Path,
        expectedDigest: String,
    ): NativeBuildReport? {
        if (!file.fileName.toString().endsWith(".json") || Files.size(file) !in 1..MAX_BYTES.toLong()) return null
        return verifiedJson(file, expectedDigest)
            ?.takeIf {
                val version = it.path("schemaVersion")
                version.isInt && version.intValue() == 1 && it.path("engine").textValue() == engine
            }?.let(::report)
    }

    private fun verifiedJson(
        file: Path,
        expectedDigest: String,
    ): JsonNode? {
        val bytes = Files.newInputStream(file, NOFOLLOW_LINKS).use { it.readNBytes(MAX_BYTES + 1) }
        val actual = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))
        require(actual == expectedDigest) { "The native build report changed before inspection." }
        return try {
            sdkIdeJson.readTree(bytes)
        } catch (_: JsonProcessingException) {
            null
        }
    }

    private fun report(record: JsonNode): NativeBuildReport? {
        val build = record.path("buildDigest").textValue()?.takeIf(SHA256::matches) ?: return null
        val outputRoot = owned(record.path("outputRoot").textValue())
        val symbolRoot = owned(record.path("project").textValue())?.parent?.resolve("Binaries")
        return NativeBuildReport(
            build,
            record.path("packagingChannel").textValue(),
            outputRoot?.toUri(),
            cookedFiles(record.path("cookedFiles"), outputRoot),
            paths(record.path("symbols"), symbolRoot),
            paths(record.path("appleApplications"), outputRoot),
            record.path("consoleFamily").textValue(),
        )
    }

    private fun cookedFiles(
        values: JsonNode,
        within: Path?,
    ): List<NativeCookedFile> =
        values
            .mapNotNull { item ->
                child(item.path("uri").textValue(), within)?.let { path ->
                    NativeCookedFile(path.toUri(), item.path("container").textValue(), item.path("chunkId").textValue())
                }
            }.distinct()

    private fun paths(
        values: JsonNode,
        within: Path?,
    ): List<URI> = values.mapNotNull { child(it.textValue(), within)?.toUri() }.distinct()

    private fun child(
        location: String?,
        within: Path?,
    ): Path? {
        if (within == null) return null
        return owned(location)?.takeIf { it != within && it.startsWith(within) }
    }

    private fun owned(uri: String?): Path? {
        val path = uri?.let { runCatching { Path.of(URI(it)) }.getOrNull() } ?: return null
        return path
            .takeIf { it != root && it.startsWith(root) && Files.exists(it, NOFOLLOW_LINKS) }
            ?.takeIf { runCatching { it.toRealPath() == it }.getOrDefault(false) }
    }

    private companion object {
        const val MAX_BYTES = 4 * 1024 * 1024
        private val SHA256 = Regex("[0-9a-f]{64}")
    }
}
