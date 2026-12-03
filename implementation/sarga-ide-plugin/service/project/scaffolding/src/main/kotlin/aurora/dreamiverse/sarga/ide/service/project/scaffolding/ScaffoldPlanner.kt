package aurora.dreamiverse.sarga.ide.service.project.scaffolding

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Bytes
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.FileChange
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldPlan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StarterFile
import java.nio.file.Files
import java.nio.file.Path

internal class ScaffoldPlanner {
    fun prepare(request: ScaffoldRequest, layout: ScaffoldLayout, starter: List<StarterFile>): ScaffoldPlan {
        val native = starter.associateBy(StarterFile::relativePath)
        val nativeBuild = native.getValue("build.gradle.kts").text()
        val pluginMatch =
            requireNotNull(pluginDeclaration.find(nativeBuild)) {
                "The SDK starter has no supported Sarga Gradle plugin block."
            }
        val pluginBlock =
            pluginMatch.value
                .lineSequence()
                .filterNot { it.trim() == "alias(libs.plugins.sargaDocs)" }
                .joinToString("\n")
        val starterBuild = nativeBuild.replaceRange(pluginMatch.range, pluginBlock)
        val destination = layout.destination
        val files = starterChanges(request, layout, starter)
        val modulePaths = initialModules(request.modules, destination, layout.module)
        val build = when {
            !layout.sample -> "$pluginBlock\n"
            layout.module.isEmpty() -> starterBuild
            else -> starterBuild.replace("GradleBuildTargetRef(\":\", ", "GradleBuildTargetRef(\"${layout.module}\", ")
        }
        files[destination.resolve("build.gradle.kts")] = addition(destination.resolve("build.gradle.kts"), build)
        for (module in modulePaths.values) {
            val path = module.resolve("build.gradle.kts")
            files[path] = addition(path, "$pluginBlock\n")
        }

        if (layout.settings == null) {
            val settingsFile = destination.resolve("settings.gradle.kts")
            val settings = native.getValue("settings.gradle.kts").text()
                .replace(Regex("""(?m)^rootProject\.name\s*=.*$"""), "rootProject.name = \"${request.name}\"")
            files[settingsFile] = addition(settingsFile, registered(settings, destination, modulePaths))
            val properties = native["gradle.properties"]?.text().orEmpty().trimEnd()
            val path = destination.resolve("gradle.properties")
            files[path] = addition(path, "$properties\nsarga.dialect=${request.dialect.id}\n")
        } else {
            val settings = layout.settings
            val registrations = linkedMapOf(layout.module to destination) + modulePaths
            val before = ScaffoldValidator.hash(settings)
            val text = Files.readString(settings)
            require(ScaffoldValidator.hash(settings) == before) { "Gradle settings changed during preview." }
            files[settings] = FileChange(settings.toUri(), before, bytes(registered(text, layout.root, registrations)), Files.isExecutable(settings))
        }

        val draft = ScaffoldPlan(request.workspace, destination.toUri(), "", files.values.sortedBy { it.path }, emptyList())
        return draft.copy(fingerprint = ScaffoldValidator.fingerprint(draft))
    }

    private fun starterChanges(
        request: ScaffoldRequest,
        layout: ScaffoldLayout,
        starter: List<StarterFile>,
    ): MutableMap<Path, FileChange> {
        val files = linkedMapOf<Path, FileChange>()
        val destination = layout.destination
        val selected = if (layout.module.isEmpty()) {
            starter.filter { file ->
                (request.wrapper || !isWrapper(file.relativePath)) &&
                    (layout.sample || !file.relativePath.startsWith("src/"))
            }
        } else {
            val catalogue = layout.root.resolve("gradle/libs.versions.toml")
            require(Files.isRegularFile(catalogue, java.nio.file.LinkOption.NOFOLLOW_LINKS) && Regex("""(?m)^\s*sarga\s*=.*id\s*=\s*"aurora\.dreamiverse\.sarga" """.trimEnd())
                .containsMatchIn(Files.readString(catalogue))) {
                "Module creation needs the project's Sarga plugin catalogue alias."
            }
            starter.filter { layout.sample && it.relativePath.startsWith("src/") }
        }
        for (file in selected) {
            val path = destination.resolve(file.relativePath).normalize()
            require(path != destination && path.startsWith(destination)) { "The SDK starter contains an invalid relative path." }
            val content =
                if (file.relativePath == "gradle/libs.versions.toml") {
                    val catalogue = file.text().lineSequence().filterNot(legacyDocsAlias::matches)
                    bytes(catalogue.joinToString("\n"))
                } else {
                    file.content
                }
            files[path] = FileChange(path.toUri(), null, content, file.executable)
        }
        return files
    }

    private fun initialModules(paths: List<String>, root: Path, parent: String): Map<String, Path> {
        val result = linkedMapOf<String, Path>()
        for (path in paths) {
            var id = parent
            var directory = root
            for (segment in path.split(':')) {
                id += ":$segment"
                directory = directory.resolve(segment)
                result[id] = directory
            }
        }
        return result
    }

    private fun registered(settings: String, root: Path, modules: Map<String, Path>): String {
        if (modules.isEmpty()) return settings
        val newline = if ("\r\n" in settings) "\r\n" else "\n"
        return buildString {
            append(settings)
            if (!settings.endsWith(newline)) append(newline)
            append(newline)
            for ((id, directory) in modules) {
                require("\"$id\"" !in settings && "'$id'" !in settings) { "Gradle already references module $id." }
                append("include(\"$id\")", newline)
                val relative = root.relativize(directory).joinToString("/")
                if (relative != id.trimStart(':').replace(':', '/')) {
                    val escaped = relative.replace("\\", "\\\\").replace("\"", "\\\"").replace("$", "\\$")
                    append("project(\"$id\").projectDir = file(\"$escaped\")", newline)
                }
            }
        }
    }

    private fun isWrapper(relative: String): Boolean =
        relative == "gradlew" || relative == "gradlew.bat" || relative.startsWith("gradle/wrapper/")

    private fun addition(path: Path, text: String): FileChange = FileChange(path.toUri(), null, bytes(text))

    private fun bytes(text: String): Bytes = Bytes(text.toByteArray(Charsets.UTF_8))

    private fun StarterFile.text(): String = content.toByteArray().toString(Charsets.UTF_8)

    private val legacyDocsAlias = Regex("""\s*sargaDocs\s*=\s*\{.*id\s*=\s*"aurora\.dreamiverse\.sarga\.docs".*}\s*""")
    private val pluginDeclaration = Regex("""(?ms)^plugins\s*\{.*?^}""")
}
