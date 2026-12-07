package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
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
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.treeStructure.Tree
import com.intellij.util.ui.UIUtil
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.ImageIO
import javax.sound.sampled.AudioFileFormat
import javax.sound.sampled.AudioFormat
import javax.sound.sampled.AudioInputStream
import javax.sound.sampled.AudioSystem
import javax.swing.ImageIcon
import javax.swing.JButton
import javax.swing.JComboBox
import javax.swing.JComponent
import javax.swing.JSlider
import javax.swing.tree.DefaultMutableTreeNode

internal class IntellijStoryboardPresentationTest : IntellijSdkPlatformTestCase() {
    private lateinit var mediaDir: Path
    private val views get() = project.service<IntellijEvidenceViews>()
    private val playback get() = IntellijStoryboardPlayback(requests, views)
    private val boardSource =
        reference(URI("file:///course/boards/Arrival.sarga"), "sarga.storyboard", "arrival-source")
    private val timing =
        StoryboardTiming(
            StoryboardTimingSelection(
                "arrival",
                "arrival-r9",
                "edit-r4",
                "review",
                "profile-r2",
                "profile-digest",
                "arrival-source",
            ),
            StoryboardClock(24, 0),
        )

    override fun setUp() {
        super.setUp()
        mediaDir = Files.createTempDirectory("sarga-intellij-playback-")
    }

    override fun tearDown() {
        try {
            if (::mediaDir.isInitialized) mediaDir.toFile().deleteRecursively()
        } finally {
            super.tearDown()
        }
    }

    fun testResolvedTimelineUsesSelectedShotAndShowsMissingTicks() =
        withWindow { window ->
            val entrance = shot("entrance", "Beacon entrance", 8, 10)
            val harbour =
                shot("harbour", "Harbour pickup", 12, 14)
                    .copy(resolvedCues = listOf(StoryboardCuePosition("harbour-horn", "Audio", 12)))
            val board = board(listOf(harbour, entrance), timing)
            interact { playback.open(board, harbour, chooseMedia = false) }

            val panel = selected(window, "Arrival Timeline") as IntellijStoryboardPlayer
            val markers = component<JComboBox<*>>(panel)
            assertEquals("Beacon entrance · entrance", markers.getItemAt(0).toString())
            assertEquals("Harbour pickup · harbour", markers.selectedItem.toString())
            assertTrue(label(panel, "Timecode").text.endsWith("ticks 12"))
            assertTrue(component<JBTextArea>(panel).text.contains("Audio · harbour-horn · tick 12"))
            assertTrue(component<JBTextArea>(panel).text.contains("Timeline ticks 10–11 unavailable"))
            component<JSlider>(panel).value = 2
            assertEquals("Ticks 10 unavailable", label(panel, "Playback status").text)
            assertNull(label(panel, "Saved storyboard frame").icon)
        }

    fun testTimelineShowsVerifiedCoverThenClearsItOnUnillustratedShot() =
        withWindow { window ->
            val cover = png("arrival-entrance.png", 36, 20)
            val entrance = shot("entrance", "Beacon entrance", 8, 10).copy(media = listOf(cover))
            val end = shot("end", "Departures", 12, 14)
            val board = board(listOf(entrance, end), timing)
            interact { playback.open(board, null, chooseMedia = false) }

            val panel = selected(window, "Arrival Timeline") as IntellijStoryboardPlayer
            val image = label(panel, "Saved storyboard frame")
            awaitPresentation { image.icon != null }
            assertEquals(Path.of(cover.uri).toString(), (image.icon as ImageIcon).description)
            component<JComboBox<*>>(panel).selectedIndex = 1
            awaitPresentation {
                label(panel, "Playback status").text == "Departures · end · No current preview"
            }
            assertNull(image.icon)
        }

