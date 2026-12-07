package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildReceiptEvidence
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DiagnosticLocation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaFrameOutcome
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaRange
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaTimebase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Range
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RenderResult
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SavedMediaFrame
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SavedStoryboardPreview
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceSpan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardClock
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardCuePosition
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardGroup
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardIdentity
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardPreviewContent
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardShot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardTickRange
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardTiming
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardTimingSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.TestFactory
import java.net.URI
import java.time.Duration

/**
 * Exercises the adapter against typed SDK records. No SDK call or native tool is
 * needed for the editor to format, filter, and retain an already-read record.
 */
internal class IntellijRetainedEvidenceMatrixTest {
    private val workspace = WorkspaceRef("course", URI("file:///course/"), 9)
    private val target = TargetRef(workspace, ":course", "course", "installed", "course-r9", SourceDialect.KOTLIN)
    private val source = workspace.root.resolve("boards/Arrival.sarga")
    private val span = SourceSpan(source, 9, Range(23, 31), "arrival-source")
    private val boardRef = ref("boards/Arrival.sarga", "sarga.storyboard", "arrival").copy(source = span)
    private val frame = ref("build/arrival/frame-0008.png", "png", "arrival-frame-8")
    private val animatic = ref("build/arrival/animatic", "unreal.storyboard.media", "arrival-animatic")
    private val log = ref("build/logs/arrival.log", "log", "arrival-log")
    private val cue = StoryboardCuePosition("door-opens", "sound", 20, 3)
    private val shot =
        StoryboardShot(
            "entrance",
            "Enter the courtyard",
            1,
            Duration.ofSeconds(1),
            Duration.ofSeconds(2),
            listOf("Use the reverse angle"),
            listOf("door-opens"),
            listOf(frame),
            span,
            cueTiming = listOf("Cue placement · sound"),
            resolvedRange = StoryboardTickRange(8, 24),
            resolvedCues = listOf(cue),
            panelId = "courtyard",
            notes = mapOf("Camera" to "Wide"),
            dialogueLinkIds = listOf("watch-the-door"),
        )
    private val identity =
        StoryboardIdentity(
            "arrival",
            "animatic",
            "course",
            "course-boards",
            "authored",
            source,
            "board-src",
            "timeline",
            "profile",
        )
    private val timing =
        StoryboardTiming(
            StoryboardTimingSelection("arrival", "board-r9", "edit-r3", "review", "profile-r2", "profile", "board-src"),
            StoryboardClock(24, 8),
        )
    private val board =
        StoryboardView(
            boardRef,
            "Arrival",
            "board-r9",
            listOf(shot.copy(id = "departure", title = "Leave the courtyard", position = 2), shot),
            listOf(animatic),
            groups =
                listOf(
                    StoryboardGroup("act-1", "Arrival Act", null, listOf("entrance"), "Establish the courtyard."),
                ),
            sdkIdentity = identity,
            timing = timing,
            description = "The courier arrives.",
        )

