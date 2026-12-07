package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CapabilitySet
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaHandoffPlan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaHandoffSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaHandoffTool
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaRange
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaReview
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaTimebase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ReviewedMediaHandoff
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SavedMediaFrame
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SavedStoryboardPreview
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardClock
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardCuePosition
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardPreviewContent
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardShot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardTickRange
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardTiming
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardTimingSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.service
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.wm.ToolWindow
import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.UIUtil
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.future.await
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.ImageIO
import javax.sound.sampled.AudioFileFormat
import javax.sound.sampled.AudioFormat
import javax.sound.sampled.AudioInputStream
import javax.sound.sampled.AudioSystem
import javax.swing.ImageIcon
import javax.swing.JButton
import javax.swing.JSlider

internal class IntellijTimelineFrameReplyTest : IntellijNativeReplyTestCase() {
    private val controls get() = IntellijStoryboardPlayback(requests, project.service<IntellijEvidenceViews>())
    private val timebase = MediaTimebase("arrival-frame-clock", "frames", 1, 24)
    private val key =
        StoryboardTimingSelection("arrival", "board-r9", "timeline", "editor", "profile-r9", "profile", "source")
    private val intervals = listOf(MediaRange("frames", 0, 2), MediaRange("frames", 3, 5))
    private val clockSettings =
        mapOf(
            "sequenceClockOrigin" to "96",
            "sequenceClockRate" to "48",
            "productId" to "arrival",
        )
    private val refused = Diagnostic("STALE_FRAME", "error", "Publish a new frame for Arrival.", null, null, null)

    fun testResolvedTimelineCachesAFrameAcrossAdjacentTicksAndRefusesAnUnpublishedFrameInAGap() =
        withTimeline { fixture, window ->
            fixture.lookup()
            val first = fixture.frame(0)
            fixture.frameReply(0, first)
            fixture.open()
            fixture.awaitFrame(window, 0, first)
            fixture.seek(window, 97)
            fixture.awaitFrame(window, 0, first)
            fixture.seek(window, 100)
            awaitStatus(window, "Beacon arrives · No saved frame at tick 100")
            assertNull(image(window).icon)
            val later = fixture.frame(3)
            fixture.frameReply(3, later)
            fixture.seek(window, 102)
            fixture.awaitFrame(window, 3, later)
            fixture.seek(window, 103)
            fixture.awaitFrame(window, 3, later)
        }

    fun testFrameTimelineRequiresItsPublishedClockOriginAndRate() =
        withTimeline { fixture, window ->
            val alternatives =
                listOf(
                    clockSettings + ("sequenceClockOrigin" to "97"),
                    clockSettings + ("sequenceClockRate" to "24"),
                    clockSettings - "sequenceClockOrigin",
                    clockSettings - "sequenceClockRate",
                    clockSettings + ("sequenceClockRate" to "invalid"),
                )
            for (settings in alternatives) {
                fixture.lookup(fixture.track.copy(settings = settings))
                fixture.open()
                awaitStatus(window, "Beacon arrives · No saved frame at tick 96")
                assertNull(image(window).icon)
            }
        }

    fun testTimelineFallsBackToARealCoverWhenTheSdkHasNoCompatibleTrackAndKeepsThatCoverOnSeek() =
        withTimeline { fixture, window ->
            val cover = fixture.frame(8)
            val board = fixture.board.copy(shots = listOf(fixture.shot.copy(media = listOf(fixture.bundle, cover))))
            val alternatives =
                listOf(
                    fixture.track.copy(metadata = emptyMap()),
                    fixture.track.copy(profile = "another-profile"),
                    fixture.track.copy(metadata = fixture.track.metadata + ("mediaAvailability" to "stale")),
                )
            for (rejected in alternatives) {
                fixture.lookup(rejected)
                fixture.open(board)
                awaitStatus(window, "Beacon arrives · entry")
                assertEquals(Path.of(cover.uri).toString(), (image(window).icon as ImageIcon).description)
                fixture.seek(window, 97)
                awaitStatus(window, "Beacon arrives · entry")
                assertEquals(Path.of(cover.uri).toString(), (image(window).icon as ImageIcon).description)
            }
        }

