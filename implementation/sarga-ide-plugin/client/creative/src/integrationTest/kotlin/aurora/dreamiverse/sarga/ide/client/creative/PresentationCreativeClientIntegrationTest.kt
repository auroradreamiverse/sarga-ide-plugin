package aurora.dreamiverse.sarga.ide.client.creative

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BoardCutBinding
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationEvent
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Page
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationBoardRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationExportEncoding
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationExportPlan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationExportReview
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationExportSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationPlaybackCommand
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationPlaybackRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationPlaybackRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationPlaybackSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationPlaybackState
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationReceiptRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationReceiptView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationSessionRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationStoryboardAccess
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationTimeline
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationTimelineItem
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationTimelineQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationTimingSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationViewRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationViewSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardClock
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardReceiptOutput
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardReceiptOwner
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardReceiptQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardShot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardTickRange
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import aurora.dreamiverse.sarga.ide.integration.sarga.sdk.SargaSdkAdapter
import aurora.dreamiverse.sarga.ide.service.creative.artefacts.ArtefactService
import aurora.dreamiverse.sarga.ide.service.creative.media.MediaService
import aurora.dreamiverse.sarga.ide.service.creative.storyboards.StoryboardService
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.time.Duration
import java.util.HexFormat
import java.util.stream.Stream

class PresentationCreativeClientIntegrationTest {
    @TempDir
    lateinit var temp: Path

    @Test
    fun opensTheSelectedEntryAtItsAuthoredTickThroughTheWorkspaceClient() {
        val workspace = reviewWorkspace()
        SargaSdkAdapter().use { adapter ->
            val boards = checkNotNull(StoryboardService(provider = adapter.presentationStoryboards).presentation)
            val artefacts =
                ArtefactService(presentationReceipts = adapter.presentationStoryboards, sdkReceipts = adapter)
            val media = MediaService(presentation = boards, artefacts = artefacts)
            val client = PresentationCreativeClient(boards, media, artefacts)
            val catalogue = client.boards(workspace, null)
            assumeTrue(
                catalogue !is Result.Failure ||
                    catalogue.diagnostics.none { it.code == "PRESENTATION_PIN_NOT_INSTALLED" },
                "The local standalone Presentation application is required.",
            )
            val ref = checkNotNull(success(catalogue).items.single().presentationBoard)
            val view = success(client.openView(ref, id = "turntable", playback = true))
            val snapshot = checkNotNull(view.playback)
            assertEquals(240L, snapshot.tick)
            assertEquals(PresentationPlaybackState.PAUSED, snapshot.state)
            assertEquals("127.0.0.1", view.viewUri.host)
            val missing = assertInstanceOf(Result.Failure::class.java, client.openView(ref, "missing", playback = true))
            assertEquals("creative.storyboard-entry-time", missing.diagnostics.single().code)
        }
    }

