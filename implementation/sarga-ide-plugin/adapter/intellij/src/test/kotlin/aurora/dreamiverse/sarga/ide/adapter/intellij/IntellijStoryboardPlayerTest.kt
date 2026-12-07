package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaRange
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaTimebase
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.UIUtil
import kotlinx.coroutines.awaitCancellation
import java.awt.Component
import java.awt.Container
import java.awt.image.BufferedImage
import javax.swing.ImageIcon
import javax.swing.JButton
import javax.swing.JComboBox
import javax.swing.JSlider

class IntellijStoryboardPlayerTest : BasePlatformTestCase() {
    fun testSeekAcrossAGapCancelsTheOldLoadAndShowsTheExactRequestedFrame() {
        var cancelled: Long? = null
        val loads = mutableListOf<Long>()
        val later = image("arrival-frame-12")
        val player =
            player { position ->
                loads += position
                if (position == 8L) {
                    try {
                        awaitCancellation()
                    } finally {
                        cancelled = position
                    }
                }
                IntellijPlaybackFrame(later, "Verified frame $position")
            }
        try {
            dispatch()
            assertEquals(listOf(8L), loads)
            val slider = component<JSlider>(player)
            slider.value = 2
            dispatch()
            assertEquals(8L, cancelled)
            assertEquals("Frames 10 unavailable", status(player))
            assertNull(label(player, "Saved storyboard frame").icon)
            slider.value = 4
            dispatch()
            assertEquals(listOf(8L, 12L), loads)
            assertSame(later, label(player, "Saved storyboard frame").icon)
            assertEquals("Verified frame 12", status(player))
            assertTrue(label(player, "Timecode").text.endsWith("frames 12"))
        } finally {
            player.dispose()
        }
    }

    fun testMarkersSelectExactFramesAndErrorsClearThePreviousImage() {
        val player =
            player { position ->
                if (position == 12L) error("The retained frame digest changed.")
                IntellijPlaybackFrame(image("arrival-frame-$position"), "Current frame $position")
            }
        try {
            dispatch()
            assertEquals("Current frame 8", status(player))
            val markers = component<JComboBox<*>>(player)
            assertEquals("Arrival · entrance", markers.selectedItem.toString())
            markers.selectedIndex = 1
            dispatch()
            assertNull(label(player, "Saved storyboard frame").icon)
            assertEquals("The retained frame digest changed.", status(player))
            markers.selectedIndex = 0
            dispatch()
            assertEquals("Current frame 8", status(player))
            assertNotNull(label(player, "Saved storyboard frame").icon)
        } finally {
            player.dispose()
        }
    }

    fun testNativeHandoffSendsOnlyAnAvailableExactOrdinalAndReportsItsFailure() {
        val positions = mutableListOf<Long>()
        val player =
            player(native = { position ->
                positions += position
                error("SDK declined the native handoff.")
            }) { position -> IntellijPlaybackFrame(image("frame-$position"), "Frame $position") }
        try {
            dispatch()
            val open = descendants(player).filterIsInstance<JButton>().single { it.text == "Open in Native Tool" }
            component<JSlider>(player).value = 1
            open.doClick(0)
            dispatch()
            assertTrue(positions.isEmpty())
            component<JSlider>(player).value = 4
            dispatch()
            open.doClick(0)
            dispatch()
            assertEquals(listOf(12L), positions)
            assertEquals("SDK declined the native handoff.", status(player))
        } finally {
            player.dispose()
        }
    }

    fun testDisposalCancelsInFlightPlaybackAndSingleFrameCannotSeek() {
        var stopped: Long? = null
        val clock = checkNotNull(IntellijPlaybackClock.timeline(24, listOf(11L..11L)))
        val player =
            IntellijStoryboardPlayer(clock, -20, "One authored frame", emptyList(), { tick ->
                try {
                    awaitCancellation()
                } finally {
                    stopped = tick
                }
            }, null)
        dispatch()
        assertFalse(component<JSlider>(player).isEnabled)
        assertTrue(label(player, "Timecode").text.endsWith("ticks 11"))
        assertEquals(listOf("Play"), descendants(player).filterIsInstance<JButton>().map { it.text }.toList())
        player.dispose()
        dispatch()
        assertEquals(11L, stopped)
    }