    @TestFactory
    fun storyboardSummaryPreservesEachAuthoredAndResolvedField(): List<DynamicTest> {
        val fields =
            listOf(
                "description" to "The courier arrives.",
                "workspace" to "Project · ${workspace.root}",
                "target" to "Owner · :course · course",
                "identity" to "Board · arrival",
                "kind" to "Type · animatic",
                "subject" to "Subject · course",
                "library" to "Library · course-boards",
                "source kind" to "Origin · authored",
                "authored URI" to "Source · $source",
                "timebase" to "Clock · 24 ticks per second · origin 8",
                "reading group" to "Arrival Act · act-1 · entrance",
                "group description" to "Establish the courtyard.",
                "shot leading line" to "Enter the courtyard · entrance · Reading order 1",
                "panel link" to "Panel · courtyard",
                "authored start" to "Start · PT1S",
                "authored hold" to "Hold · PT2S",
                "resolved half-open range" to "Ticks 8 to 24 (exclusive)",
                "editorial note" to "Camera · Wide",
                "camera annotation" to "Use the reverse angle",
                "dialogue link" to "Dialogue · watch-the-door",
                "authored cue" to "Cue · door-opens",
                "cue placement" to "Cue placement · sound",
                "resolved cue" to "door-opens · sound · tick 20",
                "linked frame receipt" to "Linked media · png · arrival-frame-8",
                "published animation bundle" to "${animatic.format} · ${animatic.identity} · ${animatic.uri}",
            )
        return fields.map { (field, expected) ->
            DynamicTest.dynamicTest(field) { assertTrue(expected in storyboardSummary(board).lineSequence(), expected) }
        } +
            listOf(
                DynamicTest.dynamicTest("SDK order prevails over arrival order") {
                    val summary = storyboardSummary(board)
                    assertTrue(summary.indexOf("Reading order 1") in 0 until summary.indexOf("Reading order 2"))
                },
                DynamicTest.dynamicTest("unresolved board omits the clock and still identifies the owner") {
                    val summary = storyboardSummary(board.copy(timing = timing.copy(clock = null)))
                    assertFalse(summary.contains("Clock · "))
                    assertTrue(summary.contains("Owner · :course · course"))
                },
                DynamicTest.dynamicTest("unowned imported board omits absent provenance") {
                    val summary =
                        storyboardSummary(board.copy(board = boardRef.copy(target = null), sdkIdentity = null))
                    assertFalse(summary.contains("Owner · "))
                    assertFalse(summary.contains("Board · "))
                    assertTrue(summary.contains("Panel · courtyard"))
                },
                DynamicTest.dynamicTest("old board without an authoring library preserves the other identity fields") {
                    val summary =
                        storyboardSummary(board.copy(sdkIdentity = identity.copy(library = null, source = null)))
                    assertFalse(summary.contains("Library · "))
                    assertTrue(summary.contains("Board · arrival"))
                    assertTrue(summary.contains("Source · $source"))
                },
                DynamicTest.dynamicTest("legacy frame without a receipt prints its exact URI") {
                    val child = shot.copy(media = listOf(frame.copy(receiptId = null)))
                    assertTrue(
                        storyboardSummary(
                            board.copy(shots = listOf(child)),
                        ).contains("Linked media · png · ${frame.uri}"),
                    )
                },
                DynamicTest.dynamicTest("empty shot details do not inherit another shot's authored ranges") {
                    val child = StoryboardShot("cut", "Cut", 3, null, null, emptyList(), emptyList(), emptyList(), null)
                    val lines = storyboardSummary(board.copy(shots = listOf(child))).lines()
                    assertEquals(
                        listOf("Cut · cut · Reading order 3"),
                        lines
                            .dropWhile {
                                !it.startsWith("Cut ·")
                            }.filter(String::isNotBlank),
                    )
                },
            )
    }

