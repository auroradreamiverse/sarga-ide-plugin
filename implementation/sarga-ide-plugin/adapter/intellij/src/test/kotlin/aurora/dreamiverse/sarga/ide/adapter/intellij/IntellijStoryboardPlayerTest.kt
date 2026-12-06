package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaRange
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaTimebase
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