    fun testOverlappingPublishedRangesFallBackToReadOnlyBoardEvidence() =
        withWindow { window ->
            val entrance =
                shot("entrance", "Beacon entrance", 8, 12)
                    .copy(resolvedCues = listOf(StoryboardCuePosition("beacon-flash", "Lighting", 8)))
            val harbour = shot("harbour", "Harbour pickup", 10, 14)
            val diagnostic =
                Diagnostic("EDIT_OVERLAP", "error", "The published shot intervals overlap.", null, null, null)
            val board = board(listOf(entrance, harbour), timing).copy(diagnostics = listOf(diagnostic))
            interact { playback.open(board, null, chooseMedia = false) }

            val panel = selected(window, "Arrival")
            val details = component<JBTextArea>(panel)
            assertTrue(details.text.contains("No current playable media was published for this selection."))
            assertTrue(details.text.contains("EDIT_OVERLAP"))
            assertTrue(details.text.contains("Lighting · beacon-flash · tick 8"))
            assertFalse(details.isEditable)
            assertNull(UIUtil.findComponentOfType(panel, JSlider::class.java))
        }

    fun testMissingClockAndExplicitSavedMediaKeepTheExactStaticSheets() =
        withWindow { window ->
            val cover = png("board-cover.png", 35, 18)
            val sheet = png("entrance-sheet.png", 28, 20)
            val remote = reference(URI("https://media.example/entrance.mp4"), "mp4", "foreign-stream")
            val entrance = shot("entrance", "Beacon entrance", 8, 10).copy(media = listOf(sheet, remote, sheet))
            val other = shot("end", "Departures", 12, 14).copy(media = listOf(png("end-sheet.png", 16, 10)))
            val current = board(listOf(entrance, other), timing.copy(clock = null)).copy(thumbnail = cover)

            interact { playback.open(current, null, chooseMedia = false) }
            val outline = component<Tree>(selected(window, "Arrival")).model.root as DefaultMutableTreeNode
            assertEquals(listOf("entrance-sheet.png", "end-sheet.png", "board-cover.png"), children(outline))

            interact { playback.open(current.copy(timing = timing), entrance, chooseMedia = true) }
            val panel = selected(window, "Beacon entrance")
            val shotOutline = component<Tree>(panel).model.root as DefaultMutableTreeNode
            assertEquals(listOf("entrance-sheet.png"), children(shotOutline))
            val details = component<JBTextArea>(panel).text
            assertTrue(details.contains("Shot · entrance"))
            assertTrue(details.contains(remote.uri.toString()))
            assertFalse(details.contains("Departures"))
        }

    fun testDecliningTheTwoExactSavedPreviewsKeepsTheExistingBoardOpen() =
        withWindow { window ->
            val animatic = png("arrival-animatic.png", 30, 18)
            val cutscene = png("arrival-cutscene.png", 31, 18)
            val shotWithMedia =
                shot("entrance", "Beacon entrance", 8, 10).copy(
                    media = listOf(animatic, cutscene),
                    savedPreviews = listOf(pin(animatic, "animatic"), pin(cutscene, "cutscene")),
                )
            val board = board(listOf(shotWithMedia), timing)
            interact { playback.open(board, shotWithMedia, chooseMedia = false) }
            val previous = selected(window, "Arrival Timeline")

            select("Saved Storyboard Media", exit = DialogWrapper.CANCEL_EXIT_CODE) { labels ->
                assertEquals(2, labels.size)
                assertTrue(labels.any { "animatic · ${animatic.uri}" in it })
                labels.single { "cutscene · ${cutscene.uri}" in it }
            }
            interact { playback.open(board, shotWithMedia, chooseMedia = true) }
            assertSame(previous, selected(window, "Arrival Timeline"))
        }

    fun testAStoryboardWithNoResolvedShotsRetainsItsReviewDiagnostic() =
        withWindow { window ->
            val first = shot("entrance", "Beacon entrance", 8, 10).copy(resolvedRange = null)
            val issue = Diagnostic("EDIT_UNRESOLVED", "warning", "Resolve the entrance timing.", null, null, null)
            val board = board(listOf(first), timing).copy(diagnostics = listOf(issue))
            interact { playback.open(board, null, chooseMedia = false) }
            val panel = selected(window, "Arrival")
            assertTrue(component<JBTextArea>(panel).text.contains("Resolve the entrance timing."))
            assertNull(UIUtil.findComponentOfType(panel, JSlider::class.java))
        }

