package aurora.dreamiverse.sarga.ide.adapter.languageserver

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
    private const val PRESENTATION_LOCK = "gradle/presentation.lock.json"
    private val declarations = setOf("sarga.project.json", "sarga.build.json", "sarga.run.json")
    private val gradleInputs =
        setOf(
            "gradle.properties",
            "build.gradle",
            "build.gradle.kts",
            "settings.gradle",
            "settings.gradle.kts",
            "gradle-wrapper.properties",
            "gradle.lockfile",
        )

    val watchPatterns: List<String> =
        (declarations + gradleInputs).map { "**/$it" } + listOf(
            "**/*.versions.toml", "**/dependency-locks/*.lockfile",
            "**/gradle/presentation.lock.json", "**/src/main/storyboards/library.yaml",
        )

    fun projects(folder: Path): List<Path> {
        val candidates = mutableListOf<Path>()
        Files.walkFileTree(
            folder,
            object : SimpleFileVisitor<Path>() {
                override fun preVisitDirectory(
                    dir: Path,
                    attrs: BasicFileAttributes,
                ): FileVisitResult {
                    if (dir != folder && ignored(dir.fileName.toString())) return FileVisitResult.SKIP_SUBTREE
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
        val presentationRoot = independent || Files.isRegularFile(directory.resolve(PRESENTATION_LOCK), NOFOLLOW_LINKS)
        return (independent && sargaGradleProject(directory)) || (presentationRoot && presentation(directory))
    }

    fun presentation(directory: Path): Boolean =
        listOf("src/main/storyboards/library.yaml", PRESENTATION_LOCK)
            .any { Files.isRegularFile(directory.resolve(it), NOFOLLOW_LINKS) }

    fun presentationRoot(path: Path): Path? = when {
        path.endsWith(PRESENTATION_LOCK) -> path.parent?.parent
        path.endsWith("src/main/storyboards/library.yaml") -> path.parent?.parent?.parent?.parent
        else -> null
    }

    fun watches(path: Path): Boolean = presentationRoot(path) != null || path.fileName.toString() in declarations || changesGradle(path)

    fun changesGradle(path: Path): Boolean {
        val name = path.fileName.toString()
        return name in gradleInputs || name.endsWith(".versions.toml") ||
            (path.parent?.fileName?.toString() == "dependency-locks" && name.endsWith(".lockfile"))
    }

    fun contained(
        folder: Path,
        path: Path,
    ): Boolean = path.startsWith(folder) && folder.relativize(path).none { ignored(it.toString()) }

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