    fun testTimelineUsesTheSavedPinTimebaseAndRangesWhenTheSdkReopensAnOlderMediaReceipt() =
        withTimeline { fixture, window ->
            val first = fixture.frame(0)
            fixture.lookup(fixture.track.copy(timebase = null, availableRanges = emptyList()))
            fixture.frameReply(0, first)
            fixture.open()
            fixture.awaitFrame(window, 0, first)
            fixture.seek(window, 100)
            awaitStatus(window, "Beacon arrives · No saved frame at tick 100")
            assertNull(image(window).icon)
        }

    fun testBlenderTimelineUsesTheExactProductOrdinalAndKeepsTheNextFrameDiagnostic() =
        withTimeline(format = "sarga.blender.rendered-frame-files") { fixture, window ->
            val first = fixture.frame(0)
            fixture.lookup()
            fixture.frameReply(0, first)
            fixture.open()
            fixture.awaitFrame(window, 0, first)
            fixture.frameReply(1, null, listOf(refused))
            fixture.seek(window, 98)
            awaitStatus(window, refused.description())
            assertNull(image(window).icon)
            fixture.frameReply(3, first)
            fixture.seek(window, 103)
            fixture.awaitFrame(window, 3, first)
        }

    fun testSeparateShotWithoutAPreviewClearsTheOldFrameAndShowsPublishedCueEvidence() =
        withTimeline { fixture, window ->
            val cut =
                fixture.shot.copy(
                    id = "fade",
                    title = "Fade out",
                    position = 1,
                    media = emptyList(),
                    savedPreviews = emptyList(),
                    resolvedRange = StoryboardTickRange(108, 110),
                    resolvedCues = listOf(StoryboardCuePosition("fade", "music", 108, 2)),
                )
            val board = fixture.board.copy(shots = listOf(fixture.shot, cut))
            val first = fixture.frame(0)
            fixture.lookup()
            fixture.frameReply(0, first)
            fixture.open(board)
            fixture.awaitFrame(window, 0, first)
            fixture.seek(window, 105)
            awaitStatus(window, "Ticks 105 unavailable")
            assertNull(image(window).icon)
            fixture.seek(window, 108)
            awaitStatus(window, "Fade out · fade · No current preview")
            assertNull(image(window).icon)
            assertTrue(evidenceText(window, "Arrival Timeline").contains("music · fade · tick 108"))
            fixture.seek(window, 96)
            fixture.awaitFrame(window, 0, first)
        }

    fun testTimelineChecksThatEachFrameIsInsideItsBundleAndStillHasTheReviewedDigest() =
        withTimeline { fixture, window ->
            fixture.lookup()
            val wrongDigest = fixture.frame(0).copy(identity = "superseded-image-sha")
            fixture.frameReply(0, wrongDigest)
            fixture.open()
            awaitStatus(window, "Frame 0 failed its saved image digest check.")
            assertNull(image(window).icon)
            val outside = fixture.externalFrame()
            fixture.frameReply(1, outside)
            fixture.seek(window, 98)
            awaitStatus(window, "The saved frame is outside its verified bundle.")
            assertNull(image(window).icon)
            val accepted = fixture.frame(3)
            fixture.frameReply(3, accepted)
            fixture.seek(window, 102)
            fixture.awaitFrame(window, 3, accepted)
        }

    fun testTimelineRejectsFramesWithoutTheExactImageReportedByTheReceipt() =
        withTimeline { fixture, window ->
            fixture.lookup()
            fixture.frameReply(0, null)
            fixture.open()
            awaitStatus(window, "Frame 0 has no saved image.")
            assertNull(image(window).icon)
            val valid = fixture.frame(1)
            fixture.frameReply(1, valid, resource = fixture.frame(8).uri)
            fixture.seek(window, 98)
            awaitStatus(window, "Frame 1 has no saved image.")
            assertNull(image(window).icon)
        }

