package aurora.dreamiverse.sarga.ide.service.delivery.distribution

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import java.io.IOException
import java.io.OutputStream
import java.io.UncheckedIOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.HexFormat

/** Verifies saved receipts produced by the Gradle and SDK integration boundaries. */
internal class DeliveryPackageFiles {
    fun verify(ref: ArtefactRef): Result<Unit> = try {
        verifyFile(ref)
    } catch (failure: IOException) {
        deliveryFailure("delivery.package-read", failure.message ?: "The selected package could not be read.")
    } catch (failure: UncheckedIOException) {
        deliveryFailure("delivery.package-read", failure.message ?: "The selected package directory could not be read.")
    } catch (failure: IllegalArgumentException) {
        deliveryFailure("delivery.package-location", failure.message ?: "The selected package path is invalid.")
    }

    private fun verifyFile(ref: ArtefactRef): Result<Unit> {
        val workspace = requireNotNull(ref.target).workspace.root
        require(workspace.scheme == "file" && ref.uri.scheme == "file") {
            "Select a saved package in a local workspace."
        }
        val root = Path.of(workspace).toRealPath()
        val path = Path.of(ref.uri)
        val actual = path.toRealPath()
        if (!actual.startsWith(root) || Files.isSymbolicLink(path)) {
            return deliveryFailure("delivery.package-location", "Select an attributable saved package inside the workspace.")
        }
        val fingerprint = when {
            ref.format == "directory" && Files.isDirectory(actual, NOFOLLOW_LINKS) -> directoryDigest(actual)
            ref.format != "directory" && Files.isRegularFile(actual, NOFOLLOW_LINKS) -> fileDigest(actual)
            else -> return deliveryFailure("delivery.package-format", "The saved package does not match the recorded file or directory format.")
        }
        return if (fingerprint == ref.identity) Result.success(Unit) else {
            deliveryFailure("delivery.package-changed", "The saved package differs from the reviewed content fingerprint.")
        }
    }

    private fun directoryDigest(root: Path): String {
        val digest = MessageDigest.getInstance("SHA-256")
        Files.walk(root).use { paths ->
            paths.sorted().forEach { path ->
                require(!Files.isSymbolicLink(path)) { "The saved package directory contains a symbolic link." }
                digest.update(root.relativize(path).joinToString("/").toByteArray(Charsets.UTF_8))
                digest.update(0)
                if (Files.isRegularFile(path, NOFOLLOW_LINKS)) digest.update(fileDigest(path).toByteArray(Charsets.UTF_8))
                digest.update(0)
            }
        }
        return HexFormat.of().formatHex(digest.digest())
    }

    private fun fileDigest(path: Path): String {
        val digest = MessageDigest.getInstance("SHA-256")
        DigestInputStream(Files.newInputStream(path, NOFOLLOW_LINKS), digest).use { it.transferTo(OutputStream.nullOutputStream()) }
        return HexFormat.of().formatHex(digest.digest())
    }
}
