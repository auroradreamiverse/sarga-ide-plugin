package aurora.dreamiverse.sarga.ide.service.creative.storyboards

import com.fasterxml.jackson.core.StreamReadFeature
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.json.JsonMapper
import org.snakeyaml.engine.v2.api.Load
import org.snakeyaml.engine.v2.api.LoadSettings
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.HexFormat

private const val MAX_BYTES = 4 * 1024 * 1024
private val json: ObjectMapper =
    JsonMapper
        .builder()
        .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
        .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
        .build()
private val yaml: LoadSettings =
    LoadSettings
        .builder()
        .setMaxAliasesForCollections(0)
        .setCodePointLimit(MAX_BYTES)
        .build()

/** Worktree containment and bounded reads for saved board declarations. */
internal class SavedStoryboardFiles(private val workspace: Path) {
    fun resolve(base: Path, relative: String): Path = inside(declaredPath(base, relative))

    fun declaredPath(base: Path, relative: String): Path {
        val path = Path.of(relative)
        require(!path.isAbsolute && path.none { it.toString() == ".." }) { "Expected a workspace-relative storyboard path." }
        return base.resolve(path).normalize()
    }

    fun inside(path: Path): Path {
        val actual = path.toRealPath()
        require(actual.startsWith(workspace)) { "The saved storyboard location is outside the workspace." }
        return actual
    }

    fun read(path: Path, format: String): Pair<JsonNode, String> {
        require(Files.isRegularFile(path, NOFOLLOW_LINKS)) { "Expected a saved storyboard declaration file." }
        val bytes = Files.newInputStream(path, NOFOLLOW_LINKS).use { it.readNBytes(MAX_BYTES + 1) }
        require(bytes.size <= MAX_BYTES) { "The saved storyboard declaration exceeds the read limit." }
        val node = when (format) {
            "JSON" -> json.readTree(bytes)
            "YAML" -> json.valueToTree<JsonNode>(Load(yaml).loadFromInputStream(bytes.inputStream()))
            else -> throw IllegalArgumentException("Unsupported saved storyboard format: $format.")
        }
        require(node != null && node.isObject) { "Expected a storyboard declaration object." }
        return node to hash(bytes)
    }

    fun fingerprint(path: Path): String {
        require(Files.isRegularFile(path, NOFOLLOW_LINKS)) { "Expected a regular saved storyboard file." }
        val digest = MessageDigest.getInstance("SHA-256")
        DigestInputStream(Files.newInputStream(path, NOFOLLOW_LINKS), digest).use { it.transferTo(OutputStream.nullOutputStream()) }
        return HexFormat.of().formatHex(digest.digest())
    }

    fun hash(bytes: ByteArray): String = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))
}

internal fun JsonNode.text(name: String): String? =
    path(name).textValue()?.takeIf(String::isNotBlank)

internal fun JsonNode.field(name: String): String =
    requireNotNull(text(name)) { "The saved storyboard field '$name' is missing." }
