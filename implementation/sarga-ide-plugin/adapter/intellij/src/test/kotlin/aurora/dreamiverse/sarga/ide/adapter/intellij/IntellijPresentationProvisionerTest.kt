package aurora.dreamiverse.sarga.ide.adapter.intellij

import com.fasterxml.jackson.databind.node.ObjectNode
import org.bouncycastle.bcpg.HashAlgorithmTags
import org.bouncycastle.bcpg.PublicKeyAlgorithmTags
import org.bouncycastle.openpgp.PGPKeyRingGenerator
import org.bouncycastle.openpgp.PGPSignature
import org.bouncycastle.openpgp.PGPSignatureGenerator
import org.bouncycastle.openpgp.operator.jcajce.JcaPGPContentSignerBuilder
import org.bouncycastle.openpgp.operator.jcajce.JcaPGPDigestCalculatorProviderBuilder
import org.bouncycastle.openpgp.operator.jcajce.JcaPGPKeyPair
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyPairGenerator
import java.time.Instant
import java.util.Date
import java.util.HexFormat

class IntellijPresentationProvisionerTest {
    @TempDir
    lateinit var temp: Path
    private val app = "hosts/macos-arm64/application"

    @Test
    fun `selects a fresh release and reuses a signed installation from either pin source`() {
        val fixture = fixture()
        val pin = fixture.installer().ensure(fixture.workspace)!!
        val active = fixture.store.resolve("active.json")
        val receipt = fixture.release(pin).resolve(PRESENTATION_RECEIPT)
        val before = Files.readAttributes(receipt, "unix:ino").getValue("ino")
        assertEquals(pin, IntellijPresentationPin.read(readPresentationJson(active)))
        assertEquals(pin, fixture.installer().ensure(fixture.workspace))
        Files.delete(active)
        fixture.lock(pin)
        assertEquals(pin, fixture.installer().ensure(fixture.workspace))
        assertTrue(Files.notExists(active))
        assertEquals(before, Files.readAttributes(receipt, "unix:ino").getValue("ino"))
        Files.delete(fixture.lockPath)
        assertEquals(pin, fixture.installer().ensure(fixture.workspace))
        assertEquals(before, Files.readAttributes(receipt, "unix:ino").getValue("ino"))
    }

    @Test
    fun `keeps an existing active selection when provisioning an exact workspace lock`() {
        val first = fixture("first", version = "1.0")
        val active = first.installer().ensure(first.workspace)!!
        val next = fixture("next", version = "1.1")
        val selected = next.pin()
        next.lock(selected)
        assertEquals(selected, IntellijPresentationProvisioner(next.assets, first.store, true).ensure(next.workspace))
        assertEquals(active, IntellijPresentationPin.read(readPresentationJson(first.store.resolve("active.json"))))
        assertEquals(selected, IntellijPresentationProvisioner(first.assets, first.store, true).ensure(next.workspace))
    }

    @Test
    fun `refuses a mismatched pin and a conflicting digest for an installed version`() {
        val original = fixture("original")
        val active = original.installer().ensure(original.workspace)!!
        val next = fixture("changed")
        assertTrue(next.pin() != active)
        next.lock(next.pin())
        assertInvalid("already has a different manifest") {
            IntellijPresentationProvisioner(next.assets, original.store, true).ensure(next.workspace)
        }
        next.lock(next.pin().copy(manifestSha256 = "f".repeat(64)))
        val unavailable = assertThrows(IllegalStateException::class.java) { next.installer().ensure(next.workspace) }
        assertTrue(unavailable.message.orEmpty().startsWith("PRESENTATION_PIN_NOT_INSTALLED:"))
        assertTrue(Files.notExists(next.store))
    }

    @Test
    fun `does not fall back when a retained release or its controls have changed`() {
        val fixture = fixture()
        val pin = fixture.installer().ensure(fixture.workspace)!!
        val release = fixture.release(pin)
        val receipt = release.resolve(PRESENTATION_RECEIPT)
        val original = Files.readAllBytes(receipt)
        Files.writeString(receipt, "{}")
        assertInvalid("receipt differs") { fixture.installer().ensure(fixture.workspace) }
        Files.write(receipt, original)
        Files.writeString(release.resolve("application/bin/sarga-presentation"), "arbitrary replacement")
        assertInvalid("size differs") { fixture.installer().ensure(fixture.workspace) }
        Files.write(
            fixture.store.resolve("active.json"),
            presentationJson.writeValueAsBytes(pin.copy(version = "99.0").record()),
        )
        val unavailable =
            assertThrows(IllegalStateException::class.java) { fixture.installer().ensure(fixture.workspace) }
        assertTrue(unavailable.message.orEmpty().startsWith("PRESENTATION_PIN_NOT_INSTALLED:"))
    }

