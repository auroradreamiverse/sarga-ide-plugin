package aurora.dreamiverse.sarga.ide.service.project.scaffolding

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.FileChange
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldPlan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Uri
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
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

    fun apply(
        root: Path,
        plan: LocalModulePlan,
        unchanged: () -> Unit,
    ): Uri {
        val destination = Path.of(plan.review.destination)
        val directories = plan.review.directories.map { destination.relativize(root.resolve(it)).toString() }
        return apply(plan.review.destination, plan.changes, directories, unchanged)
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
        val registrations = mutableListOf<ScaffoldRegistration>()
        try {
            Files.createDirectory(content)
            directories.forEach { Files.createDirectories(content.resolve(it)) }
            for (file in additions) {
                val target = content.resolve(destination.relativize(Path.of(file.path)))
                Files.createDirectories(target.parent)
                write(target, file)
            }
            edits.forEach { registrations.add(ScaffoldRegistration.stage(it)) }
            unchanged()
            Files.move(content, destination)
            commit(destination, content, additions, directories, registrations)
            return location
        } finally {
            registrations.forEach(ScaffoldRegistration::close)
            Files.walk(stage).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) }
        }
    }

    internal fun commit(
        destination: Path,
        stage: Path,
        additions: List<FileChange>,
        directories: List<String>,
        registrations: List<ScaffoldRegistration>,
    ) {
        val applied = mutableListOf<ScaffoldRegistration>()
        try {
            for (entry in registrations) {
                entry.apply()
                applied.add(entry)
            }
        } catch (failure: Exception) {
            val conflicts = applied.asReversed().mapNotNull { runCatching { it.restore() }.exceptionOrNull() }
            val moduleConflict =
                if (conflicts.isEmpty()) {
                    runCatching { restore(destination, stage, additions, directories) }.exceptionOrNull()
                } else {
                    IllegalStateException("The generated module was kept at $destination.")
                }
            val details = (conflicts + listOfNotNull(moduleConflict)).mapNotNull(Throwable::message)
            if (details.isNotEmpty()) {
                throw IllegalStateException(
                    (listOfNotNull(failure.message) + details).joinToString(" "),
                    failure,
                )
            }
            throw failure
        }
    }

    fun restore(
        destination: Path,
        stage: Path,
        written: List<FileChange>,
        directories: List<String> = emptyList(),
    ) {
        val expected = written.associateBy { Path.of(it.path) }
        val observed = Files.walk(destination).use { paths -> paths.toList() }
        val allowed =
            expected.keys
                .flatMap { path ->
                    generateSequence(path, Path::getParent).takeWhile { it.startsWith(destination) }
                }.toSet()
        val expectedPaths = allowed + directories.map(destination::resolve)
        check(
            observed.toSet() == expectedPaths &&
                expected.all { (path, file) ->
                    Files.isRegularFile(path, NOFOLLOW_LINKS) &&
                        Files.readAllBytes(path).contentEquals(file.after.toByteArray())
                },
        ) { "Its contents changed during registration." }
        Files.move(destination, stage)
    }

    private fun write(path: Path, file: FileChange) {
        Files.write(path, file.after.toByteArray(), CREATE_NEW)
        if (file.executable && "posix" in path.fileSystem.supportedFileAttributeViews()) {
            check(path.toFile().setExecutable(true, false)) { "Could not make $path executable." }
        }
    }
}
