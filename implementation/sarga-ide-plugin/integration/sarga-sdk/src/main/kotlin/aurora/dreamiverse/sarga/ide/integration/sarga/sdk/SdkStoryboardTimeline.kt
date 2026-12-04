package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardClock
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardCuePosition
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardTickRange
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardTiming
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardTimingSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardView
import com.fasterxml.jackson.databind.JsonNode
import java.time.Duration

/** Resolves the clock and entries for the exact selection advertised by the board. */
internal class SdkStoryboardTimeline(
    private val requests: SdkIdeRequests,
) {
    fun resolve(view: StoryboardView): Result<StoryboardView> =
        view.timing?.let { resolve(view, it.selection) } ?: Result.success(view)

    private fun resolve(
        view: StoryboardView,
        selection: StoryboardTimingSelection,
    ): Result<StoryboardView> {
        val fields = selection.fields()
        val rows = mutableListOf<JsonNode>()
        val seen = mutableSetOf<String>()
        var cursor: String? = null
        var timing: StoryboardTiming? = null
        do {
            val payload = mapOf("selection" to fields) + cursor?.let { mapOf("cursor" to it) }.orEmpty()
            when (val response = requests.query("storyboards.timeline.resolve", payload)) {
                is Result.Failure -> {
                    return Result.success(
                        view.copy(
                            diagnostics =
                                view.diagnostics + response.diagnostics,
                        ),
                    )
                }

                is Result.Success -> {
                    val page = response.value
                    require(page.required("selection").storyboardTimingSelection() == selection) {
                        "Sarga resolved a different storyboard timing selection."
                    }
                    val clock = readClock(page.required("clock"))
                    val received = StoryboardTiming(selection, clock, sdkIdeText(page, "revision"))
                    require(timing == null || timing == received) { "Sarga changed storyboard timing while paging." }
                    timing = received
                    rows += page.items("items").toList()
                    cursor = page.storyboardCursor()
                    require(cursor == null || seen.add(cursor)) { "Sarga repeated a storyboard timing cursor." }
                }
            }
        } while (cursor != null)
        return Result.success(project(view, checkNotNull(timing), rows))
    }

    private fun project(
        view: StoryboardView,
        timing: StoryboardTiming,
        rows: List<JsonNode>,
    ): StoryboardView {
        val clock = checkNotNull(timing.clock)
        val byEntry = rows.groupBy { sdkIdeText(it, "entryId") }
        val shots =
            view.shots.map { shot ->
                val timeline =
                    byEntry[shot.id].orEmpty().groupBy {
                        val kind = sdkIdeText(it, "kind")
                        require(
                            kind == "entry" || kind == "cue",
                        ) { "Sarga returned an unknown storyboard timing item." }
                        kind
                    }
                val range =
                    timeline["entry"]?.single()?.required("range")?.let {
                        StoryboardTickRange(it.storyboardLong("start"), it.storyboardLong("endExclusive"))
                    }
                val cues = timeline["cue"].orEmpty().map(::readCue)
                shot.copy(
                    start = range?.let { duration(it.start, clock.originTick, clock.ticksPerSecond) },
                    length = range?.let { duration(it.endExclusive, it.start, clock.ticksPerSecond) },
                    resolvedRange = range,
                    resolvedCues = cues,
                )
            }
        return view.copy(timing = timing, shots = shots)
    }

    private fun readClock(row: JsonNode): StoryboardClock {
        val seconds = row.required("secondsPerTick")
        require(sdkIdeText(seconds, "numerator") == "1") { "Sarga returned an invalid storyboard tick scale." }
        return StoryboardClock(sdkIdeText(seconds, "denominator").toLong(), row.storyboardLong("originTick"))
    }

    private fun readCue(row: JsonNode) =
        StoryboardCuePosition(
            sdkIdeText(row, "cueId"),
            sdkIdeText(row, "trackId"),
            row.storyboardLong("tick"),
            row.get("durationTicks")?.takeUnless(JsonNode::isNull)?.let { row.storyboardLong("durationTicks") },
        )

    private fun duration(
        end: Long,
        start: Long,
        rate: Long,
    ): Duration? {
        val scale = rate.toBigInteger()
        val (seconds, remainder) = (end.toBigInteger() - start.toBigInteger()).divideAndRemainder(scale)
        val nanos = (remainder * NANOS_PER_SECOND.toBigInteger() / scale).longValueExact()
        return runCatching { Duration.ofSeconds(seconds.longValueExact(), nanos) }.getOrNull()
    }

    private companion object {
        const val NANOS_PER_SECOND = 1_000_000_000L
    }
}

internal fun JsonNode.storyboardTimingSelection(): StoryboardTimingSelection =
    StoryboardTimingSelection(
        sdkIdeText(this, "boardId"),
        sdkIdeText(this, "boardRevision"),
        sdkIdeText(this, "timelineDigest"),
        sdkIdeText(this, "profileId"),
        sdkIdeText(this, "profileRevision"),
        sdkIdeText(this, "profileDigest"),
        sdkIdeText(this, "sourceDigest"),
    )

private fun StoryboardTimingSelection.fields(): Map<String, String> =
    mapOf(
        "boardId" to boardId,
        "boardRevision" to boardRevision,
        "timelineDigest" to timelineDigest,
        "profileId" to profileId,
        "profileRevision" to profileRevision,
        "profileDigest" to profileDigest,
        "sourceDigest" to sourceDigest,
    )

private fun JsonNode.storyboardLong(field: String): Long =
    required(field).let {
        require(it.isIntegralNumber && it.canConvertToLong()) { "Sarga returned an invalid storyboard $field." }
        it.longValue()
    }
