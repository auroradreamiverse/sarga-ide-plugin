package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaRange
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaTimebase
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.EDT
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.awt.BorderLayout
import java.awt.FlowLayout
import java.awt.event.HierarchyEvent
import java.util.Locale
import javax.swing.ImageIcon
import javax.swing.JButton
import javax.swing.JComboBox
import javax.swing.JPanel
import javax.swing.JSlider
import javax.swing.SwingConstants
import javax.swing.Timer

internal class IntellijPlaybackClock private constructor(
    val unit: String,
    private val numerator: Long,
    private val denominator: Long,
    val ranges: List<LongRange>,
) {
    val start: Long = ranges.first().first
    val last: Long = ranges.last().last
    val secondsPerUnit: Double = numerator.toDouble() / denominator
    val gaps: List<LongRange> =
        ranges.zipWithNext().mapNotNull { (before, after) ->
            (before.last + 1 until after.first).takeUnless(LongRange::isEmpty)
        }

    fun available(position: Long): Boolean = ranges.any { position in it }

    fun secondsAt(position: Long): Double = (position - start) * secondsPerUnit

    fun atSeconds(seconds: Double): Long = start + (seconds / secondsPerUnit).toLong().coerceIn(0, last - start)

    fun timecode(position: Long): String {
        val millis = (secondsAt(position) * 1000).toLong()
        return String.format(
            Locale.ROOT,
            "%02d:%02d:%02d.%03d",
            millis / 3_600_000,
            millis / 60_000 % 60,
            millis / 1000 % 60,
            millis % 1000,
        )
    }

    companion object {
        fun create(
            timebase: MediaTimebase,
            ranges: List<MediaRange>,
        ): IntellijPlaybackClock? {
            if (ranges.any { it.unit != timebase.unit }) return null
            val positions = ranges.map { it.start until it.endExclusive }
            return create(timebase.unit, timebase.numerator, timebase.denominator, positions)
        }

        fun timeline(
            ticksPerSecond: Long,
            ranges: List<LongRange>,
        ): IntellijPlaybackClock? = create("ticks", 1, ticksPerSecond, ranges)

        private fun create(
            unit: String,
            numerator: Long,
            denominator: Long,
            ranges: List<LongRange>,
        ): IntellijPlaybackClock? {
            if (ranges.isEmpty() || ranges.any(LongRange::isEmpty)) return null
            val ordered = ranges.sortedBy(LongRange::first)
            if (ordered.zipWithNext().any { (left, right) -> left.last >= right.first }) return null
            if (runCatching {
                    Math.subtractExact(
                        ordered.last().last,
                        ordered.first().first,
                    )
                }.isFailure
            ) {
                return null
            }
            return IntellijPlaybackClock(unit, numerator, denominator, ordered)
        }
    }
}

internal data class IntellijPlaybackFrame(
    val image: ImageIcon?,
    val status: String,
)

internal data class IntellijPlaybackMarker(
    val label: String,
    val position: Long,
) {
    override fun toString(): String = label
}