    fun testStoryboardFilesRejectChangedNonLocalAndNonFileReceipts() {
        val source = png("saved-arrival.png", 13, 9)
        val file = Path.of(source.uri)
        val media = IntellijMediaViews(requests, views)
        val foreign =
            listOf(
                URI("https://media.example/saved-arrival.png"),
                URI("file://remote.invalid${file.toUri().rawPath}"),
                URI("${file.toUri()}?preview=1"),
                URI("${file.toUri()}#frame-8"),
            )
        interact {
            assertEquals(file, media.verifiedStoryboardFile(source))
            assertNull(media.verifiedStoryboardFile(source.copy(uri = file.parent.toUri())))
            for (uri in foreign) assertNull(media.verifiedStoryboardFile(source.copy(uri = uri)))
            assertNull(media.verifiedStoryboardFile(source.copy(identity = "previous-digest")))
            Files.delete(file)
            assertNull(media.verifiedStoryboardFile(source))
        }
    }

    fun testStoryboardImageScalesOnlyThumbnailAndRejectsUnreadableEvidence() {
        val source = png("published-hero.png", 680, 380)
        val path = Path.of(source.uri)
        val invalidImage = mediaDir.resolve("broken-preview.png")
        Files.writeString(invalidImage, "A receipt can exist without PNG bytes.")
        val unreadable = reference(invalidImage.toUri(), "image/png", storyboardFileDigest(invalidImage))
        interact {
            val thumbnail = checkNotNull(views.storyboardImage(source))
            assertEquals(340, thumbnail.iconWidth)
            assertEquals(190, thumbnail.iconHeight)
            val full = checkNotNull(views.storyboardImage(source, thumbnail = false))
            assertEquals(680, full.iconWidth)
            assertEquals(380, full.iconHeight)
            assertNull(views.storyboardImage(source.copy(format = "application/json")))
            assertNull(views.storyboardImage(source.copy(uri = URI("https://media.example/hero.png"))))
            assertNull(views.storyboardImage(source.copy(uri = URI("file://media.example/hero.png"))))
            assertNull(views.storyboardImage(unreadable))
            Files.delete(path)
            assertNull(views.storyboardImage(source))
        }
    }

    fun testSelectedStaticSheetStaysAttachedToTheReviewedShot() =
        withWindow { window ->
            val sameShot = png("arrival-review.png", 30, 18)
            val anotherShot = png("departure-review.png", 40, 20)
            val entrance =
                shot("entrance", "Beacon entrance", 8, 10).copy(
                    media = listOf(sameShot),
                    savedPreviews = listOf(pin(sameShot, "animatic")),
                )
            val departure = shot("departure", "Departure", 12, 14).copy(media = listOf(anotherShot))
            val current =
                board(
                    listOf(entrance, departure),
                    timing,
                ).let { it.copy(board = it.board.copy(target = target())) }
            interact { playback.open(current, entrance, chooseMedia = true) }
            val panel = selected(window, entrance.title)
            val summary = component<JBTextArea>(panel)
            assertTrue(summary.text.contains("Select a saved sheet or a supported media track."))
            assertTrue(summary.text.contains(sameShot.uri.toASCIIString()))
            assertFalse(summary.text.contains(anotherShot.uri.toASCIIString()))
            val root = component<Tree>(panel).model.root as DefaultMutableTreeNode
            assertEquals(listOf("arrival-review.png"), children(root))
        }

    fun testVerifiedStaticSheetWithoutAnOwningTargetRemainsReadable() =
        withWindow { window ->
            val image = png("unbound-board-sheet.png", 20, 12)
            val entrance =
                shot("entrance", "Beacon entrance", 8, 10).copy(
                    media = listOf(image),
                    savedPreviews = listOf(pin(image, "image-review")),
                )
            val current = board(listOf(entrance), timing)
            interact { playback.open(current, entrance, chooseMedia = true) }
            val panel = selected(window, entrance.title)
            assertNull(UIUtil.findComponentOfType(panel, JSlider::class.java))
            assertTrue(component<JBTextArea>(panel).text.contains(image.uri.toASCIIString()))
            assertEquals(
                listOf("unbound-board-sheet.png"),
                children(component<Tree>(panel).model.root as DefaultMutableTreeNode),
            )
        }