    @Test
    fun `rejects unsigned changes to the manifest publisher signature and payload`() {
        val fixture = fixture()
        for ((file, diagnostic) in listOf(
            "presentation-manifest.json" to "signature verification failed",
            "presentation-publisher.asc" to "publisher key differs",
            "$app/libexec/media/ffmpeg" to "differs from its manifest",
        )) {
            val path = fixture.bundle.resolve(file)
            val original = Files.readAllBytes(path)
            val altered = original.copyOf()
            altered[0] = (altered[0].toInt() xor 1).toByte()
            Files.write(path, altered)
            assertInvalid(diagnostic) { fixture.installer().ensure(fixture.workspace) }
            assertTrue(Files.notExists(fixture.store.resolve("active.json")))
            Files.write(path, original)
        }
        Files.write(fixture.bundle.resolve("presentation-manifest.sig"), byteArrayOf(1, 2, 3))
        assertInvalid("") { fixture.installer().ensure(fixture.workspace) }
    }

    @Test
    fun `rejects incompatible and unsafe instructions even when they are signed`() {
        val attempts =
            listOf<Pair<String, (ObjectNode) -> Unit>>(
                "Invalid signed Presentation manifest." to { it.put("kind", "unexpected") },
                "Invalid Presentation version." to { it.put("version", "../escape") },
                "compatible IntelliJ Java runtime" to { it.put("javaMajor", 99) },
                "Invalid signed Presentation path" to { row ->
                    (row.path("files") as ObjectNode).set<ObjectNode>("maven/../escape", filePin(byteArrayOf(0)))
                },
                "Invalid signed Presentation file pin" to { row ->
                    (row.path("files").path("$app/libexec/media/ffmpeg") as ObjectNode).put("size", -1)
                },
                "paths collide" to { row ->
                    (row.path("files") as ObjectNode).set<ObjectNode>("maven/MARKER.pom", filePin(byteArrayOf(0)))
                },
                "launcher, JARs, or media codec is missing" to { row ->
                    (row.path("files") as ObjectNode).remove("$app/bin/sarga-presentation")
                },
            )
        for ((index, attempt) in attempts.withIndex()) {
            val fixture = fixture("manifest-$index", amend = attempt.second)
            assertInvalid(attempt.first) { fixture.installer().ensure(fixture.workspace) }
            assertTrue(Files.notExists(fixture.store))
        }
    }

    @Test
    fun `limits provisioning to a local authored workspace with a trusted package location`() {
        val fixture = fixture()
        assertNull(IntellijPresentationProvisioner(fixture.assets, fixture.store, false).ensure(fixture.workspace))
        assertNull(
            IntellijPresentationProvisioner(temp.resolve("missing"), fixture.store, true).ensure(fixture.workspace),
        )
        val other = Files.createDirectory(temp.resolve("other"))
        assertNull(fixture.installer().ensure(other))
        assertInvalid("store must be absolute") {
            IntellijPresentationProvisioner(fixture.assets, Path.of("relative-store"), true).ensure(fixture.workspace)
        }
        Files.writeString(fixture.assets.resolve("trust.json"), "{}")
        assertInvalid("Invalid Presentation record fields") { fixture.installer().ensure(fixture.workspace) }
        assertTrue(Files.notExists(fixture.store))
    }

    @Test
    fun `rejects unsigned additions and symlinks before activating the release`() {
        val fixture = fixture()
        val extra = Files.writeString(fixture.bundle.resolve("unknown"), "unsigned")
        assertInvalid("files differ from the signed inventory") { fixture.installer().ensure(fixture.workspace) }
        Files.delete(extra)
        Files.createSymbolicLink(extra, fixture.bundle.resolve("presentation-manifest.json"))
        assertInvalid("cannot follow links") { fixture.installer().ensure(fixture.workspace) }
        Files.delete(extra)
        val target = Files.createDirectory(temp.resolve("external"))
        Files.createSymbolicLink(fixture.store, target)
        assertInvalid("store cannot follow links") { fixture.installer().ensure(fixture.workspace) }
        assertTrue(Files.list(target).use { it.findAny().isEmpty })
    }

    private fun assertInvalid(
        message: String,
        run: () -> Unit,
    ) {
        val failure = assertThrows(IllegalStateException::class.java, run)
        assertTrue(failure.message.orEmpty().startsWith("PRESENTATION_BUNDLE_INVALID:"))
        assertTrue(failure.message.orEmpty().contains(message), failure.toString())
    }