    fun testTimelineUsesTheSelectedEntryTickAfterSortingResolvedShots() =
        withTimeline { fixture, window ->
            val second =
                fixture.shot.copy(
                    id = "fade",
                    title = "Fade out",
                    position = 1,
                    media = emptyList(),
                    savedPreviews = emptyList(),
                    resolvedRange = StoryboardTickRange(108, 110),
                )
            val first = fixture.frame(0)
            val firstShot = fixture.shot.copy(media = fixture.shot.media + first)
            val board = fixture.board.copy(shots = listOf(second, firstShot))
            fixture.open(board, second)
            awaitStatus(window, "Fade out · fade · No current preview")
            assertNull(image(window).icon)
            fixture.seek(window, 96)
            awaitStatus(window, "Beacon arrives · entry")
            assertEquals(Path.of(first.uri).toString(), (image(window).icon as ImageIcon).description)
        }

    fun testOnlyTimebasesWithPublishedFrameIntervalsArePlayable() =
        withTimeline { fixture, window ->
            val missing = fixture.shot.copy(savedPreviews = fixture.shot.savedPreviews.map { it.copy(timebase = null) })
            val noRanges =
                fixture.shot.copy(savedPreviews = fixture.shot.savedPreviews.map { it.copy(ranges = emptyList()) })
            for ((shot, response) in listOf(
                missing to fixture.track.copy(timebase = null),
                noRanges to fixture.track.copy(availableRanges = emptyList()),
                fixture.shot to fixture.track.copy(timebase = timebase.copy(unit = "ticks")),
                fixture.shot to fixture.track.copy(availableRanges = listOf(MediaRange("ticks", 0, 5))),
                fixture.shot to fixture.track.copy(profile = null),
            )) {
                fixture.lookup(response)
                fixture.open(fixture.board.copy(shots = listOf(shot)))
                awaitStatus(window, "Beacon arrives · entry · No current preview")
                assertNull(image(window).icon)
            }
        }

    fun testTimelineKeepsTheReportedProviderFailureWhenTheFrameBundleCannotBeReopened() =
        withTimeline { fixture, window ->
            fixture.lookupFailure(refused)
            fixture.open()
            awaitStatus(window, refused.description())
            assertNull(image(window).icon)
        }

    fun testStoryboardPinsRejectEachUnrelatedRevisionIdentityFormatAndResource() =
        withTimeline { fixture, _ ->
            val preview = fixture.shot.savedPreviews.single()
            val invalid =
                listOf(
                    preview.copy(boardRevision = "previous"),
                    preview.copy(boardId = "another"),
                    preview.copy(shotId = "sibling"),
                    preview.copy(availability = "missing"),
                    preview.copy(content = preview.content.copy(digest = "previous")),
                    preview.copy(content = preview.content.copy(receiptId = "another")),
                    preview.copy(content = preview.content.copy(format = "sarga.unreal.sequence")),
                    preview.copy(content = preview.content.copy(uri = fixture.bundle.uri.resolve("sibling"))),
                )
            for (pin in invalid) {
                val shot = fixture.shot.copy(savedPreviews = listOf(pin))
                val current = fixture.board.copy(shots = listOf(shot))
                assertTrue(IntellijStoryboardPlayback.attachments(current, shot).isEmpty())
                assertTrue(IntellijStoryboardPlayback.attachments(current, null).isEmpty())
            }
            val legacy =
                fixture.shot.copy(
                    savedPreviews =
                        listOf(
                            preview.copy(
                                content = preview.content.copy(format = null),
                            ),
                        ),
                )
            assertEquals(
                fixture.bundle,
                IntellijStoryboardPlayback
                    .attachments(
                        fixture.board.copy(shots = listOf(legacy)),
                        legacy,
                    ).single()
                    .source,
            )
        }

