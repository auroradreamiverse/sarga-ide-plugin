package aurora.dreamiverse.sarga.ide.service.project.scaffolding

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.FileChange
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldPlan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Uri
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.CREATE_NEW

internal class ScaffoldWriter(
    private val validation: ScaffoldValidator,
) {
    fun apply(plan: ScaffoldPlan): Uri =
        apply(plan.destination, plan.changes, emptyList()) { validation.unchanged(plan) }

    fun apply(plan: LocalScaffoldPlan): Uri =
        apply(plan.review.destination, plan.changes, plan.review.directories) {
            val destination = Path.of(plan.review.destination)
            require(
                destination.parent.toRealPath() == destination.parent && Files.notExists(destination, NOFOLLOW_LINKS),
            ) {
                "The reviewed destination is no longer available."
            }
        }

    private fun apply(
        location: Uri,
        changes: List<FileChange>,
        directories: List<String>,
        unchanged: () -> Unit,
    ): Uri {
        unchanged()
        val destination = Path.of(location)
        val stage = Files.createTempDirectory(destination.parent, ".sarga-scaffold-")
        val content = stage.resolve("project")
        val (additions, edits) = changes.partition { Path.of(it.path).startsWith(destination) }
        val registration = edits.singleOrNull()
        var stagedSettings: Path? = null
        try {
            Files.createDirectory(content)
            directories.forEach { Files.createDirectories(content.resolve(it)) }
            for (file in additions) {
                val target = content.resolve(destination.relativize(Path.of(file.path)))
                Files.createDirectories(target.parent)
                write(target, file)
            }
            if (registration != null) {
                val settings = Path.of(registration.path)
                val staged = Files.createTempFile(settings.parent, ".sarga-settings-", ".tmp")
                stagedSettings = staged
                Files.write(staged, registration.after.toByteArray())
                if ("posix" in settings.fileSystem.supportedFileAttributeViews()) {
                    Files.setPosixFilePermissions(staged, Files.getPosixFilePermissions(settings, NOFOLLOW_LINKS))
                }
            }

            unchanged()
            Files.move(content, destination)
            if (registration != null && stagedSettings != null) {
                val settings = Path.of(registration.path)
                try {
                    require(Files.isRegularFile(settings, NOFOLLOW_LINKS) && ScaffoldValidator.hash(settings) == registration.before) {
                        "Gradle settings changed after preview."
                    }
                    Files.move(stagedSettings, settings, ATOMIC_MOVE, REPLACE_EXISTING)
                } catch (failure: Exception) {
                    try {
                        restore(destination, content, additions)
                    } catch (restore: Exception) {
                        error("Could not register the module. Its directory has been retained at $destination. ${failure.message} ${restore.message}")
                    }
                    throw failure
                }
            }
            return location
        } finally {
            stagedSettings?.let(Files::deleteIfExists)
            Files.walk(stage).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) }
        }
    }

    fun restore(
        destination: Path,
        stage: Path,
        written: List<FileChange>,
    ) {
        val expected = written.associateBy { Path.of(it.path) }
        val observed = Files.walk(destination).use { paths -> paths.toList() }
        val allowed = expected.keys.flatMap { path -> generateSequence(path, Path::getParent).takeWhile { it.startsWith(destination) } }.toSet()
        check(observed.toSet() == allowed && expected.all { (path, file) ->
            Files.isRegularFile(path, NOFOLLOW_LINKS) && Files.readAllBytes(path).contentEquals(file.after.toByteArray())
        }) { "Its contents changed during registration." }
        Files.move(destination, stage)
    }

    private fun write(path: Path, file: FileChange) {
        Files.write(path, file.after.toByteArray(), CREATE_NEW)
        if (file.executable && "posix" in path.fileSystem.supportedFileAttributeViews()) {
            check(path.toFile().setExecutable(true, false)) { "Could not make $path executable." }
        }
    }
}