    @TestFactory
    fun storyboardAttachmentsNeverBorrowEvidenceFromAnotherShotOrRevision(): List<DynamicTest> {
        val pin = preview(frame, shot.id)
        val current = shot.copy(savedPreviews = listOf(pin))
        val selected = board.copy(shots = listOf(current), savedPreviews = listOf(preview(animatic, null)))
        val alternatives =
            mapOf(
                "stale availability" to pin.copy(availability = "stale"),
                "unreported availability" to pin.copy(availability = "unknown"),
                "wrong board revision" to pin.copy(boardRevision = "board-r8"),
                "wrong board identity" to pin.copy(boardId = "departure"),
                "different shot" to pin.copy(shotId = "departure"),
                "unscoped shot identity" to pin.copy(shotId = null),
                "different saved digest" to pin.copy(content = pin.content.copy(digest = "another-frame")),
                "different local URI" to pin.copy(content = pin.content.copy(uri = animatic.uri)),
                "different native format" to pin.copy(content = pin.content.copy(format = "wav")),
                "different receipt id" to pin.copy(content = pin.content.copy(receiptId = "departure-frame")),
                "missing receipt id" to pin.copy(content = pin.content.copy(receiptId = null)),
            )
        return alternatives.map { (name, different) ->
            DynamicTest.dynamicTest(name) {
                val changed = current.copy(savedPreviews = listOf(different))
                val view = selected.copy(shots = listOf(changed))
                assertTrue(IntellijStoryboardPlayback.attachments(view, changed).isEmpty())
                assertEquals(listOf(animatic), IntellijStoryboardPlayback.attachments(view, null).map { it.source })
            }
        } +
            listOf(
                DynamicTest.dynamicTest("selected shot sees its own verified frame") {
                    assertEquals(
                        listOf(frame),
                        IntellijStoryboardPlayback.attachments(selected, current).map { it.source },
                    )
                },
                DynamicTest.dynamicTest("whole board keeps both the whole animation and the shot still") {
                    assertEquals(
                        listOf(animatic, frame),
                        IntellijStoryboardPlayback.attachments(selected, null).map { it.source },
                    )
                },
                DynamicTest.dynamicTest("legacy missing format still requires URI, digest and receipt") {
                    val legacy =
                        current.copy(
                            savedPreviews = listOf(pin.copy(content = pin.content.copy(format = null))),
                        )
                    assertEquals(
                        listOf(frame),
                        IntellijStoryboardPlayback.attachments(selected, legacy).map { it.source },
                    )
                },
                DynamicTest.dynamicTest("timing identifies boards published before SDK identity was available") {
                    assertEquals(
                        listOf(
                            frame,
                        ),
                        IntellijStoryboardPlayback.attachments(selected.copy(sdkIdentity = null), current).map {
                            it.source
                        },
                    )
                },
                DynamicTest.dynamicTest("absent board identity cannot select media from a different board") {
                    assertTrue(
                        IntellijStoryboardPlayback
                            .attachments(
                                selected.copy(sdkIdentity = null, timing = null),
                                current,
                            ).isEmpty(),
                    )
                },
                DynamicTest.dynamicTest("repeated identical pointers do not duplicate the whole-board media list") {
                    val repeats = selected.copy(shots = listOf(current.copy(savedPreviews = listOf(pin, pin))))
                    assertEquals(
                        listOf(animatic, frame),
                        IntellijStoryboardPlayback.attachments(repeats, null).map { it.source },
                    )
                },
                DynamicTest.dynamicTest("matching URI alone cannot associate a replacement frame with the old board") {
                    val replaced = current.copy(media = listOf(frame.copy(identity = "replacement"), frame))
                    assertEquals(
                        listOf(frame),
                        IntellijStoryboardPlayback.attachments(selected, replaced).map { it.source },
                    )
                },
            )
    }

