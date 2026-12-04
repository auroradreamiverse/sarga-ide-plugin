package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BoardTimingSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Page
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardTickRange
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardTimelineClock
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardTimelineItem
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardTimelinePage
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardTimelineQuery
import com.fasterxml.jackson.databind.JsonNode

internal fun BoardTimingSelection.timingFields() = mapOf(
    "boardId" to boardId, "boardRevision" to boardRevision, "timelineDigest" to timelineDigest,
    "profileId" to profileId, "profileRevision" to profileRevision, "profileDigest" to profileDigest, "sourceDigest" to sourceDigest,
)

internal fun JsonNode.timingSelection() = BoardTimingSelection(
    sdkIdeText(this, "boardId"), sdkIdeText(this, "boardRevision"), sdkIdeText(this, "timelineDigest"),
    sdkIdeText(this, "profileId"), sdkIdeText(this, "profileRevision"), sdkIdeText(this, "profileDigest"),
    sdkIdeText(this, "sourceDigest"),
)

internal fun decodeStoryboardTimeline(request: StoryboardTimelineQuery, record: JsonNode): StoryboardTimelinePage {
    val revision = sdkIdeText(record, "revision")
    val selection = record.required("selection").timingSelection()
    val window = record.get("window")?.range()
    require(selection == request.selection && window == request.window &&
        (request.pageRevision == null || request.pageRevision == revision)
    ) { "Sarga returned a different storyboard timing selection or continuation." }
    val rawClock = record.required("clock")
    val seconds = rawClock.required("secondsPerTick")
    require(sdkIdeText(seconds, "numerator") == "1")
    val clock = StoryboardTimelineClock(sdkIdeText(seconds, "denominator").toLong(), rawClock.tick("originTick"))
    val items = record.items("items").map { row ->
        val entry = sdkIdeText(row, "entryId")
        when (sdkIdeText(row, "kind")) {
            "entry" -> StoryboardTimelineItem.Entry(entry, row.required("range").range(), row.get("shotId")?.textValue())
            "cue" -> StoryboardTimelineItem.Cue(entry, sdkIdeText(row, "cueId"), sdkIdeText(row, "trackId"),
                row.tick("tick"), if (row.has("durationTicks")) row.tick("durationTicks") else null)
            else -> error("Sarga returned an unknown timeline row kind.")
        }
    }
    val cursor = record.get("nextCursor")?.let { sdkIdeText(record, "nextCursor") }
    require(items.size <= request.limit && (cursor == null || items.isNotEmpty() && cursor != request.cursor))
    return StoryboardTimelinePage(selection, clock, window, Page(items, cursor, revision))
}

private fun JsonNode.tick(field: String): Long = required(field).let {
    require(it.isIntegralNumber && it.canConvertToLong())
    it.longValue()
}

private fun JsonNode.range() = StoryboardTickRange(tick("start"), tick("endExclusive"))
