package aurora.dreamiverse.sarga.ide.service.creative.storyboards

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Duration
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Page
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkStoryboardAccess
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardAction
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardActionQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardPort
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardProductionRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardShot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardTimelineQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef

/** Validates exact board selection and user approval before invoking the storyboard SDK. */
@Suppress("TooManyFunctions") // Keeps the board selection and reviewed production rules in the same service.
class StoryboardService(private val sdk: SdkStoryboardAccess) : StoryboardPort {
    private val selector = ShotSelection()
    private val saved = SavedStoryboardCatalogue()

    override fun resolveTimeline(request: StoryboardTimelineQuery) =
        if (validRef(request.board) && request.board.target != null) sdk.resolveTimeline(request)
        else wrongScope()

    override fun boards(target: TargetRef, cursor: String?): Result<Page<StoryboardView>> {
        val response = sdk.boards(target, cursor)
        val available = if (response is Result.Failure && unsupported(response)) saved.boards(target, cursor) else response
        return when (available) {
            is Result.Failure -> available
            is Result.Success -> if (available.value.revision.isNotBlank() && available.value.items.all { validView(it, target) }) {
                available
            } else {
                wrongScope()
            }
        }
    }

    override fun open(board: ArtefactRef): Result<StoryboardView> {
        val target = board.target ?: return wrongScope()
        if (!validRef(board)) return wrongScope()
        val response = sdk.openBoard(board)
        val view = if (response is Result.Failure && unsupported(response) &&
            board.uri.scheme == "file" && board.format in savedFormats
        ) saved.open(board, target) else response
        return when (view) {
            is Result.Failure -> view
            is Result.Success -> if (view.value.board == board && validView(view.value, target)) view else wrongScope()
        }
    }

    override fun shot(board: ArtefactRef, id: String): Result<StoryboardShot> = when (val view = open(board)) {
        is Result.Failure -> view
        is Result.Success -> selector.select(view.value, id)
    }

    override fun shotAt(board: ArtefactRef, time: Duration): Result<StoryboardShot> = when (val view = open(board)) {
        is Result.Failure -> view
        is Result.Success -> selector.atTime(view.value, time)
    }

    override fun actions(selection: StoryboardActionQuery): Result<List<StoryboardAction>> {
        val board = selection.board
        if (!validRef(board) || board.target == null || selection.shotId?.isBlank() == true) return wrongScope()
        return when (val result = sdk.actions(selection)) {
            is Result.Failure -> {
                if (unsupported(result) &&
                    board.format in savedFormats
                ) {
                    Result.success(emptyList())
                } else {
                    result
                }
            }

            is Result.Success -> {
                if (result.value.all {
                        it.shotId == selection.shotId &&
                            validAction(
                                it,
                                board,
                            )
                    }
                ) {
                    result
                } else {
                    wrongScope()
                }
            }
        }
    }

    override fun run(
        board: ArtefactRef,
        grant: ActionGrant,
    ): Operation<List<ArtefactRef>> {
        val target = board.target
        if (target == null || !validRef(board) || !approved(grant, target)) return unapproved()
        return when (val selected = open(board)) {
            is Result.Failure -> StoryboardRunOperation.rejected(selected)
            is Result.Success -> StoryboardRunOperation(sdk.run(board, grant), target)
        }
    }

    override fun produce(request: StoryboardProductionRequest): Operation<List<ArtefactRef>> {
        val target = request.board.target
        return when {
            target == null || !validRef(request.board) || !approved(request.grant, target) -> {
                unapproved()
            }

            !validAction(request.action, request.board) || request.action.prerequisites.isNotEmpty() -> {
                StoryboardRunOperation.rejected(
                    storyboardFailure(
                        "storyboard.action-selection",
                        "Review an eligible action for the exact board revision.",
                    ),
                )
            }

            else -> {
                StoryboardRunOperation(sdk.produce(request), target)
            }
        }
    }

    private fun validAction(
        action: StoryboardAction,
        board: ArtefactRef,
    ): Boolean =
        action.boardRevision == board.identity &&
            listOfNotNull(
                action.id,
                action.revision,
                action.profile,
                action.producingTarget,
                action.shotId,
            ).none(String::isBlank)

    private fun approved(
        grant: ActionGrant,
        target: TargetRef,
    ): Boolean =
        grant.trusted && grant.action == "storyboard.run" && grant.workspace == target.workspace &&
            grant.confirmation.isNotBlank() && grant.selectionFingerprint.isNotBlank() &&
            grant.selectionFingerprint == target.graphFingerprint

    private fun unapproved() =
        StoryboardRunOperation.rejected(
            storyboardFailure("storyboard.unapproved", "Approve the exact storyboard action."),
        )

    private fun validView(view: StoryboardView, target: TargetRef): Boolean {
        val ids = view.shots.map { it.id }.toSet()
        val groups = view.groups.map { it.id }.toSet()
        return view.board.target == target && validRef(view.board) && view.title.isNotBlank() && view.revision.isNotBlank() &&
            ids.size == view.shots.size && groups.size == view.groups.size &&
            view.shots.withIndex().all { (position, shot) ->
                shot.id.isNotBlank() && shot.position == position && shot.start?.isNegative != true &&
                    shot.length?.isNegative != true && shot.media.all { related(it, target) }
            } && view.groups.all { group ->
                group.id.isNotBlank() && (group.parent == null || group.parent in groups) &&
                    group.parent != group.id && ids.containsAll(group.entries)
            } && view.outputs.all { related(it, target) }
    }

    private fun unsupported(failure: Result.Failure): Boolean =
        failure.diagnostics.isNotEmpty() && failure.diagnostics.all { it.code == "sdk.unsupported" }

    private fun wrongScope() = storyboardFailure("storyboard.scope", "The returned storyboard does not match the selected target or revision.")

    private companion object {
        val savedFormats = setOf("storyboard-json", "storyboard-yaml")
    }
}

internal fun validRef(ref: ArtefactRef): Boolean =
    ref.uri.isAbsolute && ref.identity.isNotBlank() && ref.format.isNotBlank()

private fun related(ref: ArtefactRef, target: TargetRef): Boolean =
    validRef(ref) && ref.target?.workspace == target.workspace

internal fun storyboardDiagnostic(code: String, message: String, severity: String = "error") =
    Diagnostic(code, severity, message, null, null, null)

internal fun storyboardFailure(code: String, message: String) = Result.Failure(listOf(storyboardDiagnostic(code, message)))
