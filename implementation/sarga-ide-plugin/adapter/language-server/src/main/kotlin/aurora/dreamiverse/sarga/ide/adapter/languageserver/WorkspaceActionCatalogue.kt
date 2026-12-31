package aurora.dreamiverse.sarga.ide.adapter.languageserver

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationBoardRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationCreativeClientApi
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationSessionRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationWorkspaceSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceSpan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetModel
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import java.net.URI

/** Projects workspace, target and source actions from the current SDK capabilities and execution catalogue. */
internal class WorkspaceActionCatalogue(
    private val execution: ExecutionActionChoices,
    private val presentation: PresentationCreativeClientApi? = null,
) {
    fun project(
        scope: ActionContextScope,
        project: ProjectSnapshot?,
        targets: List<TargetModel>,
        directory: Boolean,
    ): List<ContextualAction> =
        buildList {
            if (directory) add(ContextualAction("project.new", "New Sarga Project", emptyList()))
            if (project != null) {
                val kind = if (scope.module == null || scope.module == ":") "module" else "submodule"
                val title = if (kind == "module") "Module" else "Submodule"
                add(ContextualAction("project.add-$kind", "New Sarga $title", emptyList()))
                addAll(projectViews(project, targets))
                addAll(execution.actions(targets, project))
            }
        }

    fun target(
        target: TargetModel,
        project: ProjectSnapshot?,
    ): List<ContextualAction> = projectViews(project, listOf(target)) + execution.actions(listOf(target), project) +
        presentationViews(project?.presentation, null)

    fun presentationViews(project: PresentationWorkspaceSnapshot?, resource: URI?): List<ContextualAction> {
        if (project == null || presentation == null) return emptyList()
        val reason = project.problems.firstOrNull() ?: if (project.installation?.available != true) {
            Diagnostic("PRESENTATION_PIN_NOT_INSTALLED", "error", "Install the selected standalone Presentation release.", null, null, null)
        } else null
        val gallery = ContextualAction(
            "storyboard.gallery", "View Storyboards",
            listOf(ContextualActionCandidate("Workspace Storyboards", diagnostic = reason,
                workflow = ContextualWorkflowChoice(presentationWorkspace = project.workspace))),
            reason,
        )
        val name = resource?.path.orEmpty()
        val authoredFile = name.endsWith(".yaml") || name.endsWith(".yml")
        val board = if (reason == null && authoredFile && resource != null && resource != project.catalogue) {
            boardAt(project, resource)
        } else null
        return listOfNotNull(gallery, board?.let {
            ContextualAction("storyboard.open-board", "Open Storyboard", listOf(
                ContextualActionCandidate("Selected Storyboard",
                    workflow = ContextualWorkflowChoice(presentationWorkspace = project.workspace, presentationBoard = it)),
            ))
        })
    }

    private fun boardAt(project: PresentationWorkspaceSnapshot, resource: URI): PresentationBoardRef? {
        val client = presentation ?: return null
        val installation = checkNotNull(project.installation)
        val seen = mutableSetOf<String>()
        var session: PresentationSessionRef? = null
        var revision: String? = null
        var exact: PresentationBoardRef? = null
        var cursor: String? = null
        do {
            val page = when (val result = client.boards(project.workspace, cursor)) {
                is Result.Failure -> return null
                is Result.Success -> result.value
            }
            if (revision != null && page.revision != revision) return null
            val refs = page.items.map { it.presentationBoard ?: return null }
            session = session ?: refs.firstOrNull()?.session
            if (refs.any { ref ->
                    ref.catalogueRevision != page.revision || ref.session != session ||
                        ref.session.workspace != project.workspace ||
                        ref.session.presentationRevision != installation.version ||
                        ref.session.manifestDigest != installation.manifestDigest
                }
            ) {
                return null
            }
            revision = page.revision
            for ((index, item) in page.items.withIndex()) {
                if (item.board.uri != resource) continue
                if (exact != null) return null
                exact = refs[index]
            }
            cursor = page.next
            if (cursor != null && (session == null || !seen.add(cursor))) return null
        } while (cursor != null)
        return exact
    }

    fun source(
        scope: ActionContextScope,
        project: ProjectSnapshot?,
        targets: List<TargetModel>,
        source: ResolvedActionSource?,
    ): List<ContextualAction> =
        buildList {
            if (targets.isEmpty()) return@buildList
            val builds = targets.flatMap { execution.builds(it, project) }
            add(
                action(
                    "build.owning-target",
                    "Build Owning Target",
                    builds,
                ),
            )
            if (source != null) {
                addAll(sourceViews(project?.targets ?: targets, source.span))
                addAll(execution.sourceActions(targets, builds, source))
            }
            if (source?.selection != null && scope.source != null) {
                for (choice in editingActions) {
                    add(capability(choice.id, choice.label, targets, choice.operation))
                }
            }
        }

    private fun sourceViews(
        targets: List<TargetModel>,
        source: SourceSpan,
    ): List<ContextualAction> {
        val receipts =
            targets.map { target ->
                val query = ArtefactQuery(target.ref, null, null, null, source = source)
                candidate(target, diagnostic = capabilityDiagnostic(target, "receipts.list"))
                    .copy(workflow = ContextualWorkflowChoice(sourceReceipts = query))
            }
        val pipelines =
            targets.map { target ->
                val query = SourcePipelineQuery(target.ref, source)
                val diagnostic =
                    capabilityDiagnostic(target, "pipeline.graph")?.takeIf {
                        capabilityDiagnostic(target, "receipts.list") != null
                    }
                val workflow = ContextualWorkflowChoice(sourcePipelines = query)
                candidate(target, diagnostic = diagnostic).copy(workflow = workflow)
            }
        return listOf(
            action("results.source", "View Results from This Source", receipts),
            action("pipeline.source-uses", "View Producing or Consuming Pipelines", pipelines),
        )
    }

    private fun projectViews(
        project: ProjectSnapshot?,
        targets: List<TargetModel>,
    ): List<ContextualAction> =
        buildList {
            val choices = targets.map(::candidate)
            add(action("project.inspect", "Inspect Target", choices, targetsRequired))
            if (project?.let(::gradleProject) == true) {
                val preparation =
                    targets.map { candidate(it, requiresPreparation = execution.requiresPreparation(it, project)) }
                add(ContextualAction("project.resolve-dependencies", "Resolve Dependencies", preparation))
            }
            val pipelineViews =
                targets.map { target ->
                    val issue =
                        capabilityDiagnostic(target, "pipeline.graph")
                            .takeUnless { "run pipeline list" in target.capabilities.available }
                    candidate(target, diagnostic = issue)
                }
            val pipelineRuns =
                targets.map { target ->
                    val issue = reviewedPipelineRunDiagnostic(target).takeUnless { supportsPublicPipelineRun(target) }
                    candidate(target, diagnostic = issue)
                }
            add(action("pipeline.view", "View Pipelines", pipelineViews, targetsRequired))
            add(action("pipeline.run", "Run Pipeline", pipelineRuns, targetsRequired))
            for (choice in projectActions) {
                if (choice.id != "storyboard.gallery" || project?.presentation == null) {
                    add(capability(choice.id, choice.label, targets, choice.operation))
                }
            }
            add(action("test.run", "Run Tests", targets.map { testChoice(it, project) }, targetsRequired))
        }

    private fun testChoice(
        target: TargetModel,
        project: ProjectSnapshot?,
    ): ContextualActionCandidate {
        val native = capabilityDiagnostic(target, "tests.discover")
        val gradleTest = target.kind.equals("TEST", ignoreCase = true)
        val prepare = gradleTest && native != null && execution.requiresPreparation(target, project)
        val diagnostic = native.takeUnless { gradleTest && (prepare || "gradle" in target.capabilities.available) }
        return candidate(target, diagnostic, requiresPreparation = prepare)
    }

    private data class CapabilityAction(
        val id: String,
        val label: String,
        val operation: String,
    )

    private companion object {
        val projectActions =
            listOf(
                CapabilityAction("storyboard.gallery", "View Storyboards", "storyboards.query"),
                CapabilityAction("results.project", "View Results", "receipts.list"),
                CapabilityAction("asset.browse", "Browse Assets", "assets.search"),
            )
        val editingActions =
            listOf(
                CapabilityAction("source.definition", "Go to Definition", "editor.navigate"),
                CapabilityAction("source.type", "Go to Type Definition", "editor.navigate"),
                CapabilityAction("source.implementation", "Go to Implementation", "editor.navigate"),
                CapabilityAction("source.references", "Find References", "editor.navigate"),
                CapabilityAction("source.type-hierarchy", "Type Hierarchy", "editor.navigate"),
                CapabilityAction("source.call-hierarchy", "Call Hierarchy", "editor.navigate"),
                CapabilityAction("source.generate-members", "Generate Members", "editor.edits.preview.generateMembers"),
                CapabilityAction("source.format", "Format", "editor.edits.preview"),
                CapabilityAction("source.quick-fix", "Quick Fix", "editor.edits.preview"),
                CapabilityAction("source.organize-imports", "Organize Imports", "editor.edits.preview.organizeImports"),
                CapabilityAction("source.rename", "Rename", "editor.edits.preview.rename"),
                CapabilityAction("source.extract", "Extract", "editor.edits.preview.extract"),
                CapabilityAction("source.inline", "Inline", "editor.edits.preview.inline"),
                CapabilityAction("source.move", "Move", "editor.edits.preview.move"),
            )
    }
}
