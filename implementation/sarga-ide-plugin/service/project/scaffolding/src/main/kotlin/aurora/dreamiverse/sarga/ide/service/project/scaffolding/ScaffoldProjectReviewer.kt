package aurora.dreamiverse.sarga.ide.service.project.scaffolding

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.FileChange
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldModuleReview
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldProjectReview
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldProjectSelection
import java.net.URI
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat

internal val scaffoldWrapperFiles =
    setOf(
        "gradlew",
        "gradlew.bat",
        "gradle/wrapper/gradle-wrapper.jar",
        "gradle/wrapper/gradle-wrapper.properties",
    )

internal class ScaffoldProjectReviewer(
    private val catalogue: ScaffoldCatalogue,
) {
    fun review(selection: ScaffoldProjectSelection): ScaffoldProjectReview = prepare(selection).review

    fun prepare(selection: ScaffoldProjectSelection): LocalScaffoldPlan {
        require(selection.catalogueRevision == catalogue.projectTypes().revision) {
            "The starter catalogue changed. Open the project form again."
        }
        val layout = catalogue.resolve(selection.typeId, selection.layoutId)
        require(selection.dialect in layout.dialects) { "Choose a syntax supported by the selected layout." }
        val profile = selection.profileId
        val validProfile = if (layout.profiles.isEmpty()) profile == null else layout.profiles.any { it.id == profile }
        require(validProfile) { "Choose a profile from the selected layout." }
        val fields =
            layout.folderFields
                .filter { it.dialects.isEmpty() || selection.dialect in it.dialects }
                .mapTo(linkedSetOf()) { it.id }
        require(selection.folderNames.keys == fields) { "Provide the folder names required by the selected layout." }
        val folders = selection.folderNames.mapValues { scaffoldFolder(it.value) }.toSortedMap()
        val inputs = selection.copy(folderNames = folders)
        val destination = destination(inputs.location, inputs.projectName)
        val paths = ScaffoldProjectPaths(inputs, layout)
        val directories = paths.directories.toList().sorted()
        val changes = ScaffoldProjectFiles(catalogue, layout, inputs).render(paths, destination)
        val files = paths.files.keys.sorted()
        val registrations = paths.registrations.sortedBy(ScaffoldModuleReview::id)
        val revision =
            reviewRevision(
                inputs.copy(location = destination.parent.toUri()).toString(),
                destination.toUri().toString(),
                listOf(directories, files, registrations).toString(),
                changes.joinToString("\n") { "${it.path}:${it.executable}:${scaffoldDigest(it.after.toByteArray())}" },
            )
        val review = ScaffoldProjectReview(inputs, destination.toUri(), directories, files, registrations, revision)
        return LocalScaffoldPlan(review, changes)
    }

    private fun destination(
        location: URI,
        name: String,
    ): Path {
        require(location.scheme == "file" && location.authority.isNullOrEmpty()) { "Choose a local parent folder." }
        val root = Path.of(location).toRealPath()
        require(Files.isDirectory(root)) { "Choose an existing parent folder." }
        require(name.isNotBlank() && name == name.trim() && !name.startsWith('.') && !name.endsWith('.')) {
            "Enter a project name without surrounding spaces or dots."
        }
        require(
            name.none {
                it in "/\\:*?\"<>|" || it.isISOControl()
            },
        ) { "The project name contains an invalid path character." }
        val path = root.resolve(name)
        require(Files.notExists(path, NOFOLLOW_LINKS)) { "A file or folder already exists at $path." }
        return path
    }
}