    private fun fixture(
        name: String = "fixture",
        version: String = "1.0",
        amend: (ObjectNode) -> Unit = {},
    ): Fixture {
        val root = Files.createDirectory(temp.toRealPath().resolve(name))
        val assets = Files.createDirectory(root.resolve("assets"))
        val bundle = Files.createDirectory(assets.resolve("bundle"))
        val workspace =
            Files
                .createDirectories(root.resolve("workspace/src/main/storyboards"))
                .parent.parent.parent
        val codec = "$app/libexec/media/presentation-media.json"
        val ffmpeg = "codec:$name".toByteArray()
        val data =
            mapOf(
                "$app/bin/sarga-presentation" to "#!/bin/sh\n".toByteArray(),
                "$app/libexec/media/ffmpeg" to ffmpeg,
                codec to
                    presentationJson.writeValueAsBytes(
                        mapOf(
                            "schemaVersion" to 1,
                            "host" to "macos/aarch64",
                            "binary" to "ffmpeg",
                            "sha256" to presentationSha256(ffmpeg),
                        ),
                    ),
                "maven/marker.pom" to "<project/>".toByteArray(),
            ) +
                listOf("core", "adapters", "contracts").associate {
                    "$app/lib/sarga-presentation-$it-$version.jar" to
                        it.toByteArray()
                }
        for ((name, value) in data) {
            val file = bundle.resolve(name)
            Files.createDirectories(file.parent)
            Files.write(file, value)
        }
        val trust = IntellijPresentationTrust(fingerprint, presentationSha256(publicKey))
        val row =
            presentationJson.valueToTree<ObjectNode>(
                mapOf(
                    "schemaVersion" to 1,
                    "kind" to "presentation-bundle",
                    "pluginId" to "aurora.dreamiverse.sarga.presentation",
                    "version" to version,
                    "javaMajor" to 21,
                    "publisherFingerprint" to fingerprint,
                    "hosts" to
                        mapOf(
                            "macos-arm64" to
                                mapOf("launcher" to "$app/bin/sarga-presentation", "codecInventory" to codec),
                        ),
                    "files" to data.mapValues { (_, value) -> filePin(value) },
                ),
            )
        amend(row)
        val manifest = presentationJson.writeValueAsBytes(row)
        val signature =
            PGPSignatureGenerator(signer, keys.publicKey)
                .apply {
                    init(PGPSignature.BINARY_DOCUMENT, keys.privateKey)
                    update(manifest)
                }.generate()
                .encoded
        Files.write(bundle.resolve("presentation-manifest.json"), manifest)
        Files.write(bundle.resolve("presentation-manifest.sig"), signature)
        Files.write(bundle.resolve("presentation-publisher.asc"), publicKey)
        Files.write(assets.resolve("trust.json"), presentationJson.writeValueAsBytes(trust))
        return Fixture(assets, bundle, workspace, root.resolve("store"), version)
    }

    private fun filePin(value: ByteArray): ObjectNode =
        presentationJson.valueToTree(mapOf("size" to value.size, "sha256" to presentationSha256(value)))

    private data class Fixture(
        val assets: Path,
        val bundle: Path,
        val workspace: Path,
        val store: Path,
        val version: String,
    ) {
        val lockPath = workspace.resolve("gradle/presentation.lock.json")

        fun pin() =
            IntellijPresentationPin(
                version,
                presentationSha256(Files.readAllBytes(bundle.resolve("presentation-manifest.json"))),
            )

        fun installer() = IntellijPresentationProvisioner(assets, store, true)

        fun lock(pin: IntellijPresentationPin) {
            Files.createDirectories(lockPath.parent)
            Files.write(lockPath, presentationJson.writeValueAsBytes(pin.record()))
        }

        fun release(pin: IntellijPresentationPin): Path =
            store.resolve("releases").resolve(pin.version).resolve(pin.manifestSha256)
    }

    companion object {
        private val keys =
            JcaPGPKeyPair(
                PublicKeyAlgorithmTags.RSA_GENERAL,
                KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair(),
                Date.from(Instant.now().minusSeconds(60)),
            )
        private val signer = JcaPGPContentSignerBuilder(PublicKeyAlgorithmTags.RSA_GENERAL, HashAlgorithmTags.SHA256)
        private val fingerprint = HexFormat.of().withUpperCase().formatHex(keys.publicKey.fingerprint)
        private val publicKey =
            PGPKeyRingGenerator(
                PGPSignature.POSITIVE_CERTIFICATION,
                keys,
                "Presentation tests",
                JcaPGPDigestCalculatorProviderBuilder().build().get(HashAlgorithmTags.SHA1),
                null,
                null,
                signer,
                null,
            ).generatePublicKeyRing().encoded
    }
}