    @Test
    fun keepsBoardEntryPlaybackAndReceiptSelectionsAcrossTheCreativeServices() {
        val workspace = reviewWorkspace()
        val fixture = AtelierProvider(workspace)
        val target = TargetRef(workspace, ":", "visualization", "sarga", "atelier-graph", SourceDialect.KOTLIN)
        val native = fixture.receipt.copy(ownerKind = StoryboardReceiptOwner.SDK, receiptId = "turntable-frame")
        val savedFrame =
            ArtefactRef(
                workspace.root.resolve("build/turntable.png"),
                "png",
                native.digest,
                target,
                "render",
                null,
                receiptId = native.receiptId,
            )
        val boards = checkNotNull(StoryboardService(provider = fixture).presentation)
        val artefacts =
            ArtefactService(presentationReceipts = fixture, sdkReceipts = { selected, receipt ->
                assertEquals(target, selected)
                assertEquals(native, receipt)
                Result.success(savedFrame)
            })
        val client =
            PresentationCreativeClient(boards, MediaService(presentation = boards, artefacts = artefacts), artefacts)
        val discovered = checkNotNull(success(client.boards(workspace, null)).items.single().presentationBoard)
        val current = checkNotNull(success(client.board(discovered)).presentationBoard)
        assertEquals("turntable", success(client.shot(current, "turntable")).id)
        assertEquals("turntable", success(client.shotAt(current, Duration.ofSeconds(1))).id)
        assertEquals("port-2", success(client.timeline(PresentationTimelineQuery(fixture.timing))).items.next)
        assertEquals("turntable", success(client.openView(current, "turntable", playback = false)).board.entryId)
        assertEquals(null, success(client.openView(current, null, playback = false)).board.entryId)

        val selected = current.copy(entryId = "turntable")
        assertEquals("turntable", success(client.openView(selected, "turntable", playback = false)).board.entryId)
        val live = checkNotNull(success(client.openView(selected, null, playback = true)).playback)
        assertEquals(240L, live.tick)
        assertEquals(
            live,
            success(
                client.controlPlayback(PresentationPlaybackRequest(live.ref, PresentationPlaybackCommand.Snapshot)),
            ),
        )
        assertEquals(0L, success(client.openView(current, null, playback = true)).playback?.tick)
        assertFailure("creative.storyboard-view-selection", client.openView(current, "", playback = true))
        assertFailure("creative.storyboard-entry-time", client.openView(current, "missing", playback = true))
        fixture.timelineMode = "repeat"
        assertFailure("creative.storyboard-timeline", client.openView(current, "missing", playback = true))
        fixture.timelineMode = "changed"
        assertFailure("creative.storyboard-timeline", client.openView(current, "turntable", playback = true))
        fixture.timelineMode = "failure"
        assertFailure("STORYBOARD_TIMING_STALE", client.openView(current, "turntable", playback = true))
        fixture.timed = false
        assertFailure("creative.storyboard-static", client.openView(current, "turntable", playback = true))
        val expired = current.copy(session = current.session.copy(hostGeneration = "previous-host"))
        assertFailure("storyboard.presentation-scope", client.openView(expired, null, playback = false))

        val plan = success(client.exportPlan(fixture.exportSelection))
        val approval = ActionGrant(workspace, "export-animatic", true, plan.planRevision, "Export Atelier review")
        val review = PresentationExportReview(plan, approval)
        val rejected = client.export(review.copy(grant = approval.copy(selectionFingerprint = "earlier-export")))
        rejected.events().use { assertFailure("storyboard.unapproved", checkNotNull(it.toList().last().terminal)) }
        client
            .export(
                review,
            ).events()
            .use { assertEquals(fixture.receipt, success(checkNotNull(it.toList().last().terminal))) }

        val query = StoryboardReceiptQuery(workspace, fixture.receipt)
        assertEquals(StoryboardReceiptOutput.Presentation(fixture.saved), success(client.openReceipt(query)))
        assertFailure(
            "PRESENTATION_RECEIPT_STALE",
            client.openReceipt(query.copy(ref = fixture.receipt.copy(digest = "f".repeat(64)))),
        )
        val sdk = success(client.openReceipt(StoryboardReceiptQuery(workspace, native, target)))
        assertEquals(StoryboardReceiptOutput.Sdk(savedFrame.copy(storyboardReceipt = native)), sdk)
    }

    private fun assertFailure(
        code: String,
        result: Result<*>,
    ) {
        assertEquals(code, assertInstanceOf(Result.Failure::class.java, result).diagnostics.single().code)
    }

    private class AtelierProvider(
        private val workspace: WorkspaceRef,
    ) : PresentationStoryboardAccess {
        private val document = workspace.root.resolve("src/main/storyboards/atelier/storyboard.yaml")
        private val source = Files.readAllBytes(Path.of(document))
        private val digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(source))
        private val session = PresentationSessionRef(workspace, "0.1.0", "a".repeat(64), "atelier-host")
        private val catalogue = PresentationBoardRef(session, "atelier/visualization/ring-review/1.0", "catalogue-v1")
        private val board = catalogue.copy(boardRevision = digest, sourceDigest = digest)
        private val clock = StoryboardClock(240, 0)
        private val interval = StoryboardTickRange(0, 360)
        private val clips =
            listOf(
                PresentationTimelineItem.Entry("hero", StoryboardTickRange(0, 240)),
                PresentationTimelineItem.Entry("turntable", StoryboardTickRange(240, 360)),
            )
        private val artefact = ArtefactRef(document, "yaml", digest, null, null, null)
        private val shots =
            clips.mapIndexed { index, clip ->
                StoryboardShot(
                    clip.entryId,
                    clip.entryId,
                    index,
                    null,
                    null,
                    emptyList(),
                    emptyList(),
                    emptyList(),
                    null,
                )
            }
        val timing = PresentationTimingSelection(board, "c".repeat(64))
        val exportSelection =
            PresentationExportSelection(
                timing,
                digest,
                interval,
                PresentationExportEncoding("mp4", "av1", 1920, 1080, 24, 1, null, null),
                "build/presentation/ring-review.mp4",
            )
        val receipt =
            PresentationReceiptRef(StoryboardReceiptOwner.PRESENTATION, workspace.root, "ring-review-animatic", digest)
        val saved = PresentationReceiptView(receipt, URI("http://127.0.0.1:14328/output/atelier"), "current")
        var timelineMode = "current"
        var timed = true
        private var playback: PresentationPlaybackSnapshot? = null

