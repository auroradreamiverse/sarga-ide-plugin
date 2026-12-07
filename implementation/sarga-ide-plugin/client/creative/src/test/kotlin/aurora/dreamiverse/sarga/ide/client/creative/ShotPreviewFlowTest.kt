package aurora.dreamiverse.sarga.ide.client.creative

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CapabilitySet
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaHandoffSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaPort
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaRange
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Range
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ReviewedMediaHandoff
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SavedStoryboardPreview
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceSpan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardActionQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardPort
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardPreviewContent
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardProductionRequest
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
        val (board, shot, masked) = reviewedShot()
        val start = checkNotNull(shot.start)
        val renderTarget = checkNotNull(masked.target)

        // Inspect the exact time request and the provider fault without starting a render.
        val requests = mutableListOf<MediaRequest>()
        val nativeFailure =
            Result.Failure(
                listOf(
                    Diagnostic(
                        "fixture.preview-unavailable",
                        "error",
                        "The mask is still rendering.",
                        null,
                        null,
                        null,
                    ),
                ),
            )
        var previewResult: Result<MediaView> = nativeFailure
        val flow =
            ShotPreviewFlow(
                boardPort(shot),
                mediaPort { request ->
                    requests += request
                    previewResult
                },
            )
        assertEquals("creative.shot-media", failure(flow.open(board, shot.id, start)))
        assertEquals("creative.shot-time", failure(flow.open(board, shot.id, start.minusMillis(1), masked)))
        assertEquals("creative.shot-time", failure(flow.open(board, shot.id, start.plusSeconds(3), masked)))
        assertEquals(nativeFailure, flow.open(board, shot.id, start.plusMillis(850), masked))
        assertEquals(
            listOf(MediaRequest(renderTarget, masked, null, null, null, Duration.ofMillis(850), null)),
            requests,
        )
        val rendered =
            MediaView(
                masked,
                masked.uri,
                "video",
                CapabilitySet(emptySet(), emptyMap(), "mask-3"),
                Duration.ofSeconds(3),
                null,
                emptyList(),
                emptyList(),
                preview = masked,
            )
        previewResult = Result.success(rendered)
        val preserved = (flow.open(board, shot.id, start, masked) as Result.Success).value
        assertEditorialEvidence(preserved, masked, checkNotNull(shot.source))
    }

    @Test
    fun refusesLinkedMediaWithoutTheExactWorkspaceAndTarget() {
        val (board, shot, media) = reviewedShot()
        val target = checkNotNull(media.target)
        val otherWorkspace = target.workspace.copy(revision = target.workspace.revision + 1)
        val invalids = listOf(media.copy(target = null), media.copy(target = target.copy(workspace = otherWorkspace)))
        for (invalid in invalids) {
            val flow = ShotPreviewFlow(boardPort(shot.copy(media = listOf(invalid))), mediaPort { unexpected() })
            assertEquals("creative.shot-media", failure(flow.open(board, shot.id, checkNotNull(shot.start), invalid)))
        }
        val flow = ShotPreviewFlow(boardPort(shot.copy(media = listOf(media))), mediaPort { unexpected() })
        assertEquals(
            "creative.shot-media",
            failure(flow.open(board.copy(target = null), shot.id, checkNotNull(shot.start))),
        )
    }

    @Test
    fun keepsAuthoredMediaWhenTimingAndSourceDigestAreUnavailable() {
        val (board, shot, media) = reviewedShot()
        val source = checkNotNull(shot.source).copy(contentDigest = null)
        val untimed = shot.copy(length = null, media = listOf(media, media), source = source)
        val target = checkNotNull(media.target)
        val requests = mutableListOf<MediaRequest>()
        val result =
            MediaView(
                media,
                media.uri,
                "image",
                CapabilitySet(setOf("zoom"), emptyMap(), "saved"),
                null,
                null,
                emptyList(),
                emptyList(),
                preview = media,
            )
        val flow =
            ShotPreviewFlow(
                boardPort(untimed),
                mediaPort { request ->
                    requests += request
                    Result.Success(result)
                },
            )
        val position = checkNotNull(shot.start).plusSeconds(10)
        val preview = (flow.open(board, shot.id, position) as Result.Success).value
        assertEquals(listOf(MediaRequest(target, media, null, null, null, Duration.ofSeconds(10), null)), requests)
        assertEquals(source.uri.toASCIIString(), preview.metadata["shotSource"])
        assertEquals(false, "shotSourceDigest" in preview.metadata)

        val local = media.copy(receiptId = null)
        val legacy = untimed.copy(start = null, source = null, media = listOf(local))
        val localFlow =
            ShotPreviewFlow(
                boardPort(legacy),
                mediaPort { request ->
                    assertEquals(local, request.source)
                    Result.Success(result.copy(source = local, preview = local))
                },
            )
        val opened = (localFlow.open(board.copy(receiptId = null), shot.id, Duration.ZERO) as Result.Success).value
        assertEquals(local.identity, opened.metadata["mediaRevision"])
        assertEquals(
            emptySet<String>(),
            opened.metadata.keys.intersect(setOf("boardReceiptId", "mediaReceiptId", "shotSource")),
        )
    }

    @Test
    fun usesTheFirstFrameOnlyForEvidenceOfTheSelectedSavedUnrealOutput() {
        val (board, authored, media) = reviewedShot()
        val sequence = media.copy(format = "unreal.storyboard.media", receiptId = "arrival-preview")
        val start = checkNotNull(authored.start)
        val target = checkNotNull(sequence.target)
        val content = StoryboardPreviewContent(sequence.uri, sequence.identity, sequence.receiptId, sequence.format)
        val saved =
            SavedStoryboardPreview(
                "board",
                board.identity,
                authored.id,
                authored.id,
                emptyList(),
                content,
                "arrival-action",
                "preview",
                "arrival-preview-profile",
                emptyMap(),
                "arrival-render",
                "current",
                ranges = listOf(MediaRange("frames", 10, 11), MediaRange("frames", 8, 9), MediaRange("frames", 12, 13)),
            )
        val requests = mutableListOf<MediaRequest>()
        val port =
            mediaPort { request ->
                requests += request
                creativeFailure("fixture.preview", "No live renderer is needed for this selection check.")
            }
        val ordinary = MediaRequest(target, sequence, null, null, null, null, null)
        val current = authored.copy(media = listOf(sequence), savedPreviews = listOf(saved))
        val flow = ShotPreviewFlow(boardPort(current), port)
        flow.open(board, authored.id, start)
        flow.open(board, authored.id, start.plusMillis(100))
        val invalidEvidence =
            listOf(
                saved.copy(availability = "stale"),
                saved.copy(boardRevision = "old-board"),
                saved.copy(entryId = "other-shot"),
                saved.copy(content = content.copy(receiptId = "other-render")),
                saved.copy(content = content.copy(digest = "older-output")),
                saved.copy(ranges = listOf(MediaRange("ticks", 1, 2))),
            )
        for (invalid in invalidEvidence) {
            val mismatched = current.copy(savedPreviews = listOf(invalid))
            ShotPreviewFlow(boardPort(mismatched), port).open(board, authored.id, start)
        }
        val unowned = sequence.copy(receiptId = null)
        ShotPreviewFlow(boardPort(current.copy(media = listOf(unowned))), port).open(board, authored.id, start)
        assertEquals(ordinary.copy(firstFrame = 8, lastFrame = 8, profile = "preview"), requests[0])
        assertEquals(ordinary.copy(time = Duration.ofMillis(100)), requests[1])
        assertEquals(List(invalidEvidence.size) { ordinary }, requests.drop(2).dropLast(1))
        assertEquals(ordinary.copy(source = unowned), requests.last())
    }

    private fun reviewedShot(): ReviewedShot {
        val workspace = WorkspaceRef("animatic-review", root.toUri(), 1)
        val boardTarget = TargetRef(workspace, ":editorial", "storyboards", "sarga", "review", SourceDialect.KOTLIN)
        val board =
            ArtefactRef(
                root.resolve("board.yaml").toUri(),
                "storyboard-yaml",
                "board-2",
                boardTarget,
                null,
                null,
                receiptId = "board-receipt",
            )
        val renderTarget = boardTarget.copy(module = ":animation", target = "preview")
        val color =
            ArtefactRef(
                root.resolve("shot-color.mov").toUri(),
                "mov",
                "color-3",
                renderTarget,
                "render-3",
                null,
                receiptId = "color-receipt",
            )
        val masked =
            color.copy(
                uri = root.resolve("shot-mask.mov").toUri(),
                identity = "mask-3",
                receiptId = "mask-receipt",
            )
        val start = Duration.ofSeconds(12)
        val origin = SourceSpan(root.resolve("RingTurn.sarga").toUri(), null, Range(12, 31), "ring-turn-digest")
        val shot =
            StoryboardShot(
                "ring-turn",
                "Ring rotates into the key light",
                5,
                start,
                Duration.ofSeconds(3),
                emptyList(),
                emptyList(),
                listOf(color, masked),
                origin,
            )
        return ReviewedShot(board, shot, masked)
    }

    private data class ReviewedShot(
        val board: ArtefactRef,
        val shot: StoryboardShot,
        val masked: ArtefactRef,
    )

    private fun boardPort(shot: StoryboardShot) =
        object : StoryboardPort {
            override fun boards(
                target: TargetRef,
                cursor: String?,
            ) = unexpected()

            override fun open(board: ArtefactRef) = unexpected()

            override fun shotAt(
                board: ArtefactRef,
                time: Duration,
            ) = unexpected()

            override fun actions(selection: StoryboardActionQuery) = unexpected()

            override fun produce(request: StoryboardProductionRequest) = unexpected()

            override fun run(
                board: ArtefactRef,
                grant: ActionGrant,
            ) = unexpected()

            override fun shot(
                board: ArtefactRef,
                id: String,
            ): Result<StoryboardShot> {
                assertEquals("board-2", board.identity)
                assertEquals(shot.id, id)
                return Result.success(shot)
            }
        }

    private fun mediaPort(onPreview: (MediaRequest) -> Result<MediaView>) =
        object : MediaPort {
            override fun seek(
                view: MediaView,
                time: Duration,
            ) = unexpected()

            override fun compare(
                before: MediaView,
                after: MediaView,
            ) = unexpected()

            override fun render(request: MediaRequest) = unexpected()

            override fun renderOptions(request: MediaRequest) = unexpected()

            override fun mediaHandoff(selection: MediaHandoffSelection) = unexpected()

            override fun openMedia(request: ReviewedMediaHandoff) = unexpected()

            override fun openNative(
                asset: ArtefactRef,
                grant: ActionGrant,
            ) = unexpected()

            override fun preview(request: MediaRequest): Result<MediaView> = onPreview(request)
        }

    private fun assertEditorialEvidence(
        view: MediaView,
        media: ArtefactRef,
        source: SourceSpan,
    ) {
        assertEquals(media, view.source)
        assertEquals(media, view.preview)
        assertEquals("board-receipt", view.metadata["boardReceiptId"])
        assertEquals("mask-receipt", view.metadata["mediaReceiptId"])
        assertEquals(source.uri.toASCIIString(), view.metadata["shotSource"])
        assertEquals(source.contentDigest, view.metadata["shotSourceDigest"])
    }

    private fun failure(result: Result<*>) = (result as Result.Failure).diagnostics.single().code

    private fun unexpected(): Nothing = error("Shot preview must only read the selected shot and media.")
}