    fun testClockOrdersRangesAndClampsSeeksAtBothEnds() {
        val timebase = MediaTimebase("arrival-edit", "frames", 1, 24)
        val clock =
            checkNotNull(
                IntellijPlaybackClock.create(
                    timebase,
                    listOf(MediaRange("frames", 12, 14), MediaRange("frames", 8, 9), MediaRange("frames", 9, 10)),
                ),
            )
        assertEquals(listOf(8L..8L, 9L..9L, 12L..13L), clock.ranges)
        assertEquals(listOf(10L..11L), clock.gaps)
        assertEquals(8L, clock.atSeconds(-1.0))
        assertEquals(13L, clock.atSeconds(140.0))
        assertEquals("00:00:00.041", clock.timecode(9))
        assertFalse(clock.available(14))
    }

    fun testClockRejectsEmptyOverlappingIncompatibleAndUnrepresentableRanges() {
        val timebase = MediaTimebase("arrival-edit", "frames", 1, 24)
        assertNull(IntellijPlaybackClock.create(timebase, emptyList()))
        assertNull(IntellijPlaybackClock.create(timebase, listOf(MediaRange("ticks", 8, 10))))
        assertNull(
            IntellijPlaybackClock.create(timebase, listOf(MediaRange("frames", 8, 12), MediaRange("frames", 11, 14))),
        )
        assertNull(IntellijPlaybackClock.timeline(24, listOf(12L..8L)))
        assertNull(IntellijPlaybackClock.timeline(24, listOf(Long.MIN_VALUE..-1L, 0L..Long.MAX_VALUE)))
    }

    fun testPlayFromTheEndClampsBackToTheFirstPublishedFrameAndPauseStopsPlayback() {
        val clock = checkNotNull(IntellijPlaybackClock.timeline(24, listOf(8L..16L)))
        val player =
            IntellijStoryboardPlayer(clock, 90, "Arrival", emptyList(), { tick ->
                IntellijPlaybackFrame(image("frame-$tick"), "Frame $tick")
            }, null)
        try {
            dispatch()
            assertTrue(label(player, "Timecode").text.endsWith("ticks 16"))
            val play = descendants(player).filterIsInstance<JButton>().single { it.text == "Play" }
            play.doClick(0)
            assertEquals("Pause", play.text)
            assertTrue(label(player, "Timecode").text.endsWith("ticks 8"))
            play.doClick(0)
            assertEquals("Play", play.text)
            dispatch()
        } finally {
            player.dispose()
        }
    }

    fun testSliderSeekingPausesAndTracksTheExactPublishedOrdinal() {
        val requested = mutableListOf<Long>()
        val player =
            player { frame ->
                requested += frame
                IntellijPlaybackFrame(image("frame-$frame"), "Current $frame")
            }
        try {
            dispatch()
            val play = descendants(player).filterIsInstance<JButton>().single { it.text == "Play" }
            play.doClick(0)
            component<JSlider>(player).value = 4
            dispatch()
            assertEquals("Play", play.text)
            assertEquals(listOf(8L, 12L), requested)
            assertEquals("Current 12", status(player))
        } finally {
            player.dispose()
        }
    }

    fun testScaleForLongPublishedTimelinesMapsTheMidpointAndEndExactly() {
        val clock = checkNotNull(IntellijPlaybackClock.timeline(24, listOf(12L..4_000_012L)))
        val requested = mutableListOf<Long>()
        val player =
            IntellijStoryboardPlayer(clock, 12, "Long editorial timeline", emptyList(), { tick ->
                requested += tick
                IntellijPlaybackFrame(null, "Tick $tick")
            }, null)
        try {
            dispatch()
            val slider = component<JSlider>(player)
            assertEquals(1_000_000, slider.maximum)
            slider.value = 500_000
            dispatch()
            slider.value = slider.maximum
            dispatch()
            assertEquals(listOf(12L, 2_000_012L, 4_000_012L), requested)
            assertTrue(label(player, "Timecode").text.endsWith("ticks 4000012"))
        } finally {
            player.dispose()
        }
    }