    fun testSavedFrameHandoffUsesTheCurrentlyDisplayedOrdinalAndProviderPin() =
        withTimeline(format = "sarga.blender.rendered-frame-files") { fixture, window ->
            fixture.lookup()
            val tool = MediaHandoffTool("Blender", "fixture-blender", "profile-9")
            fixture.handoff(0, tool)
            val first = fixture.frame(0)
            fixture.frameReply(0, first)
            fixture.openSaved()
            fixture.awaitFrame(window, 0, first)
            val next = fixture.frame(1)
            fixture.frameReply(1, next)
            fixture.seekFrame(window, 1)
            fixture.awaitFrame(window, 1, next)
            val offered = fixture.handoff(1, tool)
            val locator = java.net.URI("sarga://media/arrival/frame-01")
            nativeReply("openMedia", locator) {
                val request = decode<ReviewedMediaHandoff>(it)
                assertEquals(offered, request.plan)
                assertEquals("media.open-native", request.grant.action)
                assertEquals(fixture.bundle.target?.workspace, request.grant.workspace)
            }
            withReview({ note ->
                assertTrue(note.contains("frame ordinal 1 from arrival"))
                assertTrue(note.contains("Blender (fixture-blender)"))
                Messages.YES
            }) {
                fixture.openButton(window).doClick(0)
                interact(10_000) {
                    withTimeout(8_000) {
                        while (withContext(Dispatchers.EDT) {
                                window.contentManager.selectedContent?.displayName
                            } != "Native Media"
                        ) {
                            delay(15)
                        }
                    }
                }
            }
            assertEquals("Blender\n$locator", evidenceText(window, "Native Media"))
        }

    fun testSavedFrameHandoffPreservesTheCurrentFrameWhenThePinnedToolChanges() =
        withTimeline(format = "sarga.blender.rendered-frame-files") { fixture, window ->
            fixture.lookup()
            val tool = MediaHandoffTool("Blender", "fixture-blender", "profile-9")
            fixture.handoff(0, tool)
            val first = fixture.frame(0)
            fixture.frameReply(0, first)
            fixture.openSaved()
            fixture.awaitFrame(window, 0, first)
            fixture.handoff(0, tool.copy(revision = "profile-10"))
            fixture.openButton(window).doClick(0)
            awaitStatus(window, "The reviewed native media selection changed. Open the saved result again.")
            assertEquals(Path.of(first.uri).toString(), (image(window).icon as ImageIcon).description)
        }

    fun testNoVerifiedToolHidesTheNativeActionButStillPlaysTheExactFrameBundle() =
        withTimeline(format = "sarga.blender.rendered-frame-files") { fixture, window ->
            val offered = MediaHandoffTool("Blender", "fixture-blender", "profile-9")
            val first = fixture.frame(0)
            for ((tools, currentReview, requirements) in listOf(
                Triple(emptyList(), true, emptyList()),
                Triple(listOf(offered, offered.copy(id = "another")), true, emptyList()),
                Triple(listOf(offered), false, emptyList()),
                Triple(listOf(offered), true, listOf(refused)),
            )) {
                fixture.lookup()
                fixture.handoff(0, offered, tools, currentReview, requirements)
                fixture.frameReply(0, first)
                fixture.openSaved()
                fixture.awaitFrame(window, 0, first)
                val component = checkNotNull(window.contentManager.selectedContent).component
                assertTrue(
                    UIUtil.findComponentsOfType(component, JButton::class.java).none {
                        it.text ==
                            "Open in Native Tool"
                    },
                )
            }
        }

    fun testFrameBundleWithoutAnIntervalUsesStaticEvidenceAndExplainsTheUnavailablePreview() =
        withTimeline { fixture, window ->
            val withoutClock =
                fixture.shot.copy(
                    savedPreviews = fixture.shot.savedPreviews.map { it.copy(timebase = null) },
                )
            val board = fixture.board.copy(shots = listOf(withoutClock))
            for ((diagnostics, explanation) in listOf(
                emptyList<Diagnostic>() to "The saved preview has no verified frame interval.",
                listOf(refused) to refused.description(),
            )) {
                fixture.lookup(fixture.track.copy(timebase = null, diagnostics = diagnostics))
                fixture.openSaved(board)
                assertTrue(evidenceText(window, board.title).contains(explanation))
                assertTrue(evidenceText(window, board.title).contains(checkNotNull(fixture.bundle.receiptId)))
            }
        }

