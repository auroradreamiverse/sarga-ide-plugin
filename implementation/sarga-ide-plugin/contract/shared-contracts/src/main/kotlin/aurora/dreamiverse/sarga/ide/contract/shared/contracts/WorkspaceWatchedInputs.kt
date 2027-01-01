package aurora.dreamiverse.sarga.ide.contract.shared.contracts

import java.nio.file.Path

/** The same input filters are used for LSP watcher registration and native editor forwarding. */
object WorkspaceWatchedInputs {
    /** Relative path of the project's Presentation release pin. */
    const val PRESENTATION_LOCK = "gradle/presentation.lock.json"

    /** Relative path where Gradle publishes the effective Run settings. */
    const val TOOL_RUN_GRAPH = "build/sarga/run-graph.json"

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
    private val boards =
        setOf("library.yaml", "library.json", "storyboard.yaml", "storyboard.yml", "source-context.yaml")

    /** Glob patterns for standard LSP watched-file registration. */
    val patterns: List<String> =
        (declarations + gradleInputs).map { "**/$it" } +
            boards.map { "**/storyboards/**/$it" } +
            listOf(
                "**/*.versions.toml",
                "**/dependency-locks/*.lockfile",
                "**/$PRESENTATION_LOCK",
                "**/$TOOL_RUN_GRAPH",
                "**/pipeline/**/*.{sarga,yaml,yml}",
                "**/pipelines/**/*.{sarga,yaml,yml}",
                "**/*.pipeline.{yaml,yml}",
                "**/src/test/sarga/**/*.sarga",
                "**/src/main/resources/**/*",
            )

    /** Whether a native file event may affect the project or its inventory. */
    fun accepts(path: Path): Boolean = updatesProject(path) || sections(path).isNotEmpty()

    /** Whether the input can change project discovery, its effective settings or graph. */
    fun updatesProject(path: Path): Boolean =
        path.fileName.toString() in declarations || changesGradle(path) ||
            path.endsWith(TOOL_RUN_GRAPH) || presentationRoot(path) != null

    /** Finds the owning directory of a standalone catalogue or release pin. */
    fun presentationRoot(path: Path): Path? =
        when {
            path.endsWith(PRESENTATION_LOCK) -> {
                path.parent?.parent
            }

            path.endsWith("src/main/storyboards/library.yaml") -> {
                path.parent
                    ?.parent
                    ?.parent
                    ?.parent
            }

            else -> {
                null
            }
        }

    /** Whether the input can change Gradle preparation for the owning project. */
    fun changesGradle(path: Path): Boolean {
        val name = path.fileName.toString()
        return name in gradleInputs || name.endsWith(".versions.toml") ||
            (path.parent?.fileName?.toString() == "dependency-locks" && name.endsWith(".lockfile"))
    }

    /** Maps an authored input to its affected inventory sections. */
    fun sections(path: Path): Set<WorkspaceInventorySection> {
        val name = path.fileName.toString()
        val folders = path.map(Path::toString).dropLast(1).joinToString("/", prefix = "/", postfix = "/")
        return buildSet {
            if (name == "sarga.run.json" || isPipeline(name, folders)) add(WorkspaceInventorySection.PIPELINES)
            if (name == "sarga.run.json" || "/src/test/sarga/" in folders) add(WorkspaceInventorySection.TESTS)
            if ((name in boards && "/storyboards/" in folders) || path.endsWith(PRESENTATION_LOCK)) {
                add(WorkspaceInventorySection.STORYBOARDS)
            }
            if ("/src/main/resources/" in folders) add(WorkspaceInventorySection.ASSETS)
        }
    }

    private fun isPipeline(
        name: String,
        folders: String,
    ): Boolean =
        name.endsWith(".pipeline.yaml") || name.endsWith(".pipeline.yml") ||
            (
                listOf("/pipeline/", "/pipelines/").any(folders::contains) &&
                    name.substringAfterLast('.') in setOf("sarga", "yaml", "yml")
            )
}