internal class ScaffoldProjectPaths(
    selection: ScaffoldProjectSelection,
    layout: ScaffoldLayoutDefinition,
) {
    private val syntax = selection.dialect
    private val folderNames = selection.folderNames
    private val byLayout = layout.moduleLayouts.associateBy(ScaffoldModuleDefinition::id)
    private val placements = layout.modulesFor(syntax)
    val modulePaths = placements.associate { it.id to resolveScaffoldPath(it.path, folderNames) }
    val sourceRoots: Map<String, String>
    val registrations: List<ScaffoldModuleReview>
    val directories: Set<String>
    val files: Map<String, String?>

    init {
        require(
            modulePaths.values.distinct().size == placements.size,
        ) { "Two modules use the same destination folder." }
        val selectedDirectories =
            buildSet {
                layout.directories.mapTo(this) { resolveScaffoldPath(it, folderNames) }
                for (module in placements) {
                    val definition = byLayout.getValue(module.layout)
                    val path = modulePaths.getValue(module.id)
                    add(path)
                    roots(definition).mapTo(this) { "$path/${resolveScaffoldPath(it, folderNames)}" }
                }
            }
        sourceRoots =
            placements
                .mapNotNull { module ->
                    byLayout.getValue(module.layout).sourceRoot?.let { gradleId(modulePaths.getValue(module.id)) to it }
                }.toMap()
        files =
            buildMap {
                for (path in scaffoldWrapperFiles) put(path, null)
                for (path in listOf(
                    "build.gradle.kts",
                    "sarga.project.json",
                    "sarga.ide.yaml",
                    "gradle/libs.versions.toml",
                )) {
                    put(path, null)
                }
                addTemplates("", layout.files)
                for (module in placements) {
                    val definition = byLayout.getValue(module.layout)
                    val path = modulePaths.getValue(module.id)
                    if (definition.registerGradleModule) requireUnique("$path/build.gradle.kts", null)
                    addTemplates("$path/", definition.files)
                    definition.sourceRoot?.let { root ->
                        if (definition.registerGradleModule) {
                            val stem = if (definition.targetKind == "test") "StarterCheck" else "StarterModel"
                            val packageName = starterPackage(module.id)
                            requireUnique(
                                "$path/$root/${packageName.replace('.', '/')}/$stem.sarga",
                                "templates/$stem-$syntax.sarga.template",
                            )
                        }
                    }
                }
            }
        val requiredParents =
            (files.keys + selectedDirectories).flatMap {
                it.split('/').dropLast(1).runningReduce { path, next -> "$path/$next" }
            }
        directories = selectedDirectories + requiredParents
        require(directories.none(files::containsKey)) { "A planned folder and file share the same destination." }
        registrations =
            placements.filter { byLayout.getValue(it.layout).registerGradleModule }.map { module ->
                val path = modulePaths.getValue(module.id)
                val id = gradleId(path)
                val kind = byLayout.getValue(module.layout).targetKind
                ScaffoldModuleReview(
                    id,
                    path,
                    kind?.let { "$id:main" },
                    kind,
                    module.dependsOn.map { gradleId(modulePaths.getValue(it)) },
                )
            }
    }

    private fun roots(definition: ScaffoldModuleDefinition) =
        listOfNotNull(
            definition.sourceRoot,
            definition.resourcesRoot,
            definition.measurementRoot,
            definition.storyboardsRoot,
            definition.pipelinesRoot,
            definition.engineRoot,
        )

    private fun MutableMap<String, String?>.addTemplates(
        prefix: String,
        placements: List<ScaffoldFilePlacement>,
    ) {
        for (file in placements.filter { it.dialect == null || it.dialect == syntax }) {
            requireUnique(prefix + resolveScaffoldPath(file.path, folderNames), file.template)
        }
    }

    private fun MutableMap<String, String?>.requireUnique(
        path: String,
        resource: String?,
    ) {
        require(path !in this) { "More than one scaffold file uses '$path'." }
        put(path, resource)
    }

    private fun gradleId(path: String) = ":" + path.replace('/', ':')
}

internal fun reviewRevision(vararg fields: String): String {
    val digest = MessageDigest.getInstance("SHA-256")
    for (field in fields) {
        digest.update(field.encodeToByteArray())
        digest.update(0.toByte())
    }
    return HexFormat.of().formatHex(digest.digest())
}