    fun testPreviewPickerOmitsAStaleRevisionAndKeepsTheCurrentSheet() =
        withWindow { window ->
            val exact = png("arrival-current.png", 31, 16)
            val stale = png("arrival-previous.png", 26, 19)
            val entrance =
                shot("entrance", "Beacon entrance", 8, 10).copy(
                    media = listOf(exact),
                    savedPreviews =
                        listOf(
                            pin(exact, "animatic"),
                            pin(stale, "old-cut").copy(boardRevision = "arrival-r8"),
                        ),
                )
            val current = board(listOf(entrance), timing).let { it.copy(board = it.board.copy(target = target())) }
            interact { playback.open(current, entrance, chooseMedia = true) }
            val text = component<JBTextArea>(selected(window, entrance.title)).text
            assertTrue(text.contains(exact.uri.toASCIIString()))
            assertFalse(text.contains(stale.uri.toASCIIString()))
            assertFalse(text.contains("No current playable media was published"))
        }

    fun testUnlistedBoardCoverStaysASeparateSheetFromTheShotPreview() =
        withWindow { window ->
            val cover = png("board-cover.png", 33, 15)
            val sheet = png("prologue-sheet.png", 20, 15)
            val entrance =
                shot("entrance", "Beacon entrance", 8, 10).copy(
                    media = listOf(sheet),
                    savedPreviews = listOf(pin(sheet, "animatic")),
                )
            val current =
                board(listOf(entrance), timing).let {
                    it.copy(board = it.board.copy(target = target()), thumbnail = cover)
                }
            interact { playback.open(current, null, chooseMedia = true) }
            val panel = selected(window, current.title)
            val root = component<Tree>(panel).model.root as DefaultMutableTreeNode
            assertEquals(listOf("prologue-sheet.png", "board-cover.png"), children(root))
            component<Tree>(panel).setSelectionRow(2)
            val details = component<JBTextArea>(panel).text
            assertTrue(details.contains(cover.identity))
        }

    fun testSelectedTimelineMarkerWithoutRangeStartsAtFirstPublishedTick() =
        withWindow { window ->
            val incomplete = shot("entrance", "Pending entrance", 4, 8).copy(resolvedRange = null)
            val complete = shot("end", "Published departure", 36, 39)
            val current = board(listOf(incomplete, complete), timing)
            interact { playback.open(current, incomplete, chooseMedia = false) }
            val panel = selected(window, "Arrival Timeline") as IntellijStoryboardPlayer
            val marker = component<JComboBox<*>>(panel)
            assertEquals(1, marker.itemCount)
            assertEquals("Published departure · end", marker.selectedItem.toString())
            assertTrue(label(panel, "Timecode").text.endsWith("ticks 36"))
        }

    fun testTimelineRevisitingThePublishedCoverRestoresOnlyThatShotsPreview() =
        withWindow { window ->
            val first = png("arrival-entrance.png", 36, 20)
            val second = png("departure-cover.png", 44, 20)
            val entrance = shot("entrance", "Beacon entrance", 8, 11).copy(media = listOf(first))
            val end = shot("end", "Departure", 12, 15).copy(media = listOf(second))
            interact { playback.open(board(listOf(entrance, end), timing), entrance, chooseMedia = false) }
            val panel = selected(window, "Arrival Timeline") as IntellijStoryboardPlayer
            val markers = component<JComboBox<*>>(panel)
            val icon = label(panel, "Saved storyboard frame")
            awaitPresentation { (icon.icon as? ImageIcon)?.description == Path.of(first.uri).toString() }
            val entranceImage = icon.icon
            markers.selectedIndex = 1
            awaitPresentation { (icon.icon as? ImageIcon)?.description == Path.of(second.uri).toString() }
            markers.selectedIndex = 0
            awaitPresentation { icon.icon === entranceImage }
            assertTrue(label(panel, "Timecode").text.endsWith("ticks 8"))
        }

