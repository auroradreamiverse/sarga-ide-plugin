package aurora.dreamiverse.sarga.ide.adapter.intellij

import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import java.nio.file.Path
import javax.swing.Icon

/** Publishes direct file and folder actions in the native project and editor popups. */
internal class IntellijFileActions : DefaultActionGroup() {
    override fun getActionUpdateThread() = ActionUpdateThread.BGT

    override fun getChildren(event: AnActionEvent?): Array<AnAction> =
        event?.let(::selectedItem)?.let { selection ->
            val actions = if (selection.file.isDirectory) folderActions(selection) else fileActions(selection)
            actions.toTypedArray()
        } ?: AnAction.EMPTY_ARRAY

    private fun selectedItem(event: AnActionEvent): FileActionSelection? {
        val project = event.project
        val file = event.getData(CommonDataKeys.VIRTUAL_FILE)
        val path = file?.localPathOrNull()
        val anchor = IntellijActionAnchor.capture(event)
        return if (project != null && anchor != null) {
            file?.let { selected -> path?.let { FileActionSelection(project, selected, it, anchor) } }
        } else {
            null
        }
    }

    private fun folderActions(selection: FileActionSelection): List<AnAction> {
        val (ide, file, path) = selection
        val owner = ide.service<IntellijAdapter>().projectFor(file)
        val snapshot = owner?.project
        val root = snapshot?.workspace?.root?.let(Path::of)
        val modulePaths =
            snapshot
                ?.let {
                    it.declaredModules.filterKeys { module -> module != ":" }.values +
                        it.targets
                            .filter { target ->
                                target.ref.module != ":"
                            }.mapNotNull { target -> target.ref.moduleRoot }
                }.orEmpty()
        val isModule = modulePaths.any { Path.of(it) == path }
        val setup =
            when {
                owner?.needsImport == true && path == Path.of(owner.root) -> {
                    listOf(action("Import", AllIcons.General.Add, ImportSargaProject()))
                }

                path == root -> {
                    listOf(selection.context("New Module", AllIcons.General.Add, "project.add-module"))
                }

                isModule -> {
                    listOf(selection.context("New Submodule", AllIcons.General.Add, "project.add-submodule"))
                }

                snapshot == null -> {
                    listOf(selection.context("New Project", AllIcons.General.Add, "project.new"))
                }

                else -> {
                    emptyList()
                }
            }
        return if (path == root || isModule) setup + projectActions(selection) else setup
    }

    private fun projectActions(selection: FileActionSelection) =
        listOf(
            selection.context("Build", AllIcons.Actions.Compile, "build.target"),
            action("Inspect", AllIcons.Actions.Preview, InspectSargaTarget()),
            selection.context("Results", AllIcons.Nodes.Artifact, "results.project"),
        )

    private fun fileActions(selection: FileActionSelection): List<AnAction> {
        val (ide, file, path) = selection
        return when {
            file.name in projectFiles && ide.service<IntellijAdapter>().projectFor(file)?.project != null -> {
                projectActions(selection)
            }

            IntellijStoryboards.supportsSource(file) -> {
                listOf(
                    item(
                        ide,
                        "Open Board",
                        AllIcons.Actions.Preview,
                    ) { ide.service<IntellijStoryboards>().authored(file) },
                )
            }

            pipelineDefinition(file, path) -> {
                definitionActions(ide, file)
            }

            file.extension.equals("sarga", ignoreCase = true) -> {
                sourceActions(selection)
            }

            file.extension?.lowercase() in creativeExtensions -> {
                listOf(
                    item(
                        ide,
                        "Inspect",
                        AllIcons.Actions.Preview,
                    ) { ide.service<IntellijScopedResults>().inspectFile(file) },
                )
            }

            else -> {
                emptyList()
            }
        }
    }

    private fun sourceActions(selection: FileActionSelection) =
        selection.run {
            listOf(
                context(
                    "Run",
                    AllIcons.Actions.Execute,
                    "source.build-run-entry",
                    "game.run",
                    "source.run-declared-operation",
                ),
                context("Debug", AllIcons.Actions.StartDebugger, "source.debug-entry", "game.debug"),
                context("Build", AllIcons.Actions.Compile, "build.owning-target"),
                context("Results", AllIcons.Nodes.Artifact, "results.source"),
            )
        }

    private fun definitionActions(
        ide: Project,
        file: VirtualFile,
    ): List<AnAction> {
        val menu = ide.service<IntellijMenuContext>()
        return listOf(
            item(
                ide,
                "View Definition",
                AllIcons.FileTypes.Diagram,
            ) { menu.definition(file, "pipeline.open-definition") },
            item(ide, "Validate", AllIcons.Actions.Checked) { menu.definition(file, "pipeline.validate") },
        )
    }

    private fun FileActionSelection.context(
        title: String,
        icon: Icon,
        vararg actions: String,
    ) = item(project, title, icon) { project.service<IntellijMenuContext>().invoke(anchor, *actions) }

    private data class FileActionSelection(
        val project: Project,
        val file: VirtualFile,
        val path: Path,
        val anchor: IntellijActionAnchor,
    )

    private fun pipelineDefinition(
        file: VirtualFile,
        path: Path,
    ): Boolean {
        if (!IntellijPipelineDefinitions.supports(file)) return false
        val stem = file.nameWithoutExtension.lowercase()
        return stem == "pipeline" || stem.endsWith(".pipeline") ||
            path.parent?.any { it.toString().equals("pipelines", true) } == true
    }

    private companion object {
        val projectFiles =
            setOf(
                "sarga.project.json",
                "sarga.build.json",
                "sarga.run.json",
                "build.gradle",
                "build.gradle.kts",
                "settings.gradle",
                "settings.gradle.kts",
            )
        val creativeExtensions =
            setOf(
                "blend",
                "fbx",
                "glb",
                "gltf",
                "usd",
                "usda",
                "usdc",
                "obj",
                "stl",
                "uasset",
                "umap",
                "png",
                "jpg",
                "jpeg",
                "webp",
                "exr",
                "tif",
                "tiff",
                "wav",
                "mp3",
                "ogg",
                "mp4",
                "mov",
                "webm",
            )
    }
}

private fun item(
    ide: Project,
    title: String,
    icon: Icon,
    invoke: suspend () -> Unit,
): AnAction =
    object : AnAction(title, title, icon) {
        override fun getActionUpdateThread() = ActionUpdateThread.BGT

        override fun actionPerformed(event: AnActionEvent) = ide.service<IntellijRequests>().action { invoke() }
    }

private fun action(
    title: String,
    icon: Icon,
    delegate: AnAction,
): AnAction =
    object : AnAction(title, title, icon) {
        override fun getActionUpdateThread() = delegate.actionUpdateThread

        override fun update(event: AnActionEvent) {
            delegate.update(event)
            event.presentation.text = title
            event.presentation.icon = icon
        }

        override fun actionPerformed(event: AnActionEvent) = delegate.actionPerformed(event)
    }