        override fun boards(
            workspace: WorkspaceRef,
            cursor: String?,
        ) = Result.success(Page(listOf(view(catalogue, null)), null, catalogue.catalogueRevision))

        override fun open(board: PresentationBoardRef): Result<StoryboardView> {
            val selected = this.board.copy(entryId = board.entryId)
            return Result.success(view(selected, timing.takeIf { timed && board.entryId == null }))
        }

        override fun resolveTimeline(query: PresentationTimelineQuery): Result<PresentationTimeline> {
            if (timelineMode == "failure") return failure("STORYBOARD_TIMING_STALE")
            val first = query.cursor == null
            val revision = if (!first && timelineMode == "changed") "later-timeline" else "timing-v1"
            val next = if (first || timelineMode == "repeat") "port-2" else null
            val page = Page<PresentationTimelineItem>(listOf(clips[if (first) 0 else 1]), next, revision)
            return Result.success(PresentationTimeline(query.selection, digest, clock, interval, query.window, page))
        }

        override fun openView(selection: PresentationViewSelection): Result<PresentationViewRef> {
            val snapshot =
                selection.timelineDigest?.let {
                    PresentationPlaybackSnapshot(
                        PresentationPlaybackRef(selection.board, it, "atelier-playback"),
                        "1:paused",
                        PresentationPlaybackState.PAUSED,
                        clock,
                        interval,
                        selection.startTick ?: 0,
                        null,
                        0,
                        emptyList(),
                    )
                }
            playback = snapshot
            return Result.success(PresentationViewRef(saved.viewUri!!, selection.board, snapshot))
        }

        override fun controlPlayback(request: PresentationPlaybackRequest) = Result.success(checkNotNull(playback))

        override fun openReceipt(
            workspace: WorkspaceRef,
            ref: PresentationReceiptRef,
        ) = if (this.workspace == workspace &&
            receipt == ref
        ) {
            Result.success(saved)
        } else {
            failure("PRESENTATION_RECEIPT_STALE")
        }

        override fun exportPlan(selection: PresentationExportSelection): Result<PresentationExportPlan> {
            assertEquals(exportSelection, selection)
            return Result.success(
                PresentationExportPlan(selection, "review", "atelier-v1", digest, selection.destination, null, clock),
            )
        }

        override fun export(review: PresentationExportReview) =
            object : Operation<PresentationReceiptRef> {
                override val id = "atelier-export"

                override fun events() =
                    Stream.of(
                        OperationEvent(
                            id,
                            1,
                            "export",
                            OperationPhase.COMPLETED,
                            100,
                            emptyList(),
                            emptyList(),
                            Result.success(receipt),
                        ),
                    )

                override fun cancel(): Result<Unit> = Result.success(Unit)
            }

        override fun nativeBindings(board: PresentationBoardRef): Result<Map<String, BoardCutBinding>> =
            error("Unexpected native binding request")

        private fun view(
            ref: PresentationBoardRef,
            selection: PresentationTimingSelection?,
        ) = StoryboardView(
            artefact,
            "Ring lighting review",
            digest,
            shots,
            emptyList(),
            presentationBoard = ref,
            presentationTiming = selection,
        )

        private fun failure(code: String) =
            Result.failure(listOf(Diagnostic(code, "error", "Refresh the reviewed media.", null, null, null)))
    }

    private fun reviewWorkspace(): WorkspaceRef {
        val root = temp.toRealPath()
        val path = Files.createDirectories(root.resolve("src/main/storyboards/atelier"))
        Files.writeString(
            path.parent.resolve("library.yaml"),
            """
            schemaVersion: 2
            library: {id: atelier, title: Atelier}
            modules:
              - {id: visualization, title: Visualization}
            boards:
              - moduleId: visualization
                id: ring-review
                version: "1.0"
                title: Ring lighting review
                subject: {namespace: atelier, id: ring-review, version: "1.0"}
                type: technical-design
                aspect: design
                document: atelier/storyboard.yaml
            """.trimIndent(),
        )
        Files.writeString(
            path.resolve("storyboard.yaml"),
            """
            schemaVersion: 3
            metadata: {id: ring-review}
            panels:
              - {id: hero, caption: Establish the hero key light}
              - {id: turntable, caption: Check the highlight across the shoulders}
            timing:
              mode: timed
              ticksPerSecond: 240
              holds:
                - {panel: hero, seconds: "1/1"}
                - {panel: turntable, seconds: "1/2"}
            """.trimIndent(),
        )
        return WorkspaceRef("atelier-review", root.toUri(), 1)
    }

    private fun <T> success(result: Result<T>): T =
        when (result) {
            is Result.Success -> result.value
            is Result.Failure -> error(result.diagnostics.joinToString { "${it.code}: ${it.message}" })
        }
}