    fun testMissingNativeFailureMessageUsesAnActionableFallback() {
        val player =
            player(native = { throw IllegalStateException() }) { frame ->
                IntellijPlaybackFrame(image("frame-$frame"), "Saved $frame")
            }
        try {
            dispatch()
            descendants(player).filterIsInstance<JButton>().single { it.text == "Open in Native Tool" }.doClick(0)
            dispatch()
            assertEquals("Native media handoff is unavailable.", status(player))
        } finally {
            player.dispose()
        }
    }

    fun testMissingFrameFailureMessageClearsTheOldImageAndKeepsTheExactPosition() {
        val player =
            player { frame ->
                if (frame == 12L) throw IllegalArgumentException()
                IntellijPlaybackFrame(image("frame-$frame"), "Saved $frame")
            }
        try {
            dispatch()
            assertNotNull(label(player, "Saved storyboard frame").icon)
            component<JSlider>(player).value = 4
            dispatch()
            assertNull(label(player, "Saved storyboard frame").icon)
            assertEquals("Saved position 12 is unavailable.", status(player))
            assertTrue(label(player, "Timecode").text.endsWith("frames 12"))
        } finally {
            player.dispose()
        }
    }

    fun testClockPresentsAudioSampleTimecodeUsingThePublishedRationalRate() {
        val rate = MediaTimebase("arrival-dialogue", "samples", 1, 48_000)
        val clock = checkNotNull(IntellijPlaybackClock.create(rate, listOf(MediaRange("samples", 96000, 192001))))
        assertEquals(96_000L, clock.start)
        assertEquals(192_000L, clock.last)
        assertEquals(120_000L, clock.atSeconds(0.5))
        assertEquals("00:00:00.500", clock.timecode(120_000))
        assertEquals("00:00:02.000", clock.timecode(192_000))
    }

    fun testFrameRangeRetainsSignedPreRollBeforeTheAuthoredOrigin() {
        val timebase = MediaTimebase("arrival-preroll", "frames", 1, 24)
        val clock = checkNotNull(IntellijPlaybackClock.create(timebase, listOf(MediaRange("frames", -48, 1))))
        assertEquals(-48L, clock.start)
        assertEquals(0L, clock.last)
        assertEquals(-24L, clock.atSeconds(1.0))
        assertEquals("00:00:01.000", clock.timecode(-24))
        assertTrue(clock.available(-1))
        assertFalse(clock.available(1))
    }

    fun testChangingMarkerRemovesAnyPlayClockThatWasRunning() {
        val positions = mutableListOf<Long>()
        val player =
            player { frame ->
                positions += frame
                IntellijPlaybackFrame(image("frame-$frame"), "Verified $frame")
            }
        try {
            dispatch()
            val playback = descendants(player).filterIsInstance<JButton>().single { it.text == "Play" }
            playback.doClick(0)
            component<JComboBox<*>>(player).selectedIndex = 1
            dispatch()
            assertEquals("Play", playback.text)
            assertEquals(12L, positions.last())
            assertEquals("Verified 12", status(player))
        } finally {
            player.dispose()
        }
    }

    fun testPlayClockAdvancesToTheFinalVerifiedFrameAndStops() {
        val clock = checkNotNull(IntellijPlaybackClock.timeline(30, listOf(8L..16L)))
        val loaded = mutableListOf<Long>()
        val completed = java.util.concurrent.CompletableFuture<Unit>()
        val player =
            IntellijStoryboardPlayer(clock, 8, "Arrival", emptyList(), { tick ->
                loaded += tick
                if (tick == clock.last) completed.complete(Unit)
                IntellijPlaybackFrame(image("frame-$tick"), "Verified $tick")
            }, null)
        try {
            dispatch()
            val button = descendants(player).filterIsInstance<JButton>().single()
            button.doClick(0)
            PlatformTestUtil.waitForFuture(completed, 5_000)
            dispatch()
            val stopped = java.util.concurrent.CompletableFuture<Unit>()
            val observe =
                javax.swing.Timer(20) {
                    if (button.text == "Play") stopped.complete(Unit)
                }
            observe.start()
            try {
                PlatformTestUtil.waitForFuture(stopped, 5_000)
            } finally {
                observe.stop()
            }
            assertEquals("Verified 16", status(player))
            assertTrue(label(player, "Timecode").text.endsWith("ticks 16"))
            assertTrue(loaded.zipWithNext().all { (before, after) -> after > before })
        } finally {
            player.dispose()
        }
    }

