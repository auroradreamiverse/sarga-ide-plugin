package aurora.dreamiverse.sarga.ide.adapter.languageserver

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceWatchedInputs
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.util.Properties

/** Locates published and Gradle-backed Sarga projects without evaluating their build scripts. */
internal object WorkspaceDiscovery {
    val watchPatterns: List<String> get() = WorkspaceWatchedInputs.patterns

    fun projects(folder: Path): List<Path> {
        val candidates = mutableListOf<Path>()
        Files.walkFileTree(
            folder,
            object : SimpleFileVisitor<Path>() {
                override fun preVisitDirectory(
                    dir: Path,
                    attrs: BasicFileAttributes,
                ): FileVisitResult {
                    if (dir != folder && !contained(folder, dir, discovery = true)) return FileVisitResult.SKIP_SUBTREE
                    val parent = candidates.lastOrNull(dir::startsWith)
                    if (recognizes(dir, parent)) candidates.add(dir)
                    return if (Thread.currentThread().isInterrupted) {
                        FileVisitResult.TERMINATE
                    } else {
                        FileVisitResult.CONTINUE
                    }
                }

                override fun visitFileFailed(
                    file: Path,
                    exc: IOException,
                ): FileVisitResult = FileVisitResult.CONTINUE
            },
        )
        return candidates.sorted()
    }

    fun recognizes(
        directory: Path,
        parent: Path?,
    ): Boolean {
        if (Files.isRegularFile(directory.resolve("sarga.project.json"), NOFOLLOW_LINKS) ||
            Files.isRegularFile(directory.resolve("sarga.build.json"), NOFOLLOW_LINKS)
        ) {
            return true
        }
        val independent = parent == null || hasGradleSettings(directory)
        // Module catalogues belong to their project unless they declare an independent root.
        val presentationLock = directory.resolve(WorkspaceWatchedInputs.PRESENTATION_LOCK)
        val presentationRoot = independent || Files.isRegularFile(presentationLock, NOFOLLOW_LINKS)
        return (independent && sargaGradleProject(directory)) || (presentationRoot && presentation(directory))
    }

    fun presentation(directory: Path): Boolean =
        listOf("src/main/storyboards/library.yaml", WorkspaceWatchedInputs.PRESENTATION_LOCK)
            .any { Files.isRegularFile(directory.resolve(it), NOFOLLOW_LINKS) }

    fun presentationRoot(path: Path): Path? = WorkspaceWatchedInputs.presentationRoot(path)

    fun watches(path: Path): Boolean = WorkspaceWatchedInputs.accepts(path)

    fun changesGradle(path: Path): Boolean = WorkspaceWatchedInputs.changesGradle(path)

    fun contained(
        folder: Path,
        path: Path,
        discovery: Boolean = false,
    ): Boolean {
        if (!path.startsWith(folder)) return false
        val relative = folder.relativize(path)
        val directories =
            if (relative.endsWith(WorkspaceWatchedInputs.TOOL_RUN_GRAPH)) {
                relative.parent?.parent?.parent ?: Path.of("")
            } else {
                relative
            }
        return directories.none { ignored(it.toString()) || (discovery && it.toString() in discoveryBoundaries) }
    }

    private val discoveryBoundaries = setOf("src", "ide-fixtures")

    private fun hasGradleSettings(directory: Path): Boolean =
        listOf(
            "settings.gradle.kts",
            "settings.gradle",
        ).any { Files.isRegularFile(directory.resolve(it), NOFOLLOW_LINKS) }

    private fun sargaGradleProject(directory: Path): Boolean =
        hasDialectSetting(directory) ||
            listOf("build.gradle.kts", "build.gradle").any { name ->
                val file = directory.resolve(name)
                Files.isRegularFile(file, NOFOLLOW_LINKS) &&
                    runCatching {
                        Files.lines(file).use { lines ->
                            lines.anyMatch { line -> sargaPlugin.containsMatchIn(line.substringBefore("//")) }
                        }
                    }.getOrDefault(false)
            }

    private val sargaPlugin = Regex("""^\s*(?:plugins\s*\{\s*)?id\s*\(?\s*["']aurora\.dreamiverse\.sarga["']""")

    private fun hasDialectSetting(directory: Path): Boolean {
        val file = directory.resolve("gradle.properties")
        if (!Files.isRegularFile(file, NOFOLLOW_LINKS)) return false
        return runCatching {
            val settings = Properties()
            Files.newInputStream(file, NOFOLLOW_LINKS).use(settings::load)
            settings.containsKey("sarga.dialect")
        }.getOrDefault(false)
    }

    private fun ignored(name: String): Boolean = name.startsWith(".") || name == "build" || name == "node_modules"
}
