package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import com.fasterxml.jackson.core.JsonParser
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import java.io.File
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.HexFormat
import java.util.Locale

internal data class PresentationSelection(val version: String, val manifestDigest: String)

internal data class PresentationRelease(
    val selection: PresentationSelection,
    val java: Path,
    val jars: List<Path>,
) {
    fun command(arguments: List<String>): List<String> = listOf(
        java.toString(), "-cp", jars.joinToString(File.pathSeparator),
        "aurora.dreamiverse.sarga.presentation.core.host.PresentationMain",
    ) + arguments
}

/** Resolves only the release admitted by the standalone Presentation installer. */
internal class PresentationInstallation(
    private val environment: Map<String, String> = System.getenv(),
    private val home: Path = Path.of(System.getProperty("user.home")),
    platform: String? = null,
) {
    private val platform by lazy {
        platform ?: presentationPlatform(System.getProperty("os.name"), System.getProperty("os.arch"))
    }

    fun selection(workspace: WorkspaceRef): Result<PresentationSelection> {
        val root = Path.of(workspace.root).toRealPath()
        val workspacePin = root.resolve("gradle/presentation.lock.json")
        val selected = if (Files.exists(workspacePin, NOFOLLOW_LINKS)) workspacePin else store().resolve("active.json")
        if (!Files.exists(selected, NOFOLLOW_LINKS)) {
            return sdkFailure("PRESENTATION_PIN_NOT_INSTALLED", "No standalone Presentation release is installed.")
        }
        val record = readRecord(selected, LOCK_LIMIT)
        require(record.fieldNames().asSequence().toSet() == LOCK_FIELDS && record.path("schemaVersion").intValue() == 1)
        require(record.requiredText("pluginId") == PLUGIN_ID)
        val version = record.requiredText("version")
        val digest = record.requiredText("manifestSha256")
        require(VERSION.matches(version) && SHA256.matches(digest)) { "The Presentation selection has an invalid pin." }
        return Result.success(PresentationSelection(version, digest))
    }

    fun discover(pin: PresentationSelection): Result<PresentationRelease> {
        val release = store().resolve("releases").resolve(pin.version).resolve(pin.manifestDigest)
        val receiptFile = release.resolve("presentation-install.json")
        if (!Files.isDirectory(release, NOFOLLOW_LINKS) || !Files.isRegularFile(receiptFile, NOFOLLOW_LINKS)) {
            return sdkFailure("PRESENTATION_PIN_NOT_INSTALLED", "Presentation ${pin.version} (${pin.manifestDigest}) is not installed.")
        }
        require(release.toRealPath() == release) { "The retained Presentation release must be a canonical directory." }

        val receipt = readRecord(receiptFile, INVENTORY_LIMIT)
        require(receipt.path("schemaVersion").intValue() == 1 && receipt.requiredText("version") == pin.version)
        require(receipt.requiredText("manifestSha256") == pin.manifestDigest && receipt.requiredText("host") == platform)
        val retained = receipt.path("files")
        require(retained.isObject) { "The Presentation installation has no retained inventory." }
        val manifestPath = release.resolve("presentation-manifest.json")
        for (file in listOf("presentation-manifest.json", "presentation-manifest.sig", "presentation-publisher.asc")) {
            verifyFile(release.resolve(file), retained.path(file))
        }
        require(sha256(manifestPath) == pin.manifestDigest) { "The installed manifest does not match the selected release." }
        val manifest = readRecord(manifestPath, INVENTORY_LIMIT)
        require(manifest.path("schemaVersion").intValue() == 1 && manifest.requiredText("pluginId") == PLUGIN_ID)
        require(manifest.requiredText("kind") == "presentation-bundle" && manifest.requiredText("version") == pin.version)
        require(manifest.requiredText("publisherFingerprint") == receipt.requiredText("publisherFingerprint"))
        val javaMajor = manifest.path("javaMajor")
        require(javaMajor.isInt && javaMajor.intValue() in 21..Runtime.version().feature()) {
            "The Presentation manifest must declare a compatible Java runtime."
        }
        val files = manifest.path("files")
        require(files.isObject && manifest.path("hosts").path(platform).isObject) {
            "The Presentation manifest has no application inventory for $platform."
        }
        val jars = applicationJars(release, files, retained, pin.version)
        val java = Path.of(System.getProperty("java.home"), "bin", if (platform == "windows-x64") "java.exe" else "java")
        require(Files.isRegularFile(java) && Files.isExecutable(java))
        return Result.success(PresentationRelease(pin, java, jars))
    }

    private fun applicationJars(
        release: Path,
        files: JsonNode,
        retained: JsonNode,
        version: String,
    ): List<Path> {
        val prefix = "hosts/$platform/"
        val app = release.resolve("application")
        val jars = files.fieldNames().asSequence().filter { it.startsWith(prefix + "application/") }.mapNotNull { name ->
            val relative = name.removePrefix(prefix)
            val file = release.resolve(relative)
            val pin = files.path(name)
            require(file == file.normalize() && file.startsWith(app) && pin == retained.path(relative)) {
                "The Presentation application inventory changed."
            }
            verifyFile(file, pin)
            file.takeIf { it.parent == app.resolve("lib") && it.fileName.toString().endsWith(".jar") }
        }.sorted().toList()
        val required = listOf("core", "adapters", "contracts").map { app.resolve("lib/sarga-presentation-$it-$version.jar") }
        require(jars.containsAll(required)) { "The retained Presentation application is incomplete." }
        return required + (jars - required.toSet())
    }

    private fun store(): Path {
        val path = environment["SARGA_PRESENTATION_HOME"]?.takeIf(String::isNotBlank)?.let(Path::of)
            ?: when (platform) {
                "macos-arm64" -> home.resolve("Library/Application Support/Sarga/Presentation")
                "windows-x64" -> dataHome("LOCALAPPDATA", home.resolve("AppData/Local")).resolve("Sarga/Presentation")
                else -> dataHome("XDG_DATA_HOME", home.resolve(".local/share")).resolve("sarga/presentation")
            }
        require(path.isAbsolute && path == path.normalize()) { "The Presentation store must be absolute and canonical." }
        return path
    }

    private fun dataHome(name: String, fallback: Path): Path =
        environment[name]?.takeIf(String::isNotBlank)?.let(Path::of) ?: fallback

    private fun verifyFile(file: Path, pin: JsonNode) {
        require(pin.isObject && pin.path("size").isIntegralNumber && pin.path("size").canConvertToLong()) {
            "The Presentation inventory has no valid file pin for ${file.fileName}."
        }
        require(Files.isRegularFile(file, NOFOLLOW_LINKS) && file.toRealPath() == file &&
            Files.size(file) == pin.path("size").longValue() && sha256(file) == pin.requiredText("sha256")) {
            "The retained Presentation file differs from its manifest: ${file.fileName}."
        }
    }

    private fun readRecord(path: Path, limit: Int): JsonNode {
        require(Files.isRegularFile(path, NOFOLLOW_LINKS) && path == path.toRealPath()) {
            "The Presentation inventory must be a canonical regular file."
        }
        val data = Files.newInputStream(path, NOFOLLOW_LINKS).use { it.readNBytes(limit + 1) }
        require(data.size in 1..limit) { "The Presentation inventory exceeds its size limit." }
        return json.readTree(data).also { require(it != null && it.isObject) }
    }

    private fun sha256(path: Path): String {
        val digest = MessageDigest.getInstance("SHA-256")
        DigestInputStream(Files.newInputStream(path, NOFOLLOW_LINKS), digest).use { input ->
            input.transferTo(OutputStream.nullOutputStream())
        }
        return HexFormat.of().formatHex(digest.digest())
    }

    companion object {
        private const val PLUGIN_ID = "aurora.dreamiverse.sarga.presentation"
        private const val LOCK_LIMIT = 16_384
        private const val INVENTORY_LIMIT = 8 * 1024 * 1024
        private val LOCK_FIELDS = setOf("schemaVersion", "pluginId", "version", "manifestSha256")
        private val VERSION = Regex("[0-9][A-Za-z0-9.+-]{0,80}")
        private val SHA256 = Regex("[0-9a-f]{64}")
        private val json = ObjectMapper().enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)

        fun presentationPlatform(osName: String, architecture: String): String {
            val os = osName.lowercase(Locale.ROOT)
            val arch = architecture.lowercase(Locale.ROOT)
            return when {
                os.startsWith("mac") && arch in setOf("arm64", "aarch64") -> "macos-arm64"
                os.startsWith("windows") && arch in setOf("amd64", "x86_64") -> "windows-x64"
                os.startsWith("linux") && arch in setOf("amd64", "x86_64") -> "linux-x64"
                else -> throw IllegalArgumentException("Presentation is unavailable on this host.")
            }
        }
    }
}

internal fun JsonNode.requiredText(key: String): String =
    requireNotNull(path(key).textValue()?.takeIf(String::isNotBlank)) { "The Presentation record is missing $key." }
