package aurora.dreamiverse.sarga.ide.service.creative.assets

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.AssetView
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
import java.nio.file.Path
import java.util.stream.Stream

class AssetConversionOperationTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun preservesReviewScopeWhenReceiptsAndProgressAreFromTheAcceptedOperation() {
        val target = target()
        val view = converted(target)
        val started = progress(view)
        val completed = completion(view)
        val native = RecordedEvents(listOf(started, completed))
        val operation = AssetConversionOperation(native, target)
        assertEquals(listOf(started, completed), operation.events().use { it.toList() })
        assertEquals(Result.Success(Unit), operation.cancel())
        assertTrue(native.cancelled)
    }

    @Test
    fun rejectsForeignProgressEvenWhenTheOperationLaterReportsSuccess() {
        val target = target()
        val view = converted(target)
        val started = progress(view)
        val unrelated = target.copy(target = "preview")
        val invalids =
            listOf(
                started,
                started.copy(operationId = "another-import", sequence = 2L),
                started.copy(snapshot = view.copy(asset = view.asset.copy(producer = "old-import")), sequence = 2L),
                started.copy(outputs = listOf(view.asset.copy(identity = "")), sequence = 2L),
                started.copy(outputs = listOf(view.asset.copy(target = unrelated)), sequence = 2L),
                started.copy(outputs = listOf(view.asset.copy(producer = "old-import")), sequence = 2L),
            )
        for (invalid in invalids) {
            val native = RecordedEvents(listOf(started, invalid, completion(view).copy(sequence = 3L)))
            val operation = AssetConversionOperation(native, target)
            val reported = operation.events().use { it.toList() }
            assertEquals(started, reported.first())
            assertEquals(OperationPhase.FAILED, reported[1].phase)
            assertNull(reported[1].snapshot)
            assertNull(reported[1].terminal)
            assertTrue(reported[1].outputs.isEmpty())
            val failure = assertInstanceOf(Result.Failure::class.java, reported.last().terminal)
            assertEquals("asset.conversion-output", failure.diagnostics.single().code)
        }
    }

    @Test
    fun rejectsAConvertedAssetViewWhoseDependenciesBelongToAnotherWorkspace() {
        val target = target()
        val view = converted(target)
        val foreign = target.copy(workspace = target.workspace.copy(revision = 2L))
        val invalid = view.copy(dependencies = listOf(view.asset.copy(target = foreign)))
        val operation = AssetConversionOperation(RecordedEvents(listOf(completion(invalid))), target)
        val result = operation.events().use { it.toList().single() }
        val failure = assertInstanceOf(Result.Failure::class.java, result.terminal)
        assertEquals("asset.conversion-output", failure.diagnostics.single().code)
        assertTrue(result.outputs.isEmpty())
    }

    private fun target(): TargetRef {
        val workspace = WorkspaceRef("course-materials", root.toUri(), 1)
        return TargetRef(workspace, ":art", "lights", "sarga", "course-graph", SourceDialect.KOTLIN)
    }

    private fun converted(target: TargetRef): AssetView {
        val imported = ArtefactRef(root.resolve("copper.png").toUri(), "png", "saved-copper", target, "import", null)
        return AssetView(imported, emptyList(), emptyList(), emptyList(), emptyList(), emptyList())
    }

    private fun progress(view: AssetView): OperationEvent<AssetView> =
        OperationEvent("import", 1, "import", OperationPhase.RUNNING, null, emptyList(), emptyList(), null, view)

    private fun completion(view: AssetView): OperationEvent<AssetView> =
        OperationEvent(
            "import",
            2,
            "import",
            OperationPhase.COMPLETED,
            null,
            listOf(view.asset),
            emptyList(),
            Result.success(view),
        )

    private class RecordedEvents(
        private val history: List<OperationEvent<AssetView>>,
    ) : Operation<AssetView> {
        override val id = "import"
        var cancelled = false
            private set

        override fun events(): Stream<OperationEvent<AssetView>> = history.stream()

        override fun cancel(): Result<Unit> {
            cancelled = true
            return Result.success(Unit)
        }
    }
}