    @TestFactory
    fun renderReceiptsRetainPriorOutcomesAcrossEveryTerminalState(): List<DynamicTest> {
        val expectedRanges =
            listOf(
                MediaRange("frames", -2, 0) to "-2–-1",
                MediaRange("frames", 0, 1) to "0–0",
                MediaRange("frames", 8, 11) to "8–10",
            )
        val terminal = listOf(OperationPhase.COMPLETED, OperationPhase.FAILED, OperationPhase.CANCELLED)
        val input = MediaRequest(target, boardRef, "main", null, null, null, null)
        val missing = MediaRange("frames", 12, 13)
        val warning = Diagnostic("FRAME_MISSING", "warning", "Unpublished frame 12.", null, null, log)
        return terminal.flatMap { completion ->
            expectedRanges.flatMap { (range, label) ->
                listOf("produced", "reused").map { status ->
                    DynamicTest.dynamicTest("${completion.name.lowercase()} retains $status interval $label") {
                        val evidence = IntellijRenderEvidence()
                        val earlier =
                            RenderResult(
                                input,
                                listOf(frame),
                                emptyList(),
                                emptyList(),
                                listOf(MediaFrameOutcome(range, status, frame, emptyList())),
                            )
                        val later =
                            RenderResult(
                                input,
                                emptyList(),
                                listOf(12),
                                listOf(warning),
                                listOf(MediaFrameOutcome(missing, "missing", null, listOf(warning))),
                            )
                        val progress = if (status == "reused") OperationPhase.REUSED else OperationPhase.RUNNING
                        evidence.progress(
                            SargaProgress(
                                "frames",
                                50,
                                listOf(frame),
                                emptyList(),
                                wireJson.toJsonTree(earlier),
                                progress,
                            ),
                        )
                        evidence.record(later)
                        evidence.finish(completion)
                        val result = evidence.snapshot(input.source)
                        val finalPhase =
                            if (completion == OperationPhase.COMPLETED &&
                                progress == OperationPhase.REUSED
                            ) {
                                progress
                            } else {
                                completion
                            }
                        assertEquals(listOf(frame), result.receipts.map { it.ref })
                        assertEquals(status, result.receipts.single().metadata["producedOrReused"])
                        assertTrue(result.summary.contains("$label · $status, 12–12 · missing"))
                        assertTrue(result.summary.contains("Operation status  ${finalPhase.name.lowercase()}"))
                        assertTrue(result.summary.contains("Missing frame ordinals  12"))
                        assertEquals(1, result.summary.lines().count { it.contains("FRAME_MISSING") })
                    }
                }
            }
        }
    }

    @TestFactory
    fun receiptDescriptionPreservesEvidenceWithoutDuplicatingAuthoredSourcesAndInputs(): List<DynamicTest> {
        val input = ref("Content/Props/Beacon.fbx", "fbx", "beacon-source")
        val producerSource = workspace.root.resolve("pipeline/Beacon.sarga")
        val evidence =
            BuildReceiptEvidence(
                "import-beacon",
                "unreal-editor",
                1,
                listOf(source, producerSource),
                listOf("project-receipt", "beacon-source"),
                false,
            )
        val receipt = frame.copy(source = span, buildEvidence = evidence, nativeOperationId = "import-operation")
        val problem =
            Diagnostic(
                "MISSING_TEXTURE",
                "warning",
                "Missing beacon texture.",
                null,
                null,
                log,
                sourceLocation = DiagnosticLocation("boards/Arrival.sarga", 9, 3),
                logReferences = listOf(log.uri.toString()),
            )
        val view =
            ArtefactView(
                receipt,
                mapOf("availability" to "current"),
                listOf(input),
                emptyList(),
                "Verified by Unreal import",
                false,
                listOf(problem),
                sources = listOf(source),
                dependencyReceiptIds = listOf("beacon-source"),
            )
        val expected =
            listOf(
                "availability  current",
                "Receipt · arrival-frame-8",
                "Operation · import-operation",
                "Stage · import-beacon",
                "Toolchain · unreal-editor",
                "Source · $source",
                "Source · $producerSource",
                "Input receipt · project-receipt",
                "Input receipt · beacon-source",
                "At boards/Arrival.sarga:9:3",
                "Native log · ${log.uri}",
                "Log receipt · ${log.uri}",
                "Verified by Unreal import",
            )
        return expected.map { line ->
            DynamicTest.dynamicTest(line) {
                assertEquals(1, IntellijEvidenceViews.describeReceipt(view).lines().count { it == line })
            }
        } +
            listOf(
                DynamicTest.dynamicTest("reconstructed receipt reports its digest without invented native provenance") {
                    val minimal =
                        ArtefactView(
                            frame.copy(receiptId = null),
                            emptyMap(),
                            emptyList(),
                            emptyList(),
                            null,
                            false,
                            emptyList(),
                        )
                    assertEquals(
                        listOf("png · ${frame.identity}", frame.uri.toString()),
                        IntellijEvidenceViews.describeReceipt(minimal).lines().filter(String::isNotBlank),
                    )
                },
                DynamicTest.dynamicTest("diagnostic with no column keeps the original line") {
                    val noColumn = problem.copy(sourceLocation = DiagnosticLocation("boards/Arrival.sarga", 9, null))
                    assertTrue(
                        "At boards/Arrival.sarga:9" in
                            IntellijEvidenceViews.describeReceipt(view.copy(diagnostics = listOf(noColumn))).lines(),
                    )
                },
                DynamicTest.dynamicTest("diagnostic with no position still identifies its authored file") {
                    val fileOnly = problem.copy(sourceLocation = DiagnosticLocation("boards/Arrival.sarga", null, null))
                    assertTrue(
                        "At boards/Arrival.sarga" in
                            IntellijEvidenceViews.describeReceipt(view.copy(diagnostics = listOf(fileOnly))).lines(),
                    )
                },
            )
    }

