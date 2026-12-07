package aurora.dreamiverse.sarga.ide.adapter.intellij

import java.nio.file.DirectoryNotEmptyException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardOpenOption.CREATE_NEW

/** Installs a verified Presentation release locally using the same store as the shared host. */
internal class IntellijPresentationProvisioner(
    private val assets: Path,
    private val store: Path =
        System
            .getenv("SARGA_PRESENTATION_HOME")
            ?.trim()
            ?.takeIf(String::isNotEmpty)
            ?.let(Path::of)
            ?: Path.of(System.getProperty("user.home"), "Library", "Application Support", "Sarga", "Presentation"),
    private val supported: Boolean =
        System.getProperty("os.name").startsWith("Mac") &&
            System.getProperty("os.arch") in setOf("aarch64", "arm64"),
) {
    fun ensure(workspace: Path): IntellijPresentationPin? {
        if (!supported || !Files.exists(assets, NOFOLLOW_LINKS) || !Files.isDirectory(workspace)) return null
        val root = workspace.toRealPath()
        val authored = root.resolve("src/main/storyboards")
        if (!Files.isDirectory(authored, NOFOLLOW_LINKS) || authored.toRealPath() != authored) return null
        return try {
            require(
                store.isAbsolute && store == store.normalize(),
            ) { "The Presentation store must be absolute and canonical." }
            val trust = IntellijPresentationTrust.read(readPresentationJson(assets.resolve("trust.json"), 16_384))
            select(root, trust)
        } catch (missing: IntellijPresentationPinMissing) {
            throw missing
        } catch (failure: Exception) {
            throw IllegalStateException("PRESENTATION_BUNDLE_INVALID: ${failure.message}", failure)
        }
    }

    private fun select(
        workspace: Path,
        trust: IntellijPresentationTrust,
    ): IntellijPresentationPin {
        val lock = workspace.resolve("gradle/presentation.lock.json")
        if (Files.exists(lock, NOFOLLOW_LINKS)) {
            val pin = IntellijPresentationPin.read(readPresentationJson(lock, 16_384))
            if (!reuse(pin, trust)) {
                val bundled = IntellijPresentationBundle.open(assets.resolve("bundle"), trust)
                if (pin != bundled.pin) throw IntellijPresentationPinMissing(pin)
                install(bundled)
            }
            return pin
        }
        val active = store.resolve("active.json")
        if (Files.exists(active, NOFOLLOW_LINKS)) return requireInstalled(active, trust)
        val bundled = IntellijPresentationBundle.open(assets.resolve("bundle"), trust)
        if (!reuse(bundled.pin, trust)) install(bundled)
        val staging = Files.createTempDirectory(store, ".active-")
        try {
            val candidate = staging.resolve("active.json")
            Files.write(candidate, presentationJson.writeValueAsBytes(bundled.pin.record()), CREATE_NEW)
            return try {
                Files.createLink(active, candidate)
                bundled.pin
            } catch (_: FileAlreadyExistsException) {
                requireInstalled(active, trust)
            }
        } finally {
            staging.toFile().deleteRecursively()
        }
    }

    private fun requireInstalled(
        active: Path,
        trust: IntellijPresentationTrust,
    ): IntellijPresentationPin {
        val pin = IntellijPresentationPin.read(readPresentationJson(active, 16_384))
        if (!reuse(pin, trust)) throw IntellijPresentationPinMissing(pin)
        return pin
    }

    private fun release(pin: IntellijPresentationPin) =
        store.resolve("releases").resolve(pin.version).resolve(pin.manifestSha256)

    private fun reuse(
        pin: IntellijPresentationPin,
        trust: IntellijPresentationTrust,
    ): Boolean {
        val release = release(pin)
        if (!Files.exists(release, NOFOLLOW_LINKS)) return false
        IntellijPresentationBundle.open(release, trust, pin).verifyFiles()
        return true
    }

    private fun install(bundle: IntellijPresentationBundle) {
        val releases = store.resolve("releases")
        val existing = generateSequence(releases, Path::getParent).first { Files.exists(it, NOFOLLOW_LINKS) }
        require(Files.isDirectory(existing, NOFOLLOW_LINKS) && existing.toRealPath() == existing) {
            "The Presentation store cannot follow links."
        }
        Files.createDirectories(releases)
        require(releases.toRealPath() == releases) { "The Presentation store cannot follow links." }
        val version = release(bundle.pin).parent
        val staging = Files.createTempDirectory(releases, ".presentation-")
        try {
            val stagedVersion = Files.createDirectory(staging.resolve(bundle.pin.version))
            val stagedRelease = Files.createDirectory(stagedVersion.resolve(bundle.pin.manifestSha256))
            bundle.copyFiles(stagedRelease, flatten = true)
            Files.write(
                stagedRelease.resolve(PRESENTATION_RECEIPT),
                presentationJson.writeValueAsBytes(bundle.receipt()),
                CREATE_NEW,
            )
            if (Files.notExists(version, NOFOLLOW_LINKS)) {
                try {
                    Files.move(stagedVersion, version, ATOMIC_MOVE)
                    return
                } catch (_: FileAlreadyExistsException) {
                    // Verify the release published by the other installer.
                } catch (_: DirectoryNotEmptyException) {
                    // Verify the release published by the other installer.
                }
            }
            require(
                Files.isDirectory(version, NOFOLLOW_LINKS) && version.toRealPath() == version &&
                    Files.list(version).use { it.toList() } == listOf(release(bundle.pin)) &&
                    reuse(bundle.pin, bundle.trust),
            ) {
                "Presentation version ${bundle.pin.version} already has a different manifest."
            }
        } finally {
            staging.toFile().deleteRecursively()
        }
    }
}

private class IntellijPresentationPinMissing(
    pin: IntellijPresentationPin,
) : IllegalStateException(
        "PRESENTATION_PIN_NOT_INSTALLED: Presentation ${pin.version} (${pin.manifestSha256}) is not installed.",
    )

/** Build-only entry point. The packaging task supplies the independently approved key and fingerprint. */
internal object IntellijPresentationBundleStager {
    @JvmStatic
    fun main(arguments: Array<String>) {
        require(
            arguments.size == 4,
        ) { "Supply the bundle, approved key, publisher fingerprint, and staging directory." }
        val input = Path.of(arguments[0]).toRealPath()
        val key = readPresentationBytes(Path.of(arguments[1]).toRealPath())
        val trust = IntellijPresentationTrust(arguments[2], presentationSha256(key))
        val bundle = IntellijPresentationBundle.open(input, trust)
        val output = Path.of(arguments[3]).toAbsolutePath().normalize()
        require(
            !output.startsWith(input) && !input.startsWith(output),
        ) { "Stage Presentation outside its source bundle." }
        require(!Files.isSymbolicLink(output)) { "Presentation staging cannot follow links." }
        if (Files.exists(output, NOFOLLOW_LINKS)) check(output.toFile().deleteRecursively())
        Files.createDirectories(output)
        bundle.copyFiles(Files.createDirectory(output.resolve("bundle")), flatten = false)
        Files.write(output.resolve("trust.json"), presentationJson.writeValueAsBytes(trust), CREATE_NEW)
    }
}
