package aurora.dreamiverse.sarga.ide.adapter.intellij

import com.fasterxml.jackson.core.JsonParser
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import org.bouncycastle.bcpg.HashAlgorithmTags
import org.bouncycastle.openpgp.PGPObjectFactory
import org.bouncycastle.openpgp.PGPPublicKey
import org.bouncycastle.openpgp.PGPPublicKeyRingCollection
import org.bouncycastle.openpgp.PGPSignature
import org.bouncycastle.openpgp.PGPSignatureList
import org.bouncycastle.openpgp.PGPUtil
import org.bouncycastle.openpgp.operator.bc.BcKeyFingerprintCalculator
import org.bouncycastle.openpgp.operator.bc.BcPGPContentVerifierBuilderProvider
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.attribute.PosixFilePermissions
import java.security.DigestInputStream
import java.security.MessageDigest
import java.time.Instant
import java.util.HexFormat

private const val PRESENTATION_ID = "aurora.dreamiverse.sarga.presentation"
internal const val PRESENTATION_HOST = "macos-arm64"
private const val HOST_PREFIX = "hosts/$PRESENTATION_HOST/"
private const val APP = HOST_PREFIX + "application/"
private const val MANIFEST = "presentation-manifest.json"
private const val SIGNATURE = "presentation-manifest.sig"
private const val PUBLISHER = "presentation-publisher.asc"
internal const val PRESENTATION_RECEIPT = "presentation-install.json"
private val controlFiles = listOf(MANIFEST, SIGNATURE, PUBLISHER)
private val digestPattern = Regex("[0-9a-f]{64}")
private val versionPattern = Regex("[0-9][A-Za-z0-9.+-]{0,80}")
private val pathPartPattern = Regex("[A-Za-z0-9_.+@-]+")
private val hostPathPattern = Regex("hosts/(macos-arm64|linux-x64|windows-x64)/application/.+")
private const val CONTROL_LIMIT = 8 * 1024 * 1024
private const val PAYLOAD_LIMIT = 512L * 1024 * 1024

internal val presentationJson: ObjectMapper =
    ObjectMapper()
        .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
        .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)

internal data class IntellijPresentationPin(
    val version: String,
    val manifestSha256: String,
) {
    fun record() =
        mapOf(
            "schemaVersion" to 1,
            "pluginId" to PRESENTATION_ID,
            "version" to version,
            "manifestSha256" to manifestSha256,
        )

    companion object {
        fun read(row: JsonNode): IntellijPresentationPin {
            row.fieldsExactly("schemaVersion", "pluginId", "version", "manifestSha256")
            require(
                row.path("schemaVersion").isInt && row.path("schemaVersion").intValue() == 1 &&
                    row.text("pluginId") == PRESENTATION_ID,
            ) { "Invalid Presentation selection." }
            val version = row.text("version")
            val digest = row.text("manifestSha256")
            require(
                versionPattern.matches(version) && digestPattern.matches(digest),
            ) { "Invalid Presentation release pin." }
            return IntellijPresentationPin(version, digest)
        }
    }
}

internal data class IntellijPresentationTrust(
    val publisherFingerprint: String,
    val publisherKeySha256: String,
) {
    init {
        require(
            Regex("([0-9A-F]{40}|[0-9A-F]{64})").matches(publisherFingerprint) &&
                digestPattern.matches(publisherKeySha256),
        ) { "Invalid Presentation publisher trust record." }
    }

    companion object {
        fun read(row: JsonNode): IntellijPresentationTrust {
            row.fieldsExactly("publisherFingerprint", "publisherKeySha256")
            return IntellijPresentationTrust(row.text("publisherFingerprint"), row.text("publisherKeySha256"))
        }
    }
}

private data class PresentationFilePin(
    val size: Long,
    val sha256: String,
)