    @TestFactory
    fun frameTracksConvertOnlyWithTheReviewedStoryboardClock(): List<DynamicTest> {
        val frameRange = MediaRange("frames", 0, 120)
        val media = MediaRequest(target, animatic, "beauty", null, null, null, null, profile = "unreal-editor")

        data class Track(
            val name: String,
            val period: MediaTimebase,
            val expected: List<Long>,
        )
        val tracks =
            listOf(
                Track("film 24 fps", MediaTimebase("arrival-edit", "frames", 1, 24), listOf(0, 0, 12, 24, 48)),
                Track("animation 30 fps", MediaTimebase("arrival-edit", "frames", 1, 30), listOf(0, 0, 15, 30, 60)),
                Track(
                    "rational 24000/1001 fps",
                    MediaTimebase("arrival-edit", "frames", 1001, 24000),
                    listOf(0, 0, 11, 23, 47),
                ),
            )
        return tracks.flatMap { (name, period, expected) ->
            val clock = checkNotNull(IntellijPlaybackClock.create(period, listOf(frameRange)))
            val source = IntellijStoryboardFrameSource(media, clock, "scene-colour", 8, 120)
            listOf(8L, 9L, 68L, 128L, 248L).zip(expected).map { (tick, frame) ->
                DynamicTest.dynamicTest("$name at authored tick $tick") {
                    assertEquals(frame, source.timelinePosition(tick, 8, 120))
                    assertEquals(SavedMediaFrame("beauty", "unreal-editor", frame, "scene-colour"), source.frame(frame))
                }
            } +
                listOf(
                    DynamicTest.dynamicTest("$name rejects a different origin") {
                        assertNull(source.timelinePosition(128, 9, 120))
                    },
                    DynamicTest.dynamicTest("$name rejects a different rate") {
                        assertNull(source.timelinePosition(128, 8, 121))
                    },
                    DynamicTest.dynamicTest("$name has no timeline conversion without an SDK binding") {
                        val unbound = IntellijStoryboardFrameSource(media, clock, "scene-colour", null, null)
                        assertNull(unbound.timelinePosition(128, 8, 120))
                    },
                    DynamicTest.dynamicTest("$name does not use a zero rate even when the pin matches") {
                        val unavailable = IntellijStoryboardFrameSource(media, clock, "scene-colour", 8, 0)
                        assertNull(unavailable.timelinePosition(128, 8, 0))
                    },
                )
        }
    }

    private fun preview(
        ref: ArtefactRef,
        shotId: String?,
    ) = SavedStoryboardPreview(
        "arrival",
        "board-r9",
        "preview-r9",
        shotId,
        listOf(source),
        StoryboardPreviewContent(ref.uri, ref.identity, ref.receiptId, ref.format),
        "board-src",
        "review",
        "profile-r2",
        emptyMap(),
        "playback-r9",
        "current",
    )

    private fun ref(
        path: String,
        format: String,
        receipt: String,
    ) = ArtefactRef(workspace.root.resolve(path), format, "$receipt-digest", target, "arrival", null, receipt)
}
