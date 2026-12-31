package aurora.dreamiverse.sarga.ide.adapter.languageserver

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.AssetView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CreativeClientApi
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.IdeClients
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SavedMediaFrame
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardAction
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardActionQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetModel

/** Uses checked Creative views and provider choices to present actions for an exact retained reference. */
internal class EvidenceActionChoices(
    private val clients: SargaClientComposition,
) {
    private val savedResults = SavedResultActionChoices()

    fun resolve(
        evidence: ActionEvidenceSelection,
        target: TargetModel,
    ): Result<List<ContextualAction>> =
        clients.useClients(target.ref) { editor ->
            when {
                evidence.storyboard != null -> {
                    storyboard(editor.creative, evidence.storyboard, target)
                }

                evidence.asset != null -> {
                    when (val asset = editor.creative.asset(evidence.asset)) {
                        is Result.Failure -> asset
                        is Result.Success -> Result.success(assetActions(asset.value, target))
                    }
                }

                evidence.result != null -> {
                    when (val result = editor.creative.open(evidence.result)) {
                        is Result.Failure -> result
                        is Result.Success -> Result.success(resultActions(editor, result.value, target, evidence.frame))
                    }
                }

                else -> {
                    workspaceFailure("actions.evidence", "Choose a saved board, asset or result.")
                }
            }
        }

    private fun storyboard(
        creative: CreativeClientApi,
        query: StoryboardActionQuery,
        target: TargetModel,
    ): Result<List<ContextualAction>> =
        when (val opened = creative.board(query.board)) {
            is Result.Failure -> {
                opened
            }

            is Result.Success -> {
                val board = opened.value
                if (query.shotId != null && board.shots.none { it.id == query.shotId }) {
                    workspaceFailure("actions.shot", "Select a current shot from the opened storyboard.")
                } else {
                    val current = query.copy(board = board.board)
                    Result.success(boardActions(board, current.shotId, creative.storyboardActions(current), target))
                }
            }
        }

    internal fun boardActions(
        board: StoryboardView,
        shotId: String?,
        actions: Result<List<StoryboardAction>>,
        target: TargetModel,
    ): List<ContextualAction> =
        buildList {
            val selection = candidate(target).copy(evidence = ContextualEvidenceChoice(board.board, shotId))
            if (shotId == null) {
                add(action("storyboard.open", "Open This Storyboard", listOf(selection)))
            } else {
                add(action("storyboard.open-shot", "Open Selected Shot", listOf(selection)))
            }
            if (board.timing != null) add(action("storyboard.timeline", "View Timeline", listOf(selection)))
            val shot = board.shots.singleOrNull { it.id == shotId }
            val saved = if (shot == null) board.savedPreviews.isNotEmpty() else shot.savedPreviews.isNotEmpty()
            if (saved) add(action("storyboard.saved-media", "Preview Saved Media", listOf(selection)))
            val choices = (actions as? Result.Success)?.value.orEmpty()
            val diagnostic = (actions as? Result.Failure)?.diagnostics?.firstOrNull()
            if (choices.isNotEmpty() || diagnostic != null) {
                val reviewed =
                    choices.map { choice ->
                        selection.copy(
                            label = "${choice.id} · ${choice.profile}",
                            diagnostic = choice.prerequisites.firstOrNull(),
                            evidence = ContextualEvidenceChoice(board.board, shotId, storyboardAction = choice),
                        )
                    }
                add(action("storyboard.produce", "Produce Storyboard", reviewed, diagnostic))
            }
        }

    internal fun assetActions(
        view: AssetView,
        target: TargetModel,
    ): List<ContextualAction> =
        buildList {
            val selection = candidate(target).copy(evidence = ContextualEvidenceChoice(view.asset))
            add(action("asset.inspect", "Inspect Asset", listOf(selection)))
            if (view.previews.isNotEmpty()) add(action("asset.preview", "Preview Asset", listOf(selection)))
            if (view.asset.source != null || view.provenance?.sources.orEmpty().isNotEmpty()) {
                add(action("asset.source", "Go to Source", listOf(selection)))
            }
            add(action("asset.dependencies", "View Dependencies and Uses", listOf(selection)))
            addAll(assetRecipeActions(view, selection))
            val native = selection.copy(diagnostic = capabilityDiagnostic(target, "assets.editor.open"))
            add(action("asset.open-native", "Open in Native Tool", listOf(native)))
        }

    private fun resultActions(
        editor: IdeClients,
        view: ArtefactView,
        target: TargetModel,
        frame: SavedMediaFrame?,
    ): List<ContextualAction> =
        buildList {
            val selection = candidate(target).copy(evidence = ContextualEvidenceChoice(view.ref))
            add(action("results.open", "Open Result", listOf(selection)))
            add(action("results.inspect", "Inspect", listOf(selection)))
            add(action("results.reveal", "Reveal File", listOf(selection)))
            if (view.ref.source != null || view.sources.isNotEmpty()) {
                add(action("results.source", "Go to Producing Source", listOf(selection)))
            }
            if (view.ref.launch != null) {
                add(action("run.saved-build", "Run Saved Build", savedLaunchChoices(view.ref, target, selection)))
            }
            addAll(savedResults.resolve(editor, view, frame, selection))
            addAll(resultImportActions(editor.creative, view.ref, target, selection))
            savedResults.blenderScene(editor.creative, view, selection)?.let(::add)
            if (canOpenUnreal(view)) {
                val native = selection.copy(diagnostic = capabilityDiagnostic(target, "assets.editor.open"))
                add(action("results.open-unreal", "Open in Unreal Editor", listOf(native)))
            }
        }

    private fun canOpenUnreal(view: ArtefactView): Boolean {
        val ref = view.ref
        val path = ref.uri.path.orEmpty()
        val file = path.trimEnd('/').lowercase()
        val editorFormat = file.substringAfterLast('.') in setOf("uproject", "unreal-project", "uasset", "umap")
        return ref.receiptId != null && editorFormat &&
            (ref.format.startsWith("sarga.unreal.") || "nativeAsset" in view.metadata)
    }

    internal fun savedLaunchChoices(
        ref: ArtefactRef,
        target: TargetModel,
        selection: ContextualActionCandidate,
    ): List<ContextualActionCandidate> {
        val launch = checkNotNull(ref.launch)
        val prerequisite = capabilityDiagnostic(target, "run.plan")
        val nativeRole = target.gameTarget?.target?.role
        return if (nativeRole == null) {
            listOf(selection.copy(diagnostic = prerequisite))
        } else if (nativeRole in launch.roles && launch.entries.isNotEmpty()) {
            launch.entries.map { entry ->
                selection.copy(
                    label = "$entry · $nativeRole",
                    entryId = entry,
                    role = nativeRole,
                    diagnostic = prerequisite,
                )
            }
        } else {
            listOf(selection.copy(diagnostic = noSelection("a launch entry for the saved package's native role")))
        }
    }
}