    fun testHierarchyNotificationStopsPlaybackWithoutDiscardingTheSelectedFrame() {
        val player = player { tick -> IntellijPlaybackFrame(image("frame-$tick"), "Verified $tick") }
        try {
            dispatch()
            val button = descendants(player).filterIsInstance<JButton>().single { it.text == "Play" }
            button.doClick(0)
            assertEquals("Pause", button.text)
            val shown =
                java.awt.event.HierarchyEvent(
                    player,
                    java.awt.event.HierarchyEvent.HIERARCHY_CHANGED,
                    player,
                    null,
                    java.awt.event.HierarchyEvent.PARENT_CHANGED
                        .toLong(),
                )
            val hidden =
                java.awt.event.HierarchyEvent(
                    player,
                    java.awt.event.HierarchyEvent.HIERARCHY_CHANGED,
                    player,
                    null,
                    java.awt.event.HierarchyEvent.SHOWING_CHANGED
                        .toLong(),
                )
            player.hierarchyListeners.forEach { it.hierarchyChanged(shown) }
            assertEquals("Pause", button.text)
            player.hierarchyListeners.forEach { it.hierarchyChanged(hidden) }
            assertEquals("Play", button.text)
            assertEquals("Verified 8", status(player))
        } finally {
            player.dispose()
        }
    }

    fun testClearedShotSelectionContinuesToShowTheCurrentFrame() {
        val requested = mutableListOf<Long>()
        val player =
            player { position ->
                requested += position
                IntellijPlaybackFrame(image("frame-$position"), "Verified $position")
            }
        try {
            dispatch()
            val markers = component<JComboBox<*>>(player)
            markers.selectedIndex = 1
            dispatch()
            markers.selectedIndex = -1
            dispatch()
            assertEquals(listOf(8L, 12L), requested)
            assertEquals("Verified 12", status(player))
        } finally {
            player.dispose()
        }
    }

    fun testClosingPlaybackCancelsTheHandedOffPositionWithoutRequestingAnotherOne() {
        val requested = mutableListOf<Long>()
        var cancelled = false
        val player =
            player(native = { position ->
                requested += position
                try {
                    awaitCancellation()
                } finally {
                    cancelled = true
                }
            }) { position -> IntellijPlaybackFrame(image("frame-$position"), "Verified $position") }
        try {
            dispatch()
            descendants(player).filterIsInstance<JButton>().single { it.text == "Open in Native Tool" }.doClick(0)
            dispatch()
            assertEquals(listOf(8L), requested)
        } finally {
            player.dispose()
            dispatch()
        }
        assertTrue(cancelled)
        assertEquals(listOf(8L), requested)
    }

    fun testAnUnpublishedTimelineTickReportsItsUnitAndKeepsTheNextFrameSeekable() {
        val clock = checkNotNull(IntellijPlaybackClock.timeline(24, listOf(8L..9L, 12L..14L)))
        val published = mutableListOf<Long>()
        val player =
            IntellijStoryboardPlayer(clock, 8, "Arrival", emptyList(), { tick ->
                published += tick
                IntellijPlaybackFrame(image("tick-$tick"), "Verified $tick")
            }, null)
        try {
            dispatch()
            val slider = component<JSlider>(player)
            slider.value = 2
            dispatch()
            assertEquals("Ticks 10 unavailable", status(player))
            assertEquals(listOf(8L), published)
            slider.value = 4
            dispatch()
            assertEquals("Verified 12", status(player))
            assertEquals(listOf(8L, 12L), published)
        } finally {
            player.dispose()
        }
    }