    fun testVerifiedWavPreviewDisplaysItsExactSavedShotAndClockWithoutOpeningANativeTool() =
        withWindow { window ->
            val recording = wav("Entrance.WAV")
            val entrance =
                shot("entrance", "Beacon entrance", 24, 48).copy(
                    media = listOf(recording),
                    savedPreviews = listOf(pin(recording, "entrance-voice")),
                )
            val board = board(listOf(entrance), timing).copy(board = boardSource.copy(target = target()))
            interact { playback.open(board, entrance, chooseMedia = true) }
            val panel = selected(window, entrance.title)
            val text = component<JBTextArea>(panel).text
            assertTrue(text.contains("Arrival · arrival-r9"))
            assertTrue(text.contains("Shot · entrance"))
            assertTrue(text.contains("entrance-voice"))
            assertTrue(text.contains(recording.uri.toASCIIString()))
            assertEmpty(UIUtil.findComponentsOfType(panel, JButton::class.java))
        }

    fun testRejectedAudioPreviewFallsBackToTheExactShotSheet() =
        withWindow { window ->
            val path = mediaDir.resolve("Entrance.wav")
            val known = wav(path.fileName.toString())
            val cover = png("Beacon-cover.png", 30, 20)
            val invalid =
                listOf(
                    known.copy(identity = "0".repeat(64)),
                    known.copy(uri = known.uri.resolve("missing.wav")),
                    known.copy(uri = URI("file://remote/Entrance.wav")),
                    known.copy(uri = URI("https://example.invalid/Entrance.wav")),
                )
            for (recording in invalid) {
                val entrance =
                    shot("entrance", "Beacon entrance", 24, 48).copy(
                        media = listOf(recording, cover),
                        savedPreviews = listOf(pin(recording, "entrance-voice")),
                    )
                val board = board(listOf(entrance), timing).copy(board = boardSource.copy(target = target()))
                interact { playback.open(board, entrance, chooseMedia = true) }
                val panel = selected(window, entrance.title)
                val details = component<JBTextArea>(panel).text
                assertTrue(details.contains("Select a saved sheet or a supported media track."))
                assertTrue(details.contains("Shot · entrance"))
                val tree = component<Tree>(panel)
                val root = tree.model.root as DefaultMutableTreeNode
                assertEquals(listOf("Beacon-cover.png"), children(root))
            }
        }

    fun testVerifiedStreamDoesNotReuseAnotherShotsSavedAudioAfterSwitching() =
        withWindow { window ->
            val opening = wav("Opening.wav")
            val entrance =
                shot("entrance", "Opening shot", 0, 24).copy(
                    media = listOf(opening),
                    savedPreviews = listOf(pin(opening, "opening-audio")),
                )
            val harbour = shot("harbour", "Harbour shot", 24, 48).copy(media = listOf(png("harbour.png", 30, 20)))
            val board = board(listOf(entrance, harbour), timing).copy(board = boardSource.copy(target = target()))
            interact { playback.open(board, entrance, chooseMedia = true) }
            assertTrue(component<JBTextArea>(selected(window, entrance.title)).text.contains("opening-audio"))
            interact { playback.open(board, harbour, chooseMedia = true) }
            val panel = selected(window, harbour.title)
            val details = component<JBTextArea>(panel).text
            assertTrue(details.contains("No current playable media was published for this selection."))
            assertFalse(details.contains("opening-audio"))
            val tree = component<Tree>(panel)
            assertEquals(listOf("harbour.png"), children(tree.model.root as DefaultMutableTreeNode))
        }

    fun testSavedAudioAndStaticSheetRemainSeparateChoicesForTheSameShot() =
        withWindow { window ->
            val audio = wav("Opening.wav")
            val panelRef = png("Opening.png", 30, 20)
            val shot =
                shot("entrance", "Opening shot", 0, 24).copy(
                    media = listOf(audio, panelRef),
                    savedPreviews = listOf(pin(audio, "opening-audio"), pin(panelRef, "opening-sheet")),
                )
            val board = board(listOf(shot), timing).copy(board = boardSource.copy(target = target()))
            for (profile in listOf("opening-sheet", "opening-audio", "opening-sheet")) {
                select("Saved Storyboard Media") { labels ->
                    assertEquals(2, labels.size)
                    assertTrue(labels.any { it.contains("opening-audio") })
                    assertTrue(labels.any { it.contains("opening-sheet") })
                    labels.single { it.contains(profile) }
                }
                interact { playback.open(board, shot, chooseMedia = true) }
                val widget = selected(window, shot.title)
                if (profile == "opening-audio") {
                    assertTrue(component<JBTextArea>(widget).text.contains(audio.uri.toASCIIString()))
                } else {
                    val tree = component<Tree>(widget)
                    assertEquals(listOf("Opening.png"), children(tree.model.root as DefaultMutableTreeNode))
                }
            }
        }