    fun testSavedAudioMontageWithNoTimelineClockStillShowsTheExactRetainedStream() =
        withTimeline { fixture, window ->
            val audio = fixture.audio()
            val authored = fixture.withAudio(audio)
            val board = authored.copy(timing = authored.timing?.copy(clock = null))
            nativeReply(
                "mediaHandoff",
                MediaHandoffPlan(MediaHandoffSelection(audio), "wav", emptyList(), emptyList(), null),
            ) { assertEquals(MediaHandoffSelection(audio), decode<MediaHandoffSelection>(it)) }
            fixture.open(board)
            val note = evidenceText(window, board.title)
            assertTrue(note.contains("Arrival · ${board.revision}"))
            assertTrue(note.contains(audio.uri.toString()))
            val component = checkNotNull(window.contentManager.selectedContent).component
            assertTrue(
                UIUtil.findComponentsOfType(component, JButton::class.java).none {
                    it.text ==
                        "Open in Native Tool"
                },
            )
        }

    fun testSavedAudioPinWithChangedBytesKeepsEditorialEvidenceWithoutOfferingPlayback() =
        withTimeline { fixture, window ->
            val audio = fixture.audio().copy(identity = "superseded-audio")
            val board = fixture.withAudio(audio)
            fixture.openSaved(board)
            val shown = evidenceText(window, board.title)
            assertTrue(shown.contains("Select a saved sheet or a supported media track."))
            assertTrue(shown.contains(audio.uri.toString()))
        }

    fun testSavedAudioNamedByAnotherHostIsReadOnlyAndNeverOffersANativeHandoff() =
        withTimeline { fixture, window ->
            val audio = fixture.audio().copy(uri = java.net.URI("file://remote/course/arrival.wav"))
            val board = fixture.withAudio(audio)
            fixture.openSaved(board)
            val shown = evidenceText(window, board.title)
            assertTrue(shown.contains("Select a saved sheet or a supported media track."))
            assertTrue(shown.contains(audio.uri.toString()))
        }

    fun testRetainedAudioReceiptReopensItsExactVerifiedResourceBeforeOfferingANativeTool() =
        withTimeline { fixture, window ->
            val file = fixture.audio()
            val audio = file.copy(receiptId = "arrival-audio")
            val board = fixture.withAudio(audio)
            nativeReply(
                "preview",
                fixture.track.copy(
                    source = audio,
                    kind = "audio/wav",
                    resource = file.uri,
                    preview = file,
                ),
            ) {
                val query = decode<MediaRequest>(it)
                assertEquals(audio, query.source)
                assertNull(query.savedFrame)
            }
            val selection = MediaHandoffSelection(audio)
            val qualified = MediaHandoffTool("Blender", "audio-review", "tool-r9")
            val plan = MediaHandoffPlan(selection, "wav", listOf(qualified), emptyList(), MediaReview("audio", "r9"))
            nativeReply("mediaHandoff", plan) { assertEquals(selection, decode<MediaHandoffSelection>(it)) }
            fixture.openSaved(board)
            val shown = evidenceText(window, board.title)
            assertTrue(shown.contains(checkNotNull(audio.receiptId)))
            nativeReply("mediaHandoff", plan) { assertEquals(selection, decode<MediaHandoffSelection>(it)) }
            val requested = java.util.concurrent.CompletableFuture<String>()
            withReview({ note ->
                requested.complete(note)
                Messages.NO
            }) {
                fixture.openButton(window).doClick(0)
                val message =
                    interact(10_000) {
                        withTimeout(8_000) { requested.await() }
                    }
                assertTrue(message.contains(audio.uri.toString()))
                assertTrue(message.contains("Blender (audio-review)"))
            }
            assertEquals(shown, evidenceText(window, board.title))
        }

