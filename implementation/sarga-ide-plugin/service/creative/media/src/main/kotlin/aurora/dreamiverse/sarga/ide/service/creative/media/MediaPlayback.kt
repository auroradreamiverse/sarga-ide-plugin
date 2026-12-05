package aurora.dreamiverse.sarga.ide.service.creative.media

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ComparisonView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Duration
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result

internal class MediaPlayback {
    fun seek(view: MediaView, time: Duration): Result<MediaView> {
        val duration = view.duration
        if (view.resource == null || "seek" !in view.capabilities.available || duration == null) {
            return mediaFailure("media.seek-unavailable", "This preview has no resolved seek range.")
        }
        if (time.isNegative || time > duration) return mediaFailure("media.seek-range", "Choose a position within the preview duration.")
        return Result.success(view.copy(position = time))
    }

    fun align(
        before: MediaView,
        after: MediaView,
    ): Result<ComparisonView> {
        if (before.kind != after.kind) return mediaFailure("media.comparison-kind", "Choose previews of the same kind.")
        val changes = linkedMapOf<String, String>()

        fun compare(
            name: String,
            left: Any?,
            right: Any?,
        ) {
            if (left != right) changes[name] = "${left ?: "unreported"} → ${right ?: "unreported"}"
        }
        compare("selection", before.source.uri, after.source.uri)
        compare("origin", before.source.source, after.source.source)
        compare("format", before.source.format, after.source.format)
        compare("source", before.source.identity, after.source.identity)
        compare("preview", before.preview?.identity, after.preview?.identity)
        compare("producer", before.source.producer, after.source.producer)
        compare("duration", before.duration, after.duration)
        compare("frameRate", before.frameRate, after.frameRate)
        compare("timebase", before.timebase, after.timebase)
        compare("availableRanges", before.availableRanges, after.availableRanges)
        compare("variant", before.variant, after.variant)
        compare("profile", before.profile, after.profile)
        compare("position", before.position, after.position)
        (before.settings.keys + after.settings.keys).sorted().forEach {
            compare("settings.$it", before.settings[it], after.settings[it])
        }
        (before.metadata.keys + after.metadata.keys).sorted().forEach {
            compare("metadata.$it", before.metadata[it], after.metadata[it])
        }
        val diagnostics =
            mutableListOf(
                mediaDiagnostic(
                    "media.comparison-scope",
                    "Comparison uses recorded preview metadata and receipts.",
                    "info",
                ),
            )
        if (before.position != after.position || before.frameRate != after.frameRate ||
            before.variant != after.variant || before.profile != after.profile || before.settings != after.settings
        ) {
            diagnostics +=
                mediaDiagnostic(
                    "media.comparison-alignment",
                    "The previews have different timing or settings.",
                    "warning",
                )
        }
        return Result.success(ComparisonView(before.source, after.source, changes, diagnostics))
    }
}
