package aurora.dreamiverse.sarga.ide.service.project.scaffolding

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Bytes
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.FileChange
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.FileHash
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldModuleFile
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldModulePlan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldModuleReview
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldModuleSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldPlan
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path

internal data class LocalModulePlan(
    val review: ScaffoldModulePlan,
    val changes: List<FileChange>,
)

internal class ScaffoldModulePlanner(
    private val catalogue: ScaffoldCatalogue,
) {
    fun prepare(
        project: ProjectSnapshot,
        selection: ScaffoldModuleSelection,
    ): LocalModulePlan {
        val inputs = ScaffoldModuleChoices(catalogue).inspect(project)
        require(
            selection.workspace == inputs.context.workspace &&
                selection.catalogueRevision == inputs.context.catalogueRevision &&
                selection.declarationRevision == inputs.context.declarationRevision,
        ) { "Project declarations or starter layouts changed. Open New Module again." }
        require(selection.parent in inputs.context.parents) { "Select a current declared parent module." }
        val layout =
            requireNotNull(inputs.definitions[selection.layoutId]) { "Choose a module starter from this project." }
        val name = scaffoldFolder(selection.name)
        val parent = selection.parent.id.trimEnd(':')
        val id = "$parent:$name"
        require(inputs.context.parents.none { it.id == id }) { "Gradle module '$id' already exists." }
        val destination = Path.of(selection.parent.directory).resolve(name)
        require(Files.notExists(destination, NOFOLLOW_LINKS)) { "A file or folder already exists at $destination." }
        val directory = inputs.root.relativize(destination).joinToString("/")
        val module =
            ScaffoldModuleReview(id, directory, layout.targetKind?.let { "$id:main" }, layout.targetKind, emptyList())
        val target =
            layout.sourceRoot?.let {
                StarterTarget(module, it, starterPackage(name), project.dialect.id)
            }
        val files = authoredFiles(inputs, layout, name, target)
        val directories = directories(layout, files.keys, directory)
        val changes =
            files.map { (path, content) ->
                FileChange(destination.resolve(path).toUri(), null, Bytes(content.encodeToByteArray()))
            } + ScaffoldModuleRegistrations(inputs).changes(module, target, project.targets.isNotEmpty())
        val patch = ScaffoldPlan(project.workspace, destination.toUri(), "", changes, emptyList())
        val revision =
            reviewRevision(
                selection.toString(),
                directories.toString(),
                module.toString(),
                ScaffoldValidator.fingerprint(patch),
            )
        val review =
            ScaffoldModulePlan(
                selection,
                module,
                destination.toUri(),
                directories,
                changes.map { file(inputs.root, it) },
                revision,
            )
        return LocalModulePlan(review, changes)
    }

    private fun authoredFiles(
        inputs: ScaffoldModuleProject,
        layout: ScaffoldModuleDefinition,
        name: String,
        target: StarterTarget?,
    ): Map<String, String> =
        buildMap {
            val dialect = inputs.context.dialect.id
            val ownerName = name.lowercase()
            val projectName = inputs.root.fileName.toString()
            put("build.gradle.kts", target?.let(::moduleGradle) ?: "plugins { base }\n")
            for (file in layout.files.filter { it.dialect == null || it.dialect == dialect }) {
                val content = renderScaffoldTemplate(catalogue, file.template, ownerName, name, dialect, projectName)
                val path = resolveScaffoldPath(file.path, emptyMap())
                require(put(path, content) == null) { "The module layout provides duplicate files at '$path'." }
            }
            if (target != null) {
                val nameStem = if (target.isTest) "StarterCheck" else "StarterModel"
                val path = "${target.sourceRoot}/${target.packageName.replace('.', '/')}/$nameStem.sarga"
                val template = "templates/$nameStem-$dialect.sarga.template"
                val content = renderScaffoldTemplate(catalogue, template, name, name, dialect, projectName)
                require(put(path, content) == null) { "The starter owns more than one source file at '$path'." }
            }
        }

    private fun directories(
        layout: ScaffoldModuleDefinition,
        files: Set<String>,
        module: String,
    ): List<String> {
        val roots =
            listOfNotNull(
                layout.sourceRoot,
                layout.resourcesRoot,
                layout.measurementRoot,
                layout.storyboardsRoot,
                layout.pipelinesRoot,
                layout.engineRoot,
            )
        val parents =
            (files + roots).flatMap { path ->
                path.split('/').dropLast(1).runningReduce { path, next -> "$path/$next" }
            }
        val childDirectories = (roots + parents).toSet()
        require(childDirectories.none(files::contains)) { "A module folder shares its path with a planned file." }
        return listOf(module) + childDirectories.sorted().map { "$module/$it" }
    }

    private fun file(
        root: Path,
        change: FileChange,
    ) = ScaffoldModuleFile(
        root.relativize(Path.of(change.path)).joinToString("/"),
        change.before,
        FileHash("sha256", scaffoldDigest(change.after.toByteArray())),
    )
}