private val importActions = setOf("asset.import", "asset.reimport")

private fun resultImportActions(
    creative: CreativeClientApi,
    ref: ArtefactRef,
    target: TargetModel,
    candidate: ContextualActionCandidate,
): List<ContextualAction> {
    if (ref.receiptId == null || capabilityDiagnostic(target, "assets.recipes.list") != null) return emptyList()
    val asset = (creative.asset(ref) as? Result.Success)?.value
    return if (asset?.asset == ref) {
        assetRecipeActions(asset, candidate).filter { it.id in importActions }
    } else {
        emptyList()
    }
}

private fun assetRecipeActions(
    view: AssetView,
    selection: ContextualActionCandidate,
): List<ContextualAction> =
    buildList {
        for ((kind, recipes) in view.recipes.groupBy { it.action.lowercase() }) {
            val label =
                when (kind) {
                    "import" -> "Import"
                    "reimport" -> "Reimport"
                    "convert" -> "Convert"
                    else -> continue
                }
            val choices =
                recipes.map { recipe ->
                    selection.copy(
                        label = recipe.id,
                        diagnostic = recipe.prerequisites.firstOrNull(),
                        evidence = ContextualEvidenceChoice(view.asset, assetRecipe = recipe),
                    )
                }
            add(action("asset.$kind", label, choices))
        }
    }