    fun testPlaybackWaitsForOneFrameAtATimeAndReopensTheFinalPositionAfterItsClockStops() {
        val clock = checkNotNull(IntellijPlaybackClock.timeline(30, listOf(8L..16L)))
        val waiting = kotlinx.coroutines.CompletableDeferred<Unit>()
        val entered = java.util.concurrent.CompletableFuture<Unit>()
        val completed = java.util.concurrent.CompletableFuture<Unit>()
        val positions = mutableListOf<Long>()
        val player =
            IntellijStoryboardPlayer(clock, 8, "Arrival", emptyList(), { tick ->
                positions += tick
                if (tick == 8L) {
                    entered.complete(Unit)
                    waiting.await()
                }
                if (tick == 16L) completed.complete(Unit)
                IntellijPlaybackFrame(image("frame-$tick"), "Verified $tick")
            }, null)
        var observe: javax.swing.Timer? = null
        try {
            PlatformTestUtil.waitForFuture(entered, 5_000)
            val button = descendants(player).filterIsInstance<JButton>().single()
            button.doClick(0)
            val stopped = java.util.concurrent.CompletableFuture<Unit>()
            observe = javax.swing.Timer(20) { if (button.text == "Play") stopped.complete(Unit) }.also { it.start() }
            PlatformTestUtil.waitForFuture(stopped, 5_000)
            assertEquals(listOf(8L), positions)
            assertTrue(label(player, "Timecode").text.endsWith("ticks 16"))
            waiting.complete(Unit)
            PlatformTestUtil.waitForFuture(completed, 5_000)
            dispatch()
            assertEquals(listOf(8L, 16L), positions)
            assertEquals("Verified 16", status(player))
        } finally {
            observe?.stop()
            player.dispose()
        }
    }

    fun testSinglePublishedFrameCanPlayAndBothEdgesStillSelectItsExactOrdinal() {
        val clock = checkNotNull(IntellijPlaybackClock.timeline(30, listOf(117L..117L)))
        val seen = mutableListOf<Long>()
        val player =
            IntellijStoryboardPlayer(clock, 999, "Still", emptyList(), { tick ->
                seen += tick
                IntellijPlaybackFrame(image("frame-$tick"), "Verified $tick")
            }, null)
        var observe: javax.swing.Timer? = null
        try {
            dispatch()
            val slider = component<JSlider>(player)
            assertFalse(slider.isEnabled)
            val button = descendants(player).filterIsInstance<JButton>().single()
            button.doClick(0)
            val ended = java.util.concurrent.CompletableFuture<Unit>()
            observe = javax.swing.Timer(20) { if (button.text == "Play") ended.complete(Unit) }.also { it.start() }
            PlatformTestUtil.waitForFuture(ended, 5_000)
            assertEquals(listOf(117L), seen)
            assertTrue(label(player, "Timecode").text.endsWith("ticks 117"))
        } finally {
            observe?.stop()
            player.dispose()
        }
    }

    private fun player(
        native: (suspend (Long) -> Unit)? = null,
        load: suspend (Long) -> IntellijPlaybackFrame,
    ): IntellijStoryboardPlayer {
        val clock =
            checkNotNull(
                IntellijPlaybackClock.create(
                    MediaTimebase("arrival-edit", "frames", 1, 24),
                    listOf(MediaRange("frames", 8, 9), MediaRange("frames", 12, 13)),
                ),
            )
        val markers =
            listOf(IntellijPlaybackMarker("Arrival · entrance", 8), IntellijPlaybackMarker("Arrival · beacon", 12))
        return IntellijStoryboardPlayer(clock, 8, "Resolved Arrival shots", markers, load, native)
    }

    private fun image(name: String): ImageIcon = ImageIcon(BufferedImage(13, 9, BufferedImage.TYPE_INT_ARGB), name)

    private fun status(player: IntellijStoryboardPlayer): String = label(player, "Playback status").text

    private fun label(
        player: IntellijStoryboardPlayer,
        name: String,
    ): JBLabel = descendants(player).filterIsInstance<JBLabel>().single { it.accessibleContext.accessibleName == name }

    private inline fun <reified T : Component> component(player: IntellijStoryboardPlayer): T =
        descendants(player).filterIsInstance<T>().single()

    private fun descendants(component: Component): Sequence<Component> =
        sequence {
            yield(component)
            if (component is Container) for (child in component.components) yieldAll(descendants(child))
        }

    private fun dispatch() = UIUtil.dispatchAllInvocationEvents()
}
