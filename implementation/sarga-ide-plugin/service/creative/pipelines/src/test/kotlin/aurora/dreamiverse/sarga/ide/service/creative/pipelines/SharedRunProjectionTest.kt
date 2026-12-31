package aurora.dreamiverse.sarga.ide.service.creative.pipelines

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationEvent
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SharedRunCounts
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SharedRunExit
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SharedRunRecord
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SharedRunScope
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SharedRunSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SharedRunState
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SharedRunStep
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SharedRunUpdate
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.net.URI
import java.util.UUID

class SharedRunProjectionTest {
    private val scope = SharedRunScope(URI("file:///LotusRing/kotlin/"), "39fcf3013c")
    private val target =
        TargetRef(
            WorkspaceRef("lotus-ring", scope.root, 1),
            ":",
            "studio-library",
            "sarga",
            "ring-graph",
            SourceDialect.KOTLIN,
        )
    private val selection = SharedRunSelection(target, scope, UUID.fromString("f622e937-653d-4918-b1e7-5a9ed6cdca6e"))

    @Test
    fun preservesParallelStagesTimingAndCacheStatesAfterThePlanReplacesItsOutline() {
        val counts = SharedRunCounts(2, 8, "frames")
        val snapshots =
            project(
                selection,
                record(
                    1,
                ).copy(declaration = SharedRunStep("outline", "Load selected plan", "run", null, emptyList(), true)),
                record(
                    2,
                ).copy(declaration = SharedRunStep("band", "Ring band", "component", "outline", emptyList(), false)),
                record(
                    3,
                ).copy(
                    declaration =
                        SharedRunStep(
                            "diamond",
                            "Central diamond",
                            "component",
                            "outline",
                            listOf("outline"),
                            false,
                        ),
                ),
                record(4).copy(update = SharedRunUpdate("band", SharedRunState.RUNNING, null, 47, counts)),
                record(5).copy(update = SharedRunUpdate("diamond", SharedRunState.RUNNING, null, 18, null)),
                record(
                    6,
                ).copy(
                    declaration = SharedRunStep("band", "Polished band", "component", "outline", emptyList(), false),
                ),
                record(7).copy(removedStep = "outline"),
                record(8).copy(update = SharedRunUpdate("band", SharedRunState.REUSED, null, 62, null)),
                record(9).copy(update = SharedRunUpdate("diamond", SharedRunState.SUCCEEDED, null, 84, null)),
            )

        val concurrent = checkNotNull(snapshots[4].graph).stages.mapNotNull { it.update }
        assertEquals(listOf(47L, 18L), concurrent.map { it.elapsedMillis })
        assertEquals(listOf(counts, null), concurrent.map { it.progress })
        assertTrue(concurrent.all { it.state == SharedRunState.RUNNING })
        val runtime = checkNotNull(snapshots.last().graph).stages
        assertEquals(listOf("Polished band", "Central diamond"), runtime.map { it.declaration.label })
        assertTrue(runtime.all { it.declaration.parentId == null && it.declaration.dependencies.isEmpty() })
        assertEquals(listOf(SharedRunState.REUSED, SharedRunState.SUCCEEDED), runtime.map { it.update?.state })
    }

    @Test
    fun resumesTheSameRunAndKeepsAReportedRootCacheHitAsTheOnlyRuntimeStage() {
        val root = SharedRunStep("lotus-m1-ring", "Lotus ring", "pipeline", null, emptyList(), true)
        val first = project(selection, record(1).copy(declaration = root)).single()
        val cursor = checkNotNull(first.graph)
        val resume = selection.copy(afterSequence = cursor.lastSequence, previousGraph = cursor)
        val final =
            project(
                resume,
                record(2).copy(update = SharedRunUpdate(root.id, SharedRunState.REUSED, null, 25, null)),
                record(3).copy(update = SharedRunUpdate("unreported-band", SharedRunState.SUCCEEDED, null, 24, null)),
                record(4).copy(exit = SharedRunExit(0, 27)),
            ).last()
        val graph = checkNotNull(final.graph)
        assertEquals(selection.runId, graph.runId)
        assertEquals(4L, graph.lastSequence)
        assertEquals(root, graph.stages.single().declaration)
        assertEquals(
            SharedRunState.REUSED,
            graph.stages
                .single()
                .update
                ?.state,
        )
        assertNull(
            graph.stages
                .single()
                .update
                ?.progress,
        )
        assertEquals(SharedRunExit(0, 27), graph.exit)
    }

    private fun record(sequence: Long) = SharedRunRecord(scope, selection.runId, sequence)

    private fun project(
        request: SharedRunSelection,
        vararg records: SharedRunRecord,
    ): List<SharedRunRecord> {
        val observer =
            object : Operation<SharedRunRecord> {
                override val id = "ring-observer"

                override fun cancel(): Result<Unit> = Result.success(Unit)

                override fun events() =
                    records
                        .mapIndexed { index, snapshot ->
                            OperationEvent(
                                id,
                                index.toLong(),
                                "run.observe",
                                OperationPhase.RUNNING,
                                null,
                                emptyList(),
                                emptyList(),
                                null,
                                snapshot,
                            )
                        }.stream()
            }
        return SharedRunProjection(observer, request).events().use { events ->
            events.map { checkNotNull(it.snapshot) }.toList()
        }
    }
}
