package aurora.dreamiverse.sarga.ide.client.creative

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaPort
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardPort
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardShot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.Duration

class ShotPreviewFlowTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun `preserves the selected production version and converts board time to the matching output offset`() {
        val workspace = WorkspaceRef("animatic-review", root.toUri(), 1)
        val boardTarget = TargetRef(workspace, ":editorial", "storyboards", "sarga", "review", SourceDialect.KOTLIN)
        val board = ArtefactRef(root.resolve("board.yaml").toUri(), "storyboard-yaml", "board-2", boardTarget, null, null)
        val renderTarget = boardTarget.copy(module = ":animation", target = "preview")
        val color = ArtefactRef(root.resolve("shot-color.mov").toUri(), "mov", "color-3", renderTarget, "render-3", null)
        val masked = color.copy(uri = root.resolve("shot-mask.mov").toUri(), identity = "mask-3")
        val start = Duration.ofSeconds(12)
        val shot = StoryboardShot("ring-turn", "Ring rotates into the key light", 5, start, Duration.ofSeconds(3),
            emptyList(), emptyList(), listOf(color, masked), null)

        // The installed CLI has no resolved timeline or typed media endpoint for a multi-output shot.
        // Exercise that provider handoff here. The real saved-board and media services are covered in integration.
        val boards = object : StoryboardPort {
            override fun boards(target: TargetRef, cursor: String?) = unexpected()
            override fun open(board: ArtefactRef) = unexpected()
            override fun shotAt(board: ArtefactRef, time: Duration) = unexpected()
            override fun run(board: ArtefactRef, grant: ActionGrant) = unexpected()

            override fun shot(board: ArtefactRef, id: String): Result<StoryboardShot> {
                assertEquals("board-2", board.identity)
                assertEquals(shot.id, id)
                return Result.success(shot)
            }
        }
        val requests = mutableListOf<MediaRequest>()
        val nativeFailure = Result.Failure(listOf(
            Diagnostic("fixture.preview-unavailable", "error", "The mask is still rendering.", null, null, null),
        ))
        val media = object : MediaPort {
            override fun seek(view: MediaView, time: Duration) = unexpected()
            override fun compare(before: MediaView, after: MediaView) = unexpected()
            override fun render(request: MediaRequest) = unexpected()
            override fun openNative(asset: ArtefactRef, grant: ActionGrant) = unexpected()

            override fun preview(request: MediaRequest): Result<MediaView> {
                requests += request
                return nativeFailure
            }
        }
        val flow = ShotPreviewFlow(boards, media)
        assertEquals("creative.shot-media", failure(flow.open(board, shot.id, start)))
        assertEquals("creative.shot-time", failure(flow.open(board, shot.id, start.minusMillis(1), masked)))
        assertEquals("creative.shot-time", failure(flow.open(board, shot.id, start.plusSeconds(3), masked)))
        assertEquals(nativeFailure, flow.open(board, shot.id, start.plusMillis(850), masked))
        assertEquals(listOf(MediaRequest(renderTarget, masked, null, null, null, Duration.ofMillis(850), null)), requests)
    }

    private fun failure(result: Result<*>) = (result as Result.Failure).diagnostics.single().code

    private fun unexpected(): Nothing = error("Shot preview must only read the selected shot and media.")
}
