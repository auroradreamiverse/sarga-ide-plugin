package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaFrameOutcome
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaRange
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RenderResult
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.net.URI

class IntellijRenderEvidenceTest {
    private val source = receipt("beacon.blend", "sarga.blender.workspace-blend", "scene")
    private val frame = receipt("beacon-0008.png", "png", "hero-frame-8")
    private val bundle = receipt("frames.json", "sarga.blender.rendered-frame-files", "hero-frames")
    private val request = MediaRequest(checkNotNull(source.target), source, "beauty", 8, 10, null, null)
    private val absent = Diagnostic("RENDER_MISSING_FRAME", "error", "Frame 9 was not published.", null, null, null)

    @Test
    fun `partial failure keeps every receipt and reports the missing frame`() {
        val evidence = IntellijRenderEvidence()
        val partial =
            RenderResult(
                request,
                listOf(bundle),
                listOf(9),
                listOf(absent),
                listOf(
                    MediaFrameOutcome(MediaRange("frames", 8, 9), "produced", frame, emptyList()),
                    MediaFrameOutcome(MediaRange("frames", 9, 10), "failed", null, listOf(absent)),
                ),
            )
        evidence.progress(
            SargaProgress(
                "render",
                60,
                listOf(frame),
                listOf(absent),
                wireJson.toJsonTree(partial),
                OperationPhase.RUNNING,
            ),
        )
        evidence.progress(SargaProgress("render", 100, emptyList(), emptyList(), null, OperationPhase.FAILED))
        evidence.finish(OperationPhase.FAILED)

        val view = evidence.snapshot(source)
        assertEquals(listOf(frame, bundle), view.receipts.map { it.ref })
        assertEquals(mapOf("producedOrReused" to "produced"), view.receipts[0].metadata)
        assertTrue(view.receipts[1].metadata.isEmpty())
        assertTrue(view.summary.contains("Operation status  failed"))
        assertTrue(view.summary.contains("Missing frame ordinals  9"))
        assertTrue(view.summary.contains("8–8 · produced"))
        assertTrue(view.summary.contains("9–9 · failed"))
        assertEquals(1, view.summary.lineSequence().count { "RENDER_MISSING_FRAME" in it })
    }

    @Test
    fun `completion preserves SDK reuse and deduplicates identical receipts`() {
        val evidence = IntellijRenderEvidence()
        val reused = MediaFrameOutcome(MediaRange("frames", 8, 9), "reused", frame, emptyList())
        val result = RenderResult(request, listOf(frame), emptyList(), emptyList(), listOf(reused))
        evidence.progress(SargaProgress("reuse", 100, listOf(frame), emptyList(), null, OperationPhase.REUSED))
        evidence.record(result)
        evidence.record(result)
        evidence.finish(OperationPhase.COMPLETED)

        val view = evidence.snapshot(source)
        assertEquals(frame, view.receipts.single().ref)
        assertEquals("reused", view.receipts.single().metadata["producedOrReused"])
        assertTrue(view.summary.contains("Operation status  reused"))
        assertFalse(view.summary.contains("Missing frame ordinals"))
    }

    @Test
    fun `missing ordinals are shown when the SDK publishes no outcome ranges`() {
        val evidence = IntellijRenderEvidence()
        evidence.record(RenderResult(request, emptyList(), listOf(8, 10), emptyList()))

        val view = evidence.snapshot(source)
        assertTrue(view.receipts.isEmpty())
        assertTrue(view.summary.contains("Frame outcomes  8, 10"))
        assertFalse(view.summary.contains("Operation status"))
    }

    @Test
    fun `the latest outcome replaces the old failure for the exact range`() {
        val evidence = IntellijRenderEvidence()
        val range = MediaRange("frames", 8, 9)
        evidence.record(
            RenderResult(
                request,
                emptyList(),
                listOf(8),
                emptyList(),
                listOf(MediaFrameOutcome(range, "failed", null, emptyList())),
            ),
        )
        evidence.record(
            RenderResult(
                request,
                listOf(frame),
                emptyList(),
                emptyList(),
                listOf(MediaFrameOutcome(range, "produced", frame, emptyList())),
            ),
        )
        evidence.finish(OperationPhase.COMPLETED)

        val view = evidence.snapshot(source)
        assertEquals(frame, view.receipts.single().ref)
        assertTrue(view.summary.contains("Operation status  completed"))
        assertTrue(view.summary.contains("8–8 · produced"))
        assertFalse(view.summary.contains("8–8 · failed"))
        assertFalse(view.summary.contains("Missing frame ordinals"))
    }

    private fun receipt(
        name: String,
        format: String,
        id: String,
    ): ArtefactRef {
        val root = URI("file:///course/")
        val target =
            TargetRef(
                WorkspaceRef("course", root, 6),
                ":",
                "boards",
                "pinned-sdk",
                "course-graph",
                SourceDialect.KOTLIN,
            )
        return ArtefactRef(root.resolve("build/$name"), format, "digest-$id", target, "render", null, receiptId = id)
    }
}
