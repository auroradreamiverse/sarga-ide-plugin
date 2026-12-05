package aurora.dreamiverse.sarga.ide.service.creative.storyboards

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationEvent
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.net.URI
import java.nio.file.Path
import java.util.stream.Stream

class StoryboardRunOperationTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun preservesTheSelectedStoryboardProductionAndItsOwnedReceipts() {
        val target = target()
        val output = receipt(target)
        val active = event(sequence = 1).copy(snapshot = listOf(output))
        val finished =
            event(sequence = 2).copy(
                phase = OperationPhase.COMPLETED,
                outputs = listOf(output),
                terminal = Result.success(listOf(output)),
            )
        val expected = listOf(active, finished)
        val native = RecordedEvents(expected)
        val operation = StoryboardRunOperation(native, target)
        assertEquals(expected, operation.events().use { it.toList() })
        assertEquals(Result.Success(Unit), operation.cancel())
        assertTrue(native.cancelled)
    }

    @Test
    fun rejectsForeignOrOutOfOrderEvidenceAndKeepsThatFailureThroughCompletion() {
        val target = target()
        val output = receipt(target)
        val started = event(sequence = 1)
        val progress = event(sequence = 2)
        val invalids =
            listOf(
                started,
                progress.copy(operationId = "earlier-board"),
                progress.copy(outputs = listOf(output.copy(uri = URI.create("arrival.png")))),
                progress.copy(outputs = listOf(output.copy(identity = ""))),
                progress.copy(outputs = listOf(output.copy(format = ""))),
                progress.copy(snapshot = listOf(output.copy(target = target.copy(target = "preview")))),
                progress.copy(snapshot = listOf(output.copy(producer = "earlier-board"))),
            )
        val completion =
            event(
                sequence = 3,
            ).copy(phase = OperationPhase.COMPLETED, terminal = Result.success(listOf(output)))
        for (invalid in invalids) {
            val operation = StoryboardRunOperation(RecordedEvents(listOf(started, invalid, completion)), target)
            val accepted = operation.events().use { it.toList() }
            val rejected = accepted[1]
            assertEquals(operation.id, rejected.operationId)
            assertEquals(OperationPhase.FAILED, rejected.phase)
            assertNull(rejected.terminal)
            assertNull(rejected.snapshot)
            assertTrue(rejected.outputs.isEmpty())
            val failure = assertInstanceOf(Result.Failure::class.java, accepted.last().terminal)
            assertEquals("storyboard.run-output", failure.diagnostics.single().code)
        }
    }

    private fun target(): TargetRef {
        val workspace = WorkspaceRef("harbour", root.toUri(), 1)
        return TargetRef(workspace, ":", "main", "sarga", "harbour-graph", SourceDialect.KOTLIN)
    }

    private fun receipt(target: TargetRef): ArtefactRef =
        ArtefactRef(root.resolve("arrival.png").toUri(), "png", "saved-image", target, "harbour-production", null)

    private fun event(sequence: Long): OperationEvent<List<ArtefactRef>> =
        OperationEvent(
            "harbour-production",
            sequence,
            "produce-board",
            OperationPhase.RUNNING,
            null,
            emptyList(),
            emptyList(),
            null,
        )

    private class RecordedEvents(
        private val history: List<OperationEvent<List<ArtefactRef>>>,
    ) : Operation<List<ArtefactRef>> {
        override val id = "harbour-production"
        var cancelled = false
            private set

        override fun events(): Stream<OperationEvent<List<ArtefactRef>>> = history.stream()

        override fun cancel(): Result<Unit> {
            cancelled = true
            return Result.success(Unit)
        }
    }
}