internal class IntellijPresentationBundle private constructor(
    private val root: Path,
    val pin: IntellijPresentationPin,
    val trust: IntellijPresentationTrust,
    private val files: Map<String, PresentationFilePin>,
    private val installed: Boolean,
) {
    fun receipt() =
        mapOf(
            "schemaVersion" to 1,
            "version" to pin.version,
            "manifestSha256" to pin.manifestSha256,
            "publisherFingerprint" to trust.publisherFingerprint,
            "host" to PRESENTATION_HOST,
            "files" to files.mapKeys { (name, _) -> name.removePrefix(HOST_PREFIX) },
        )

    fun verifyFiles() {
        for ((name, pin) in files) verify(name, pin, OutputStream.nullOutputStream())
    }

    fun copyFiles(
        destination: Path,
        flatten: Boolean,
    ) {
        for ((name, pin) in files) {
            val relative = if (flatten) name.removePrefix(HOST_PREFIX) else name
            val file = destination.resolve(relative)
            Files.createDirectories(file.parent)
            Files.newOutputStream(file, CREATE_NEW).use { output -> verify(name, pin, output) }
            if (name == APP + "bin/sarga-presentation" || name == APP + "libexec/media/ffmpeg") {
                Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rwxr-xr-x"))
            }
        }
    }

    private fun verify(
        name: String,
        pin: PresentationFilePin,
        output: OutputStream,
    ) {
        val file = root.resolve(if (installed) name.removePrefix(HOST_PREFIX) else name)
        requireRegular(file)
        require(Files.size(file) == pin.size) { "Presentation file size differs from the signed manifest: $name" }
        val digest = MessageDigest.getInstance("SHA-256")
        DigestInputStream(Files.newInputStream(file, NOFOLLOW_LINKS), digest).use { input ->
            // Stop copying at the signed size even if the source is being changed.
            var remaining = pin.size
            val buffer = ByteArray(64 * 1024)
            while (remaining > 0) {
                val count = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
                require(count > 0) { "Presentation file ended before its signed size: $name" }
                output.write(buffer, 0, count)
                remaining -= count
            }
            require(input.read() == -1) { "Presentation file exceeds the signed size: $name" }
        }
        require(HexFormat.of().formatHex(digest.digest()) == pin.sha256) {
            "Presentation file differs from its manifest: $name"
        }
    }

    companion object {
        fun open(
            root: Path,
            trust: IntellijPresentationTrust,
            installedPin: IntellijPresentationPin? = null,
        ): IntellijPresentationBundle {
            require(
                Files.isDirectory(root, NOFOLLOW_LINKS) && root.toRealPath() == root,
            ) { "Presentation root must be canonical." }
            val controls = controlFiles.associateWith { readPresentationBytes(root.resolve(it)) }
            val manifest = controls.getValue(MANIFEST)
            verifyPublisher(manifest, controls.getValue(SIGNATURE), controls.getValue(PUBLISHER), trust)
            val row = presentationJson.readTree(manifest)
            require(
                row.path("schemaVersion").isInt && row.path("schemaVersion").intValue() == 1 &&
                    row.text("pluginId") == PRESENTATION_ID && row.text("kind") == "presentation-bundle" &&
                    row.text("publisherFingerprint") == trust.publisherFingerprint,
            ) { "Invalid signed Presentation manifest." }
            val version = row.text("version")
            require(versionPattern.matches(version)) { "Invalid Presentation version." }
            val pin = IntellijPresentationPin(version, presentationSha256(manifest))
            require(installedPin == null || installedPin == pin) {
                "The retained Presentation release differs from the selected pin."
            }
            require(
                row.path("javaMajor").isInt && row.path("javaMajor").intValue() in 21..Runtime.version().feature(),
            ) {
                "The Presentation bundle requires a compatible IntelliJ Java runtime."
            }
            val hosted = row.path("hosts")
            val host = hosted.path(PRESENTATION_HOST)
            val codec = APP + "libexec/media/presentation-media.json"
            val launcher = APP + "bin/sarga-presentation"
            host.fieldsExactly("launcher", "codecInventory")
            require(
                host.text("launcher") == launcher && host.text("codecInventory") == codec &&
                    (installedPin != null || hosted.size() == 1),
            ) { "The IntelliJ ZIP requires a macOS ARM64 Presentation bundle." }
            val files = payload(row.path("files"), installedPin != null)
            val executable = APP + "libexec/media/ffmpeg"
            val jars = listOf("core", "adapters", "contracts").map { APP + "lib/sarga-presentation-$it-$version.jar" }
            require((jars + listOf(launcher, codec, executable)).all { (files[it]?.size ?: 0) > 0 }) {
                "The Presentation launcher, JARs, or media codec is missing."
            }
            val controlPins =
                controls.mapValues { (_, bytes) ->
                    PresentationFilePin(bytes.size.toLong(), presentationSha256(bytes))
                }
            val bundle = IntellijPresentationBundle(root, pin, trust, files + controlPins, installedPin != null)
            val expected =
                (files.keys + controlFiles).mapTo(mutableSetOf()) {
                    if (installedPin == null) it else it.removePrefix(HOST_PREFIX)
                }
            if (installedPin != null) expected += PRESENTATION_RECEIPT
            require(inventory(root) == expected) { "Presentation files differ from the signed inventory." }
            if (installedPin != null) {
                require(
                    readPresentationJson(root.resolve(PRESENTATION_RECEIPT)) ==
                        presentationJson.readTree(presentationJson.writeValueAsBytes(bundle.receipt())),
                ) {
                    "The retained Presentation receipt differs from the signed inventory."
                }
            }
            val codecFile = root.resolve(if (installedPin == null) codec else codec.removePrefix(HOST_PREFIX))
            val codecRow = presentationJson.readTree(readPresentationBytes(codecFile, 16_384))
            require(
                codecRow.path("schemaVersion").asInt() == 1 && codecRow.text("host") == "macos/aarch64" &&
                    codecRow.text("binary") == "ffmpeg" && codecRow.text("sha256") == files.getValue(executable).sha256,
            ) {
                "The Presentation codec inventory differs from the signed payload."
            }
            return bundle
        }

        private fun payload(
            node: JsonNode,
            installed: Boolean,
        ): Map<String, PresentationFilePin> {
            require(node.isObject) { "The signed Presentation manifest has no file inventory." }
            val published = linkedMapOf<String, PresentationFilePin>()
            var total = 0L
            for ((name, row) in node.properties()) {
                require(
                    (name.startsWith("maven/") || hostPathPattern.matches(name)) &&
                        name.split('/').all { pathPartPattern.matches(it) && it != "." && it != ".." },
                ) {
                    "Invalid signed Presentation path: $name"
                }
                if (!name.startsWith("maven/") && !name.startsWith(HOST_PREFIX)) {
                    require(installed) { "The IntelliJ ZIP can only carry the macOS ARM64 Presentation host." }
                    continue
                }
                row.fieldsExactly("size", "sha256")
                val size = row.path("size")
                val digest = row.text("sha256")
                require(
                    size.isIntegralNumber && size.canConvertToLong() &&
                        size.longValue() in 0..(PAYLOAD_LIMIT - total) && digestPattern.matches(digest),
                ) { "Invalid signed Presentation file pin: $name" }
                total += size.longValue()
                published[name] = PresentationFilePin(size.longValue(), digest)
            }
            require(
                published.keys
                    .map(String::lowercase)
                    .toSet()
                    .size == published.size,
            ) {
                "Signed Presentation paths collide on a case-insensitive filesystem."
            }
            return published
        }

        private fun inventory(root: Path): Set<String> =
            Files.walk(root).use { paths ->
                paths
                    .filter { !Files.isDirectory(it, NOFOLLOW_LINKS) }
                    .map {
                        requireRegular(it)
                        root.relativize(it).joinToString("/")
                    }.toList()
                    .toSet()
            }

        private fun verifyPublisher(
            manifest: ByteArray,
            signature: ByteArray,
            key: ByteArray,
            trust: IntellijPresentationTrust,
        ) {
            require(presentationSha256(key) == trust.publisherKeySha256) {
                "Presentation publisher key differs from the approved key."
            }
            val calculator = BcKeyFingerprintCalculator()
            val rings = PGPUtil.getDecoderStream(key.inputStream()).use { PGPPublicKeyRingCollection(it, calculator) }
            val ring = rings.keyRings.asSequence().single()
            val primary = ring.publicKey
            require(HexFormat.of().withUpperCase().formatHex(primary.fingerprint) == trust.publisherFingerprint) {
                "Presentation publisher fingerprint does not match."
            }
            val detached =
                PGPUtil.getDecoderStream(signature.inputStream()).use {
                    val reader = PGPObjectFactory(it, calculator)
                    val packets = reader.nextObject() as? PGPSignatureList
                    require(
                        packets?.size() == 1 && reader.nextObject() == null,
                    ) { "Expected one detached Presentation signature." }
                    packets[0]
                }
            val signer =
                requireNotNull(ring.getPublicKey(detached.keyID)) {
                    "Presentation signature does not belong to the approved publisher."
                }
            val now = Instant.now()
            require(
                detached.signatureType == PGPSignature.BINARY_DOCUMENT &&
                    detached.hashAlgorithm in
                    setOf(HashAlgorithmTags.SHA256, HashAlgorithmTags.SHA384, HashAlgorithmTags.SHA512) &&
                    !detached.creationTime.toInstant().isAfter(now) && validKey(primary, now) && validKey(signer, now),
            ) {
                "Invalid Presentation signature type, digest, or key validity."
            }
            val verifier = BcPGPContentVerifierBuilderProvider()
            if (signer.keyID != primary.keyID) {
                val bound =
                    signer.getSignaturesOfType(PGPSignature.SUBKEY_BINDING).asSequence().any { binding ->
                        binding.init(verifier, primary)
                        binding.verifyCertification(primary, signer) &&
                            binding.hashedSubPackets.embeddedSignatures?.iterator()?.asSequence()?.any { back ->
                                back.signatureType == PGPSignature.PRIMARYKEY_BINDING &&
                                    back.also { it.init(verifier, signer) }.verifyCertification(primary, signer)
                            } == true
                    }
                require(bound) { "The Presentation signing subkey is not bound to the approved publisher." }
            }
            detached.init(verifier, signer)
            detached.update(manifest)
            require(detached.verify()) { "Presentation manifest signature verification failed." }
        }

        private fun validKey(
            key: PGPPublicKey,
            now: Instant,
        ): Boolean =
            !key.hasRevocation() && !key.creationTime.toInstant().isAfter(now) &&
                (key.validSeconds == 0L || now.isBefore(key.creationTime.toInstant().plusSeconds(key.validSeconds)))
    }
}

internal fun readPresentationJson(
    path: Path,
    limit: Int = CONTROL_LIMIT,
): JsonNode = presentationJson.readTree(readPresentationBytes(path, limit))

internal fun readPresentationBytes(
    path: Path,
    limit: Int = CONTROL_LIMIT,
): ByteArray {
    requireRegular(path)
    return Files.newInputStream(path, NOFOLLOW_LINKS).use { it.readNBytes(limit + 1) }.also {
        require(it.size in 1..limit) { "Presentation record exceeds its size limit: ${path.fileName}" }
    }
}

internal fun presentationSha256(bytes: ByteArray): String =
    HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))

private fun requireRegular(path: Path) {
    require(Files.isRegularFile(path, NOFOLLOW_LINKS) && path.toRealPath() == path) {
        "Presentation files must be canonical and cannot follow links: $path"
    }
}

private fun JsonNode.fieldsExactly(vararg names: String) =
    require(isObject && fieldNames().asSequence().toSet() == names.toSet()) { "Invalid Presentation record fields." }

private fun JsonNode.text(name: String): String =
    requireNotNull(path(name).textValue()) { "Missing Presentation field: $name" }