    private fun withTimeline(
        format: String = "unreal.storyboard.media",
        check: (TimelineFixture, ToolWindow) -> Unit,
    ) {
        val root = Files.createTempDirectory("sarga-timeline-").toRealPath()
        try {
            withEvidenceWindow { window -> check(TimelineFixture(root, format), window) }
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    private fun label(
        window: ToolWindow,
        name: String,
    ): JBLabel =
        UIUtil
            .findComponentsOfType(checkNotNull(window.contentManager.selectedContent).component, JBLabel::class.java)
            .single { it.accessibleContext.accessibleName == name }

    private fun image(window: ToolWindow): JBLabel = label(window, "Saved storyboard frame")

    private fun awaitStatus(
        window: ToolWindow,
        expected: String,
    ) {
        interact(10_000) {
            withTimeout(8_000) {
                while (withContext(Dispatchers.EDT) { label(window, "Playback status").text } != expected) delay(15)
            }
        }
        assertEquals(expected, label(window, "Playback status").text)
    }

    private inner class TimelineFixture(
        private val root: Path,
        format: String,
    ) {
        private val bundleDirectory = Files.createDirectory(root.resolve("arrival-frames"))
        private val workspace = WorkspaceRef("course", root.toUri(), 9)
        private val target = TargetRef(workspace, ":course", "storyboard", "sdk", "arrival-graph", SourceDialect.KOTLIN)
        private val source =
            ArtefactRef(
                root.resolve("Arrival.sarga").toUri(),
                "storyboard-source",
                key.sourceDigest,
                target,
                null,
                null,
            )
        val bundle =
            ArtefactRef(bundleDirectory.toUri(), format, "bundle-digest", target, null, null, "arrival-render")
        private val pin =
            SavedStoryboardPreview(
                key.boardId,
                key.boardRevision,
                "entry-01",
                "entry",
                listOf(source.uri),
                StoryboardPreviewContent(bundle.uri, bundle.identity, bundle.receiptId, bundle.format),
                "render-r9",
                key.profileId,
                key.profileRevision,
                emptyMap(),
                "render-operation-r9",
                "current",
                timebase = timebase,
                ranges = intervals,
            )
        val shot =
            StoryboardShot(
                "entry",
                "Beacon arrives",
                0,
                null,
                null,
                emptyList(),
                emptyList(),
                listOf(bundle),
                null,
                resolvedRange = StoryboardTickRange(96, 104),
                savedPreviews = listOf(pin),
            )
        val board =
            StoryboardView(
                source,
                "Arrival",
                key.boardRevision,
                listOf(shot),
                emptyList(),
                timing = StoryboardTiming(key, StoryboardClock(48, 96), "timing-r9"),
            )
        private val base = MediaRequest(target, bundle, null, null, null, null, null)
        val track =
            MediaView(
                bundle,
                null,
                "frame-sequence",
                CapabilitySet(emptySet(), emptyMap(), "sdk"),
                null,
                "24",
                emptyList(),
                emptyList(),
                metadata = mapOf("pass" to "beauty"),
                settings = clockSettings,
                profile = key.profileId,
                timebase = timebase,
                availableRanges = intervals,
            )

        fun open(
            value: StoryboardView = board,
            selected: StoryboardShot? = null,
        ) {
            interact { controls.open(value, selected, chooseMedia = false) }
        }

        fun frame(index: Long): ArtefactRef = frameAt(bundleDirectory.resolve("frame-$index.png"))

        fun openSaved(value: StoryboardView = board) {
            interact { controls.open(value, null, chooseMedia = true) }
        }

        fun audio(): ArtefactRef {
            val file = root.resolve("arrival.wav")
            val format = AudioFormat(8000f, 16, 1, true, false)
            val samples = ByteArray(160)
            AudioInputStream(ByteArrayInputStream(samples), format, 80).use { audio ->
                assertTrue(AudioSystem.write(audio, AudioFileFormat.Type.WAVE, file.toFile()) > samples.size)
            }
            return ArtefactRef(file.toUri(), "audio/wav", storyboardFileDigest(file), target, null, null)
        }

        fun withAudio(audio: ArtefactRef): StoryboardView =
            board.copy(
                shots = emptyList(),
                outputs = listOf(audio),
                savedPreviews =
                    listOf(
                        pin.copy(
                            shotId = null,
                            content =
                                StoryboardPreviewContent(
                                    audio.uri,
                                    audio.identity,
                                    audio.receiptId,
                                    audio.format,
                                ),
                            entryId = "arrival-audio",
                        ),
                    ),
            )

        fun handoff(
            index: Long,
            tool: MediaHandoffTool,
            tools: List<MediaHandoffTool> = listOf(tool),
            currentReview: Boolean = true,
            requirements: List<Diagnostic> = emptyList(),
        ): MediaHandoffPlan {
            val selection = MediaHandoffSelection(bundle, SavedMediaFrame("beauty", key.profileId, index, "arrival"))
            val review = MediaReview("native-open-9", "native-review-9")
            val plan = MediaHandoffPlan(selection, bundle.format, tools, requirements, review.takeIf { currentReview })
            nativeReply("mediaHandoff", plan) { assertEquals(selection, decode<MediaHandoffSelection>(it)) }
            return plan
        }

        fun openButton(window: ToolWindow): JButton =
            UIUtil
                .findComponentsOfType(
                    checkNotNull(window.contentManager.selectedContent).component,
                    JButton::class.java,
                ).single { it.text == "Open in Native Tool" }

        fun seekFrame(
            window: ToolWindow,
            frame: Int,
        ) {
            val selected = checkNotNull(window.contentManager.selectedContent).component
            checkNotNull(UIUtil.findComponentOfType(selected, JSlider::class.java)).value = frame
        }

        fun externalFrame(): ArtefactRef = frameAt(root.resolve("wrong-bundle.png"))

        private fun frameAt(file: Path): ArtefactRef {
            assertTrue(ImageIO.write(BufferedImage(5, 6, BufferedImage.TYPE_INT_ARGB), "png", file.toFile()))
            return ArtefactRef(file.toUri(), "image/png", storyboardFileDigest(file), target, null, null)
        }

        fun lookup(value: MediaView = track) {
            nativeReply("preview", value) { assertEquals(base, decode<MediaRequest>(it)) }
        }

        fun lookupFailure(issue: Diagnostic) {
            nativeReject("preview", issue) { assertEquals(base, decode<MediaRequest>(it)) }
        }

        fun frameReply(
            index: Long,
            image: ArtefactRef?,
            diagnostics: List<Diagnostic> = emptyList(),
            resource: java.net.URI? = image?.uri,
        ) {
            val selected = base.copy(profile = key.profileId, variant = "beauty")
            val expected =
                if (bundle.format == "unreal.storyboard.media") {
                    selected.copy(firstFrame = index, lastFrame = index)
                } else {
                    selected.copy(savedFrame = SavedMediaFrame("beauty", key.profileId, index, "arrival"))
                }
            nativeReply("preview", track.copy(preview = image, resource = resource, diagnostics = diagnostics)) {
                assertEquals(expected, decode<MediaRequest>(it))
            }
        }

        fun seek(
            window: ToolWindow,
            tick: Int,
        ) {
            val content = checkNotNull(window.contentManager.selectedContent).component
            val slider = checkNotNull(UIUtil.findComponentOfType(content, JSlider::class.java))
            slider.value = tick - 96
        }

        fun awaitFrame(
            window: ToolWindow,
            index: Long,
            ref: ArtefactRef,
        ) {
            awaitStatus(window, "Frame $index · ${ref.identity}")
            assertEquals(Path.of(ref.uri).toString(), (image(window).icon as ImageIcon).description)
        }
    }
}
