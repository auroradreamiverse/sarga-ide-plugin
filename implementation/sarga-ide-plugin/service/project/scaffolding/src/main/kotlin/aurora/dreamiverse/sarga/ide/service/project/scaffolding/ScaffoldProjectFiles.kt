package aurora.dreamiverse.sarga.ide.service.project.scaffolding

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Bytes
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.FileChange
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldModuleReview
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldProjectReview
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldProjectSelection
import com.fasterxml.jackson.databind.ObjectMapper
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat

internal data class LocalScaffoldPlan(
    val review: ScaffoldProjectReview,
    val changes: List<FileChange>,
)

internal class ScaffoldProjectFiles(
    private val catalogue: ScaffoldCatalogue,
    private val layout: ScaffoldLayoutDefinition,
    private val selection: ScaffoldProjectSelection,
) {
    fun render(
        paths: ScaffoldProjectPaths,
        destination: Path,
    ): List<FileChange> {
        val modules = paths.registrations.associateBy { it.directory }
        val targets =
            paths.registrations
                .mapNotNull { module ->
                    paths.sourceRoots[module.id]?.let { root -> target(module, root) }
                }.associateBy { it.module.id }
        val wrapper = verifiedWrapper()
        val root = rootFiles(paths.registrations, targets.values.toList())
        return paths.files.toSortedMap().map { (path, template) ->
            val owner =
                paths.modulePaths.entries
                    .filter {
                        path.startsWith(
                            "${it.value}/",
                        )
                    }.maxByOrNull { it.value.length }
            val content =
                when {
                    path in wrapper -> {
                        wrapper.getValue(path)
                    }

                    path in root -> {
                        root.getValue(path).encodeToByteArray()
                    }

                    template != null -> {
                        renderTemplate(
                            template,
                            owner?.key,
                            owner?.value?.substringAfterLast('/'),
                        ).encodeToByteArray()
                    }

                    else -> {
                        moduleGradle(
                            targets[modules.getValue(path.removeSuffix("/build.gradle.kts")).id],
                        ).encodeToByteArray()
                    }
                }
            FileChange(destination.resolve(path).toUri(), null, Bytes(content), executable = path == "gradlew")
        }
    }

    private fun verifiedWrapper(): Map<String, ByteArray> {
        val resources = scaffoldWrapperFiles.associateWith { catalogue.resource("wrapper/$it") }
        val jarPath = "gradle/wrapper/gradle-wrapper.jar"
        val expected = catalogue.resource("wrapper/$jarPath.sha256").decodeToString().substringBefore(' ')
        require(scaffoldDigest(resources.getValue(jarPath)) == expected) {
            "The packaged Gradle wrapper JAR failed its checksum."
        }
        val properties = resources.getValue("gradle/wrapper/gradle-wrapper.properties").decodeToString()
        require(Regex("(?m)^distributionSha256Sum=[0-9a-f]{64}$").containsMatchIn(properties)) {
            "The packaged Gradle wrapper has no distribution checksum."
        }
        return resources
    }

    private fun rootFiles(
        registrations: List<ScaffoldModuleReview>,
        targets: List<StarterTarget>,
    ): Map<String, String> {
        val json = ObjectMapper().writerWithDefaultPrettyPrinter()
        val declarations =
            mapOf(
                "schemaVersion" to 1,
                "dialect" to selection.dialect,
                "projects" to (
                    listOf(mapOf("projectPath" to ":", "directory" to "")) +
                        registrations.map {
                            mapOf("projectPath" to it.id, "directory" to it.directory)
                        }
                ),
                "targets" to targets.map(::targetDeclaration),
            )
        return buildMap {
            put("sarga.project.json", json.writeValueAsString(declarations) + "\n")
            put(
                "sarga.ide.yaml",
                buildString {
                    appendLine("schemaVersion: 1")
                    appendLine("projectType: ${selection.typeId}")
                    appendLine("layout: ${layout.id}")
                    appendLine("layoutRevision: ${layout.revision}")
                    selection.profileId?.let { appendLine("profile: $it") }
                },
            )
            put("build.gradle.kts", pluginBlock(apply = false))
            put("gradle/libs.versions.toml", VERSION_CATALOGUE)
            put(
                "settings.gradle.kts",
                buildString {
                    val template = layout.files.single { it.path == "settings.gradle.kts" }.template
                    append(renderTemplate(template))
                    for (module in registrations) appendLine("include(${quoted(module.id)})")
                },
            )
        }
    }

    private fun renderTemplate(
        template: String,
        ownerId: String? = null,
        ownerName: String? = null,
    ): String =
        renderScaffoldTemplate(
            catalogue,
            template,
            ownerId,
            ownerName,
            selection.dialect,
            selection.projectName,
        )

    private fun target(
        module: ScaffoldModuleReview,
        root: String,
    ): StarterTarget {
        val placement =
            layout.modulesFor(selection.dialect).single {
                resolveScaffoldPath(it.path, selection.folderNames) == module.directory
            }
        return StarterTarget(module, root, starterPackage(placement.id), selection.dialect)
    }
}

