package aurora.dreamiverse.sarga.ide.service.project.scaffolding

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.FileChange
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.COPY_ATTRIBUTES
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.CREATE_NEW

internal class ScaffoldRegistration private constructor(
    private val change: FileChange,
    private val path: Path,
    private val stage: Path,
) : AutoCloseable {
    private val before = stage.resolve("before")
    private val after = stage.resolve("after")

    fun apply() {
        check(originalIsCurrent()) { "Project registration changed after review: ${path.fileName}." }
        if (change.before == null) {
            Files.move(after, path)
        } else {
            Files.move(after, path, ATOMIC_MOVE, REPLACE_EXISTING)
        }
    }

    fun restore() {
        check(
            Files.isRegularFile(path, NOFOLLOW_LINKS) &&
                Files.readAllBytes(path).contentEquals(change.after.toByteArray()),
        ) {
            "Preserved a concurrent change to ${path.fileName}."
        }
        if (change.before == null) {
            Files.delete(path)
        } else {
            Files.move(before, path, ATOMIC_MOVE, REPLACE_EXISTING)
        }
    }

    override fun close() {
        Files.deleteIfExists(before)
        Files.deleteIfExists(after)
        Files.deleteIfExists(stage)
    }

    private fun originalIsCurrent(): Boolean =
        if (change.before == null) {
            Files.notExists(path, NOFOLLOW_LINKS)
        } else {
            Files.isRegularFile(path, NOFOLLOW_LINKS) && ScaffoldValidator.hash(path) == change.before
        }

    private fun prepare() {
        check(originalIsCurrent()) { "Project registration changed after review: ${path.fileName}." }
        if (change.before != null) {
            Files.copy(path, before, COPY_ATTRIBUTES, NOFOLLOW_LINKS)
            check(Files.isRegularFile(before, NOFOLLOW_LINKS) && ScaffoldValidator.hash(before) == change.before) {
                "Project registration changed while staging: ${path.fileName}."
            }
        }
        Files.write(after, change.after.toByteArray(), CREATE_NEW)
        if (change.before != null && "posix" in path.fileSystem.supportedFileAttributeViews()) {
            Files.setPosixFilePermissions(after, Files.getPosixFilePermissions(before, NOFOLLOW_LINKS))
        }
    }

    companion object {
        fun stage(change: FileChange): ScaffoldRegistration {
            val path = Path.of(change.path)
            val stage = Files.createTempDirectory(path.parent, ".sarga-registration-")
            val registration = ScaffoldRegistration(change, path, stage)
            var ready = false
            try {
                registration.prepare()
                ready = true
                return registration
            } finally {
                if (!ready) registration.close()
            }
        }
    }
}
