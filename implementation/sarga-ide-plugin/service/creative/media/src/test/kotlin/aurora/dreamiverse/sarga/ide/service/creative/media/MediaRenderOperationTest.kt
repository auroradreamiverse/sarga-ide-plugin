package aurora.dreamiverse.sarga.ide.service.creative.media

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaFrameOutcome
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaRange
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationEvent
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RenderResult
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.net.URI
import java.util.stream.Stream

class MediaRenderOperationTest {
    private val id = "harbour-animatic-render"
    private val workspace = WorkspaceRef("course", URI.create("file:///course"), 1)
    private val target = TargetRef(workspace, ":", "visuals", "sarga", "graph", SourceDialect.KOTLIN)
    private val source =
        ArtefactRef(URI.create("file:///course/scene.blend"), "blend", "scene", target, "scene-build", null)
    private val output = ArtefactRef(URI.create("file:///course/frame-0017.png"), "png", "still", target, id, null)
    private val request = MediaRequest(target, source, "main", 17, 18, null, null, "sarga.blender.render-tool")
    private val frame = MediaFrameOutcome(MediaRange("frames", 17, 18), "produced", output, emptyList())
    private val result = RenderResult(request, listOf(output), listOf(18), emptyList(), listOf(frame))

    @Test
    fun relaysOrderedSnapshotsAndExactFrameReceipts() {
        val running = event(result)
        val done = complete(result)
        val native = RecordedEvents(running, done)
        val operation = MediaRenderOperation(native, request)
        assertEquals(id, operation.id)
        assertEquals(listOf(running, done), operation.events().use { it.toList() })
        assertEquals(Result.Success(Unit), operation.cancel())
        assertTrue(native.cancelled)
    }

    @Test
    fun suppressesForeignEventsAndOutOfRangeFrameEvidence() {
        val running = event(result)
        val done = complete(result)
        val malformed =
            listOf(
                running.copy(operationId = "earlier-render"),
                running.copy(sequence = -1),
                running.copy(outputs = listOf(output.copy(producer = "earlier-render"))),
                running.copy(outputs = listOf(output.copy(target = target.copy(target = "archive")))),
                running.copy(outputs = listOf(output.copy(format = ""))),
                event(result.copy(request = request.copy(variant = "depth"))),
                event(result.copy(outputs = listOf(output.copy(identity = "")))),
                event(result.copy(missingFrames = listOf(18, 18))),
                event(result.copy(missingFrames = listOf(19))),
                event(result.copy(frameOutcomes = listOf(frame.copy(range = MediaRange("ticks", 17, 18))))),
                event(result.copy(frameOutcomes = listOf(frame.copy(range = MediaRange("frames", 16, 18))))),
                event(result.copy(frameOutcomes = listOf(frame.copy(range = MediaRange("frames", 17, 20))))),
                event(result.copy(frameOutcomes = listOf(frame.copy(receipt = output.copy(identity = "unlisted"))))),
            )
        for (invalid in malformed) {
            val outcomes = MediaRenderOperation(RecordedEvents(invalid, done), request).events().use { it.toList() }
            val (rejected, terminal) = outcomes
            assertEquals(id, rejected.operationId)
            assertEquals(OperationPhase.FAILED, rejected.phase)
            assertNull(rejected.snapshot)
            assertNull(rejected.terminal)
            assertTrue(rejected.outputs.isEmpty() && terminal.outputs.isEmpty())
            assertEquals(
                "media.render-output",
                assertInstanceOf(Result.Failure::class.java, terminal.terminal).diagnostics.single().code,
            )
        }
    }

    @Test
    fun relaysFailedFramesWithNoReceiptWhenTheProviderOwnsTheFullInterval() {
        val full = request.copy(firstFrame = null, lastFrame = null)
        val diagnostic = mediaDiagnostic("PIPELINE_START", "The declared scene changed.")
        val incomplete = frame.copy(receipt = null, state = "failed", diagnostics = listOf(diagnostic))
        val evidence = RenderResult(full, emptyList(), listOf(17), listOf(diagnostic), listOf(incomplete))
        val failed =
            event(evidence).copy(
                outputs = emptyList(),
                phase = OperationPhase.FAILED,
                diagnostics = listOf(diagnostic),
                terminal = Result.Failure(listOf(diagnostic)),
            )
        assertEquals(listOf(failed), MediaRenderOperation(RecordedEvents(failed), full).events().use { it.toList() })
    }

    private fun event(snapshot: RenderResult): OperationEvent<RenderResult> =
        OperationEvent(id, 0, "media.render", OperationPhase.RUNNING, 80, listOf(output), emptyList(), null, snapshot)

    private fun complete(value: RenderResult): OperationEvent<RenderResult> =
        OperationEvent(
            id,
            1,
            "media.render",
            OperationPhase.COMPLETED,
            100,
            listOf(output),
            emptyList(),
            Result.Success(value),
        )

    // Recorded events let this test isolate stream cases that the real SDK refuses to emit.
    private inner class RecordedEvents(
        private vararg val events: OperationEvent<RenderResult>,
    ) : Operation<RenderResult> {
        override val id = this@MediaRenderOperationTest.id
        var cancelled = false
            private set

        override fun events(): Stream<OperationEvent<RenderResult>> = Stream.of(*events)

        override fun cancel(): Result<Unit> {
            cancelled = true
            return Result.Success(Unit)
        }
    }
}