/** Renders the SDK clock and cancels superseded seek requests when the tab changes or closes. */
internal class IntellijStoryboardPlayer(
    private val clock: IntellijPlaybackClock,
    initial: Long,
    notes: String,
    markers: List<IntellijPlaybackMarker>,
    private val loadFrame: suspend (Long) -> IntellijPlaybackFrame,
    nativeHandoff: (suspend (Long) -> Unit)?,
) : JPanel(BorderLayout()),
    Disposable {
    private val lifetime = CoroutineScope(SupervisorJob() + Dispatchers.EDT)
    private var request: Job? = null
    private var requested: Long? = null
    private var position = initial.coerceIn(clock.start, clock.last)
    private var updating = false
    private var startedAt = 0L
    private var startedPosition = position
    private val image =
        JBLabel("", SwingConstants.CENTER).apply {
            accessibleContext.accessibleName =
                "Saved storyboard frame"
        }
    private val status = JBLabel().apply { accessibleContext.accessibleName = "Playback status" }
    private val timecode = JBLabel().apply { accessibleContext.accessibleName = "Timecode" }
    private val play = JButton("Play")
    private val scale = (clock.last - clock.start).coerceIn(0, 1_000_000).toInt()
    private val slider =
        JSlider(0, scale).apply {
            accessibleContext.accessibleName = "Seek storyboard"
            isEnabled = scale > 0
        }
    private val timer =
        Timer(32) {
            val elapsed = (System.nanoTime() - startedAt) / 1_000_000_000.0
            val seconds = clock.secondsAt(startedPosition) + elapsed
            update(clock.atSeconds(seconds), reset = false)
            if (seconds >= clock.secondsAt(clock.last) + clock.secondsPerUnit) pause()
        }

    init {
        val controls = JPanel(FlowLayout(FlowLayout.LEADING))
        play.addActionListener {
            if (timer.isRunning) {
                pause()
            } else {
                if (position == clock.last && clock.last > clock.start) update(clock.start, reset = true)
                startedAt = System.nanoTime()
                startedPosition = position
                play.text = "Pause"
                timer.start()
            }
        }
        slider.addChangeListener {
            if (!updating) {
                pause()
                val resolved =
                    if (scale == 0) {
                        clock.start
                    } else {
                        clock.start + ((clock.last - clock.start).toDouble() * slider.value / scale).toLong()
                    }
                update(resolved, reset = true)
            }
        }
        controls.add(play)
        controls.add(slider)
        controls.add(timecode)
        if (markers.isNotEmpty()) {
            val shots =
                JComboBox(markers.toTypedArray()).apply {
                    accessibleContext.accessibleName = "Storyboard shots"
                    selectedIndex = markers.indexOfLast { it.position <= position }.coerceAtLeast(0)
                    addActionListener {
                        val marker = selectedItem as? IntellijPlaybackMarker ?: return@addActionListener
                        pause()
                        update(marker.position, reset = true)
                    }
                }
            controls.add(shots)
        }
        if (nativeHandoff != null) {
            controls.add(
                JButton("Open in Native Tool").apply {
                    addActionListener {
                        pause()
                        val exact = position
                        if (clock.available(exact)) {
                            lifetime.launch {
                                try {
                                    nativeHandoff(exact)
                                } catch (cancelled: CancellationException) {
                                    throw cancelled
                                } catch (failure: Exception) {
                                    status.text = failure.message ?: "Native media handoff is unavailable."
                                }
                            }
                        }
                    }
                },
            )
        }
        val summary =
            JBTextArea(notes, 7, 0).apply {
                isEditable = false
                lineWrap = true
                wrapStyleWord = true
            }
        val footer =
            JPanel(BorderLayout()).apply {
                add(status, BorderLayout.NORTH)
                add(JBScrollPane(summary), BorderLayout.CENTER)
            }
        add(controls, BorderLayout.NORTH)
        add(JBScrollPane(image), BorderLayout.CENTER)
        add(footer, BorderLayout.SOUTH)
        addHierarchyListener { event ->
            if (event.changeFlags and HierarchyEvent.SHOWING_CHANGED.toLong() != 0L && !isShowing) pause()
        }
        update(position, reset = true)
    }

    private fun update(
        next: Long,
        reset: Boolean,
    ) {
        position = next.coerceIn(clock.start, clock.last)
        updating = true
        slider.value =
            if (scale == 0) {
                0
            } else {
                ((position - clock.start).toDouble() * scale / (clock.last - clock.start)).toInt()
            }
        updating = false
        timecode.text = "${clock.timecode(position)} · ${clock.unit} $position"
        if (!clock.available(position)) {
            request?.cancel()
            request = null
            requested = null
            image.icon = null
            status.text = "${clock.unit.replaceFirstChar(Char::uppercaseChar)} $position unavailable"
            return
        }
        if (reset) {
            request?.cancel()
            request = null
            requested = null
            image.icon = null
        }
        if (requested == position || request?.isActive == true) return
        val exact = position
        requested = exact
        request =
            lifetime.launch {
                try {
                    val frame = loadFrame(exact)
                    image.icon = frame.image
                    status.text = frame.status
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    image.icon = null
                    status.text = failure.message ?: "Saved position $exact is unavailable."
                }
                if (!timer.isRunning && position != exact) update(position, reset = true)
            }
    }

    private fun pause() {
        timer.stop()
        play.text = "Play"
    }

    override fun dispose() {
        pause()
        lifetime.cancel()
    }
}
