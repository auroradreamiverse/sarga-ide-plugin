package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaFrameOutcome
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaRange
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RenderResult

/** Retains published receipts even if a later render notification omits them. */
internal class IntellijRenderEvidence {
    private val saved = linkedSetOf<ArtefactRef>()
    private val outcomes = linkedMapOf<MediaRange, MediaFrameOutcome>()
    private val diagnostics = linkedSetOf<Diagnostic>()
    private var missing = emptyList<Long>()
    private var phase: OperationPhase? = null

    @Synchronized
    fun progress(event: SargaProgress) {
        saved += event.outputs
        diagnostics += event.diagnostics
        phase = event.phase
        event.snapshot?.let { record(decode<RenderResult>(it)) }
    }

    @Synchronized
    fun record(output: RenderResult) {
        saved += output.outputs
        missing = output.missingFrames
        diagnostics += output.diagnostics
        for (frame in output.frameOutcomes) {
            outcomes[frame.range] = frame
            frame.receipt?.let(saved::add)
            diagnostics += frame.diagnostics
        }
    }

    @Synchronized
    fun finish(completion: OperationPhase) {
        if (completion != OperationPhase.COMPLETED || phase != OperationPhase.REUSED) phase = completion
    }

    @Synchronized
    fun snapshot(source: ArtefactRef): IntellijRenderResults {
        val frames =
            outcomes.values
                .joinToString { frame ->
                    "${frame.range.start}–${frame.range.endExclusive - 1} · ${frame.state}"
                }.ifBlank { missing.joinToString() }
        val fields =
            buildMap {
                put("Frame outcomes", frames)
                phase?.let { put("Operation status", it.name.lowercase()) }
                if (missing.isNotEmpty()) put("Missing frame ordinals", missing.joinToString())
            }
        val summary = IntellijEvidenceViews.describe(source, fields, diagnostics.toList(), saved.toList())
        val rows =
            saved.map { ref ->
                val recorded =
                    outcomes.values
                        .filter { it.receipt == ref }
                        .map { it.state }
                        .distinct()
                val metadata =
                    if (recorded.isEmpty()) {
                        emptyMap()
                    } else {
                        mapOf("producedOrReused" to recorded.joinToString())
                    }
                ArtefactView(ref, metadata, emptyList(), emptyList(), null, false, emptyList())
            }
        return IntellijRenderResults(summary, rows)
    }
}

internal data class IntellijRenderResults(
    val summary: String,
    val receipts: List<ArtefactView>,
)