    private fun wav(name: String): ArtefactRef {
        val path = mediaDir.resolve(name)
        val format = AudioFormat(8000f, 16, 1, true, false)
        val frames = 800
        val samples = ByteArray(frames * format.frameSize)
        AudioInputStream(ByteArrayInputStream(samples), format, frames.toLong()).use { samplesIn ->
            assertTrue(AudioSystem.write(samplesIn, AudioFileFormat.Type.WAVE, path.toFile()) > samples.size)
        }
        return reference(path.toUri(), "audio/wav", storyboardFileDigest(path)).copy(target = target())
    }

    private fun target(): TargetRef =
        TargetRef(
            WorkspaceRef("course", boardSource.uri.resolve(".."), 9),
            ":course",
            "storyboard",
            "installed",
            "arrival-board-r9",
            SourceDialect.KOTLIN,
        )

    private fun board(
        shots: List<StoryboardShot>,
        resolved: StoryboardTiming,
    ) = StoryboardView(boardSource, "Arrival", "arrival-r9", shots, emptyList(), timing = resolved)

    private fun shot(
        id: String,
        title: String,
        start: Long,
        end: Long,
    ) = StoryboardShot(
        id,
        title,
        start.toInt(),
        null,
        null,
        emptyList(),
        emptyList(),
        emptyList(),
        null,
        resolvedRange = StoryboardTickRange(start, end),
    )

    private fun png(
        name: String,
        width: Int,
        height: Int,
    ): ArtefactRef {
        val file = mediaDir.resolve(name)
        assertTrue(ImageIO.write(BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB), "png", file.toFile()))
        return reference(file.toUri(), "image/png", storyboardFileDigest(file))
    }

    private fun reference(
        uri: URI,
        format: String,
        digest: String,
    ) = ArtefactRef(uri, format, digest, null, "Arrival", null)

    private fun pin(
        ref: ArtefactRef,
        profile: String,
    ) = SavedStoryboardPreview(
        "arrival",
        "arrival-r9",
        "review-$profile",
        "entrance",
        listOf(boardSource.uri),
        StoryboardPreviewContent(ref.uri, ref.identity, ref.receiptId, ref.format),
        "reviewed-$profile-r9",
        profile,
        "profile-r2",
        emptyMap(),
        "playback-$profile",
        "current",
    )

    private fun selected(
        window: ToolWindow,
        label: String,
    ): JComponent =
        checkNotNull(window.contentManager.selectedContent).also { assertEquals(label, it.displayName) }.component

    private fun label(
        panel: JComponent,
        name: String,
    ): JBLabel =
        UIUtil.findComponentsOfType(panel, JBLabel::class.java).single { it.accessibleContext.accessibleName == name }

    private inline fun <reified T : JComponent> component(panel: JComponent): T =
        checkNotNull(UIUtil.findComponentOfType(panel, T::class.java))

    private fun children(root: DefaultMutableTreeNode): List<String> = root.children().toList().map(Any::toString)

    private fun awaitPresentation(ready: () -> Boolean) {
        interact(10_000) {
            withTimeout(5_000) {
                while (!withContext(Dispatchers.EDT) { ready() }) delay(20)
            }
        }
    }

    private fun withWindow(exercise: (ToolWindow) -> Unit) {
        val windows = ToolWindowManager.getInstance(project)
        val previous = windows.getToolWindow("Sarga")
        val window = previous ?: windows.registerToolWindow("Sarga") { canCloseContent = true }
        try {
            exercise(window)
        } finally {
            if (previous == null) windows.unregisterToolWindow("Sarga")
        }
    }
}
