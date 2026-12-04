package aurora.dreamiverse.sarga.ide.service.creative.storyboards

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Page
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkStoryboardAccess
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardAction
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardActionQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardGroup
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardProductionRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardShot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.net.URI
import java.nio.file.Path
import java.time.Duration

class StoryboardScopeTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun refusesMismatchedBoardsShotsGroupsAndOutputOwnership() {
        val view = view()
        val target = checkNotNull(view.board.target)
        val shot = view.shots.single()
        val group = view.groups.single()
        val output = view.outputs.single()
        val otherWorkspace = target.copy(workspace = target.workspace.copy(revision = 2))
        val invalids =
            listOf(
                view.copy(board = view.board.copy(target = target.copy(target = "preview"))),
                view.copy(board = view.board.copy(uri = URI.create("harbour.storyboard"))),
                view.copy(title = ""),
                view.copy(revision = ""),
                view.copy(shots = listOf(shot, shot.copy(position = 1))),
                view.copy(groups = listOf(group, group.copy(title = "Duplicate"))),
                view.copy(shots = listOf(shot.copy(id = ""))),
                view.copy(shots = listOf(shot.copy(position = 2))),
                view.copy(shots = listOf(shot.copy(start = Duration.ofSeconds(-1)))),
                view.copy(shots = listOf(shot.copy(length = Duration.ofSeconds(-1)))),
                view.copy(shots = listOf(shot.copy(media = listOf(output.copy(target = otherWorkspace))))),
                view.copy(groups = listOf(group.copy(id = ""))),
                view.copy(groups = listOf(group.copy(parent = "missing-group"))),
                view.copy(groups = listOf(group.copy(parent = group.id))),
                view.copy(groups = listOf(group.copy(entries = listOf("earlier-shot")))),
                view.copy(outputs = listOf(output.copy(identity = ""))),
            )
        val selected = Page(listOf(view), "next", "harbour-catalogue")
        val valid = StoryboardService(BoundaryReplies(page = Result.Success(selected), board = Result.Success(view)))
        assertEquals(Result.Success(selected), valid.boards(target, null))
        assertEquals(Result.Success(view), valid.open(view.board))
        assertEquals("storyboard.time", failure(valid.shotAt(view.board, Duration.ofSeconds(30))))
        for (invalid in invalids) {
            val page = Result.Success(selected.copy(items = listOf(invalid)))
            val service = StoryboardService(BoundaryReplies(page = page, board = Result.Success(invalid)))
            assertEquals("storyboard.scope", failure(service.boards(target, null)))
            assertEquals("storyboard.scope", failure(service.open(view.board)))
        }
        val absent = StoryboardService(BoundaryReplies(page = Result.Success(selected.copy(revision = ""))))
        assertEquals("storyboard.scope", failure(absent.boards(target, null)))
    }

    @Test
    fun bindsAdvertisedActionsToTheExactShotAndBoardRevision() {
        val view = view()
        val selection = StoryboardActionQuery(view.board, "arrival")
        val action =
            StoryboardAction(
                "harbour-arrival",
                "action-v1",
                view.board.identity,
                "arrival",
                "installed",
                ":harbour",
                emptyList(),
            )
        val valid = StoryboardService(BoundaryReplies(action = Result.Success(listOf(action))))
        assertEquals(Result.Success(listOf(action)), valid.actions(selection))
        val wrong =
            listOf(
                action.copy(id = ""),
                action.copy(profile = ""),
                action.copy(producingTarget = ""),
                action.copy(shotId = "reflection"),
                action.copy(boardRevision = "old-board"),
            )
        for (selectionMismatch in wrong) {
            val service = StoryboardService(BoundaryReplies(action = Result.Success(listOf(selectionMismatch))))
            assertEquals("storyboard.scope", failure(service.actions(selection)))
        }
        assertEquals("storyboard.scope", failure(valid.actions(selection.copy(board = view.board.copy(target = null)))))
    }

    @Test
    fun fallsBackOnlyForUnsupportedSavedBoards() {
        val view = view()
        val saved = view.board.copy(uri = root.resolve("harbour.json").toUri(), format = "storyboard-json")
        val target = checkNotNull(saved.target)
        val unavailable = storyboardFailure("sdk.unsupported", "This SDK has no typed board catalogue.")
        val service = StoryboardService(BoundaryReplies(unavailable, unavailable, unavailable))
        val empty = assertInstanceOf(Result.Success::class.java, service.boards(target, null))
        assertTrue((empty.value as Page<*>).items.isEmpty())
        assertEquals("storyboard.revision", failure(service.open(saved)))
        assertEquals(Result.Success(emptyList<StoryboardAction>()), service.actions(StoryboardActionQuery(saved)))
        val distributed = saved.copy(uri = URI.create("https://example.invalid/harbour.json"))
        assertEquals(unavailable, service.open(distributed))
        assertEquals(unavailable, service.open(view.board))
        assertEquals(unavailable, service.actions(StoryboardActionQuery(view.board)))

        val faulty = Result.Failure(emptyList())
        val failed = StoryboardService(BoundaryReplies(faulty, faulty, faulty))
        assertEquals(faulty, failed.boards(target, null))
        assertEquals(faulty, failed.open(saved))
        assertEquals(faulty, failed.actions(StoryboardActionQuery(saved)))
        assertEquals(faulty, failed.shot(saved, "arrival"))
        assertEquals(faulty, failed.shotAt(saved, Duration.ZERO))
    }

    private fun view(): StoryboardView {
        val workspace = WorkspaceRef("harbour", root.toUri(), 1)
        val target = TargetRef(workspace, ":", "main", "sarga", "harbour-graph", SourceDialect.KOTLIN)
        val board =
            ArtefactRef(root.resolve("harbour.board").toUri(), "sdk-storyboard", "harbour-v1", target, null, null)
        val media = board.copy(uri = root.resolve("arrival.png").toUri(), format = "png", identity = "arrival-frame")
        val shot =
            StoryboardShot(
                "arrival",
                "Harbour arrival",
                0,
                Duration.ZERO,
                Duration.ofSeconds(2),
                emptyList(),
                emptyList(),
                listOf(media),
                null,
            )
        val group = StoryboardGroup("harbour-shot", "Harbour shot", null, listOf("arrival"), "")
        return StoryboardView(board, "Harbour", "harbour-v1", listOf(shot), listOf(media), listOf(group))
    }

    private fun failure(result: Result<*>): String =
        assertInstanceOf(Result.Failure::class.java, result).diagnostics.single().code

    // These intentionally inconsistent replies exercise checks the installed SDK does not expose.
    private class BoundaryReplies(
        private val page: Result<Page<StoryboardView>> = Result.Failure(emptyList()),
        private val board: Result<StoryboardView> = Result.Failure(emptyList()),
        private val action: Result<List<StoryboardAction>> = Result.Failure(emptyList()),
    ) : SdkStoryboardAccess {
        override fun boards(
            target: TargetRef,
            cursor: String?,
        ): Result<Page<StoryboardView>> = page

        override fun openBoard(board: ArtefactRef): Result<StoryboardView> = this.board

        override fun actions(selection: StoryboardActionQuery): Result<List<StoryboardAction>> = action

        override fun produce(request: StoryboardProductionRequest): Operation<List<ArtefactRef>> =
            error("This test only reads the provider responses.")

        override fun run(
            board: ArtefactRef,
            grant: ActionGrant,
        ): Operation<List<ArtefactRef>> = error("This test only reads the provider responses.")
    }
}