internal data class StarterTarget(
    val module: ScaffoldModuleReview,
    val sourceRoot: String,
    val packageName: String,
    val dialect: String,
) {
    val isTest: Boolean get() = module.targetKind == "test"
    val namespace: String get() =
        if (isTest &&
            dialect == "kotlin"
        ) {
            "StarterCheckKt"
        } else if (isTest) {
            "StarterCheck"
        } else {
            "StarterModel"
        }
    val qualifiedName: String get() = "$packageName.$namespace"
    val coordinate: String get() = module.id.drop(1).replace(':', '-') + "-$dialect"
}

internal fun targetDeclaration(target: StarterTarget): Map<String, Any?> =
    buildMap {
        put("id", target.module.targetId)
        put("kind", target.module.targetKind?.uppercase())
        put(
            "sourceRoots",
            listOf(
                mapOf(
                    "id" to "main",
                    "sargaRoot" to target.sourceRoot,
                    "kotlinRoot" to "src/main/kotlin",
                    "dialect" to target.dialect,
                ),
            ),
        )
        val dependencies = target.module.dependencies.map { mapOf("projectPath" to it, "localId" to "main") }
        if (target.isTest) {
            put("testMainClass", target.qualifiedName)
            put("validationTargets", dependencies)
        } else {
            put("providerClass", target.qualifiedName)
            put(
                "libraryCoordinate",
                mapOf(
                    "group" to "sargaproject",
                    "module" to target.coordinate,
                    "version" to "1.0.0",
                ),
            )
            put("implementationLibraries", dependencies.map { mapOf("kind" to "projectComponent", "target" to it) })
        }
    }

internal fun moduleGradle(target: StarterTarget?): String {
    if (target == null) return pluginBlock()
    return buildString {
        val dsl = "aurora.dreamiverse.sarga.gradle.plugin.dsl"
        appendLine("import $dsl.GradleSourceDialect")
        appendLine("import $dsl.TargetKind")
        if (target.isTest) {
            appendLine("import $dsl.GradleBuildTargetRef")
        } else {
            appendLine("import $dsl.GradleModuleCoordinate")
            if (target.module.dependencies.isNotEmpty()) appendLine("import $dsl.GradleLibraries")
        }
        appendLine()
        append(pluginBlock())
        appendLine()
        appendLine("sarga {")
        appendLine("    targets.register(\"main\") {")
        appendLine("        kind.set(TargetKind.${target.module.targetKind?.uppercase()})")
        appendLine(
            "        sourceRoots.pair(\"main\", ${quoted(
                target.sourceRoot,
            )}, \"src/main/kotlin\", GradleSourceDialect.${target.dialect.uppercase()})",
        )
        if (target.isTest) {
            appendLine("        testMainClass.set(${quoted(target.qualifiedName)})")
            val refs = target.module.dependencies.joinToString { "GradleBuildTargetRef(${quoted(it)}, \"main\")" }
            appendLine("        validationTargets.set(listOf($refs))")
        } else {
            appendLine("        providerClass.set(${quoted(target.qualifiedName)})")
            appendLine(
                "        libraryCoordinate.set(GradleModuleCoordinate(\"sargaproject\", ${quoted(
                    target.coordinate,
                )}, \"1.0.0\"))",
            )
            for (dependency in target.module.dependencies) {
                appendLine(
                    "        implementationLibraries.add(GradleLibraries.project(${quoted(dependency)}, \"main\"))",
                )
            }
        }
        appendLine("    }")
        appendLine("}")
    }
}

private fun pluginBlock(apply: Boolean = true): String =
    "plugins {\n    alias(libs.plugins.sarga)" + (if (apply) "" else " apply false") + "\n}\n"

internal fun starterPackage(ownerId: String) = "sargaproject.m_" + ownerId.replace('-', '_')

private fun escapeGradle(value: String) = value.replace("\\", "\\\\").replace("\"", "\\\"").replace("$", "\\$")

internal fun quoted(value: String) = "\"${escapeGradle(value)}\""

internal fun scaffoldDigest(bytes: ByteArray): String =
    HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))

internal fun renderScaffoldTemplate(
    catalogue: ScaffoldCatalogue,
    template: String,
    ownerId: String?,
    ownerName: String?,
    dialect: String,
    projectName: String,
): String {
    val fields =
        mapOf(
            "projectName" to escapeGradle(projectName),
            "dialect" to dialect,
            "package" to ownerId?.let(::starterPackage),
            "moduleName" to ownerName,
            "ownerId" to ownerId,
            "ownerName" to ownerName,
        )
    return TEMPLATE_FIELD.replace(catalogue.resource(template).decodeToString()) { match ->
        checkNotNull(fields[match.groupValues[1]]) { "Unresolved scaffold template field ${match.value} in $template." }
    }
}

private val TEMPLATE_FIELD = Regex("""\{\{([a-zA-Z]+)}}""")
private val VERSION_CATALOGUE =
    """
    [versions]
    sarga = "0.1.0-SNAPSHOT"

    [plugins]
    sarga = { id = "aurora.dreamiverse.sarga", version.ref = "sarga" }
    """.trimIndent() + "\n"
