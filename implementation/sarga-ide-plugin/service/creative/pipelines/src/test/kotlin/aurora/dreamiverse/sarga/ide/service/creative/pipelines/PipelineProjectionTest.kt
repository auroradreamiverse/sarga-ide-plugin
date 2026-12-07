package aurora.dreamiverse.sarga.ide.service.creative.pipelines

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationEvent
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Page
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineEntry
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineGraph
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineHandoff
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineNode
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineReceiptLineage
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineRun
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.net.URI
import java.util.stream.Stream

class PipelineProjectionTest {
    private val projection = PipelineProjection()
    private val source =
        ArtefactRef(URI("file:///project/pipelines/preview.yaml"), "yaml", "saved-source", null, null, null)
    private val animation = "sarga.blender.native-asset-bundle@1"
    private val graph =
        PipelineGraph(
            source,
            "resolved-revision",
            listOf(
                PipelineNode("performance", "Performance", emptyMap(), mapOf("animation" to animation), null, null),
                PipelineNode("preview", "Preview frames", mapOf("animation" to animation), emptyMap(), null, null),
            ),
            listOf(PipelineHandoff("performance", "animation", "preview", "animation", animation)),
        )

    @ParameterizedTest
    @ValueSource(
        strings = ["current", "empty revision", "different revision", "foreign target", "missing source", "sdk denial"],
    )
    fun exposesOnlyTheCatalogueForTheExactSelectedTarget(scenario: String) {
        val target = target()
        val catalogue =
            PipelineEntry(
                ":preview",
                "Acting Preview",
                "1",
                "sarga.run.json",
                true,
                source.copy(target = target),
                "current",
            )
        val page = Page(listOf(catalogue), "next", "current")
        val result =
            when (scenario) {
                "current" -> {
                    Result.success(page)
                }

                "empty revision" -> {
                    Result.success(page.copy(revision = " "))
                }

                "different revision" -> {
                    Result.success(page.copy(items = listOf(catalogue.copy(revision = "older"))))
                }

                "foreign target" -> {
                    Result.success(page.copy(items = listOf(catalogue.copy(ref = source))))
                }

                "missing source" -> {
                    Result.success(
                        page.copy(items = listOf(catalogue.copy(ref = null, runnable = false))),
                    )
                }

                else -> {
                    pipelineFailure("PIPELINE_UNAVAILABLE", "Open a published project pipeline.")
                }
            }

        val checked = projection.checkCatalogue(target, result)

        when (scenario) {
            "current", "missing source", "sdk denial" -> assertEquals(result, checked)
            else -> assertEquals("pipeline.catalogue-scope", errorCode(checked))
        }
    }

    @Test
    fun `rejects a resolved edge with a different consumer slot contract`() {
        val incompatible =
            graph.nodes.last().copy(
                inputTypes = mapOf("animation" to "sarga.audio.native-clip-bundle@1"),
            )
        val result = projection.check(graph.copy(nodes = listOf(graph.nodes.first(), incompatible))) as Result.Failure
        assertEquals("pipeline.graph-invalid", result.diagnostics.single().code)
    }

    @Test
    fun `retains reused stage evidence and rejects a different graph revision`() {
        val previous = PipelineRun(graph, source, emptyMap(), emptyList(), emptyList())
        val clip =
            ArtefactRef(URI("file:///project/build/animation.blend"), "blend", "native-output", null, "run-1", null)
        val event =
            OperationEvent<PipelineRun>(
                "run-1",
                1,
                "performance",
                OperationPhase.REUSED,
                null,
                listOf(clip),
                emptyList(),
                null,
            )
        val updated = (projection.apply(previous, event) as Result.Success).value
        assertEquals(mapOf("performance" to OperationPhase.REUSED), updated.states)
        assertEquals(listOf(clip), updated.evidence)
        val replacement = updated.copy(graph = graph.copy(revision = "later-revision"))
        val refused = projection.apply(updated, event.copy(snapshot = replacement)) as Result.Failure
        assertEquals("pipeline.event-graph", refused.diagnostics.single().code)
    }

    @Test
    fun validatesTheExactStageAndSlotReferencesOfResolvedAndAuthoredGraphs() {
        val source = graph.nodes.first()
        val sink = graph.nodes.last()
        val handoff = graph.handoffs.single()
        val valid = graph.copy(dependencies = mapOf(sink.id to listOf(source.id)))
        assertEquals(Result.Success(valid), projection.check(valid))
        val authored = graph.copy(resolved = false, handoffs = listOf(handoff.copy(contract = null)))
        assertEquals(Result.Success(authored), projection.check(authored))

        val invalids =
            listOf(
                graph.copy(revision = ""),
                graph.copy(nodes = listOf(source, source)),
                graph.copy(nodes = listOf(source.copy(id = ""), sink)),
                graph.copy(dependencies = mapOf("missing" to listOf(source.id))),
                graph.copy(dependencies = mapOf(source.id to listOf(source.id))),
                graph.copy(dependencies = mapOf(sink.id to listOf("missing"))),
                graph.copy(handoffs = listOf(handoff.copy(fromNode = "missing"))),
                graph.copy(handoffs = listOf(handoff.copy(toNode = "missing"))),
                graph.copy(handoffs = listOf(handoff.copy(toNode = source.id))),
                graph.copy(handoffs = listOf(handoff.copy(fromSlot = ""))),
                graph.copy(handoffs = listOf(handoff.copy(toSlot = ""))),
                graph.copy(handoffs = listOf(handoff.copy(contract = ""))),
                graph.copy(handoffs = listOf(handoff.copy(fromSlot = "unused"))),
            )
        for (invalid in invalids) {
            assertEquals("pipeline.graph-invalid", errorCode(projection.check(invalid)))
        }
    }

    @Test
    fun declinesStalePipelineStateUnknownStagesAndForeignOutputReceipts() {
        val previous = PipelineRun(graph, source, emptyMap(), emptyList(), emptyList())
        val output =
            ArtefactRef(
                URI("file:///project/build/animation.blend"),
                "blend",
                "saved-take",
                null,
                "run-1",
                null,
                receiptId = "take-preview",
                nativeOperationId = "native-pipeline",
            )
        val frame =
            OperationEvent<PipelineRun>(
                "run-1",
                1,
                "performance",
                OperationPhase.COMPLETED,
                null,
                listOf(output),
                emptyList(),
                null,
            )
        val report = previous.copy(stageReceipts = mapOf("performance" to listOf(output)))
        assertEquals(
            Result.Success(
                report.copy(states = mapOf("performance" to OperationPhase.COMPLETED), evidence = listOf(output)),
            ),
            projection.apply(previous, frame.copy(snapshot = report)),
        )
        val rejected =
            listOf(
                frame.copy(snapshot = report.copy(pipeline = source.copy(identity = "changed"))) to
                    "pipeline.event-graph",
                frame.copy(snapshot = report.copy(graph = null)) to "pipeline.event-graph",
                frame.copy(stage = "unknown-stage") to "pipeline.event-stage",
                frame.copy(snapshot = report.copy(states = mapOf("missing" to OperationPhase.RUNNING))) to
                    "pipeline.event-stage",
                frame.copy(snapshot = report.copy(stageReceipts = mapOf("missing" to listOf(output)))) to
                    "pipeline.event-receipt",
                frame.copy(
                    snapshot =
                        report.copy(
                            stageReceipts =
                                mapOf("performance" to listOf(output.copy(receiptId = null))),
                        ),
                )
                    to "pipeline.event-receipt",
                frame.copy(outputs = listOf(output.copy(producer = "another-operation"))) to "pipeline.event-output",
                frame.copy(outputs = listOf(output.copy(identity = ""))) to "pipeline.event-output",
                frame.copy(outputs = listOf(output.copy(target = target()))) to "pipeline.event-output",
            )
        for ((reported, expected) in rejected) {
            assertEquals(expected, errorCode(projection.apply(previous, reported)))
        }
    }

    @Test
    fun keepsValidLineageAndRefusesAnUnrelatedStageOrSelfDependency() {
        val previous = PipelineRun(graph, source, emptyMap(), emptyList(), emptyList())
        val output =
            ArtefactRef(
                URI("file:///project/build/animation.blend"),
                "blend",
                "saved-take",
                null,
                "run-1",
                null,
                receiptId = "take-preview",
                nativeOperationId = "native-pipeline",
            )
        val frame =
            OperationEvent<PipelineRun>(
                "run-1",
                1,
                "performance",
                OperationPhase.COMPLETED,
                null,
                listOf(output),
                emptyList(),
                null,
            )
        val report = previous.copy(stageReceipts = mapOf("performance" to listOf(output)))
        val lineage = PipelineReceiptLineage("performance", "animation", output, listOf("captured-motion"))
        val withLineage = report.copy(receiptLineage = listOf(lineage))
        val accepted = projection.apply(previous, frame.copy(snapshot = withLineage)) as Result.Success
        assertEquals(listOf(lineage), accepted.value.receiptLineage)
        val invalidLineage =
            listOf(
                lineage.copy(stageId = "preview"),
                lineage.copy(outputId = ""),
                lineage.copy(dependencyReceiptIds = listOf(checkNotNull(output.receiptId))),
            )
        for (invalid in invalidLineage) {
            val changed = withLineage.copy(receiptLineage = listOf(invalid))
            assertEquals(
                "pipeline.event-receipt",
                errorCode(projection.apply(previous, frame.copy(snapshot = changed))),
            )
        }
    }

    @Test
    fun refusesTheFirstGraphForAnotherPipelineOrWithoutAVerifiedRevision() {
        val unbound = PipelineRun(null, source, emptyMap(), emptyList(), emptyList())
        val report = unbound.copy(graph = graph)
        val frame =
            OperationEvent<PipelineRun>(
                operationId = "run-1",
                sequence = 1,
                stage = "pipeline",
                phase = OperationPhase.RUNNING,
                progress = null,
                outputs = emptyList(),
                diagnostics = emptyList(),
                terminal = null,
            )
        val foreignGraph = graph.copy(pipeline = source.copy(identity = "different-source"))
        assertEquals(
            "pipeline.event-graph",
            errorCode(projection.apply(unbound, frame.copy(snapshot = report.copy(graph = foreignGraph)))),
        )
        val badRevision = report.copy(graph = graph.copy(revision = ""))
        assertEquals("pipeline.graph-invalid", errorCode(projection.apply(unbound, frame.copy(snapshot = badRevision))))
    }

    @Test
    fun refusesAStageReceiptFromAnotherProjectTarget() {
        val previous = PipelineRun(graph, source, emptyMap(), emptyList(), emptyList())
        val foreign =
            source.copy(
                target = target(),
                identity = "retained-preview",
                receiptId = "preview",
                nativeOperationId = "native-pipeline",
                producer = "run-1",
            )
        val reported = previous.copy(stageReceipts = mapOf("preview" to listOf(foreign)))
        val event =
            OperationEvent("run-1", 1, "preview", OperationPhase.REUSED, null, emptyList(), emptyList(), null, reported)
        assertEquals("pipeline.event-receipt", errorCode(projection.apply(previous, event)))
    }

    @Test
    fun refusesDuplicateOrForeignEventsEvenWhenAValidCompletionArrivesLater() {
        val target = target()
        val pipeline = source.copy(target = target)
        val requested = PipelineRequest(target, pipeline, null, emptyList(), null, null)
        val run = PipelineRun(graph.copy(pipeline = pipeline), pipeline, emptyMap(), emptyList(), emptyList())
        val opened =
            OperationEvent("run-1", 1, "pipeline", OperationPhase.RUNNING, null, emptyList(), emptyList(), null, run)
        val complete =
            opened.copy(
                sequence = 3,
                phase = OperationPhase.COMPLETED,
                terminal = Result.success(run),
                snapshot = null,
            )
        val foreign = opened.copy(sequence = 2, operationId = "another-pipeline")
        for (invalid in listOf(opened, foreign)) {
            val native = RecordedEvents(listOf(opened, invalid, complete))
            val operation = PipelineOperation(native, requested, projection)
            val events = operation.events().use { it.toList() }
            assertEquals(run, events.first().snapshot)
            assertEquals(OperationPhase.FAILED, events[1].phase)
            assertNull(events[1].snapshot)
            assertNull(events[1].terminal)
            assertEquals("pipeline.event-order", events[1].diagnostics.single().code)
            assertEquals(operation.id, events.last().operationId)
            assertEquals("pipeline.event-order", errorCode(checkNotNull(events.last().terminal)))
            assertEquals(Result.Success(Unit), operation.cancel())
            assertTrue(native.cancelled)
        }
    }

    private fun target(): TargetRef {
        val workspace = WorkspaceRef("acting", URI.create("file:///project/"), 1)
        return TargetRef(workspace, ":acting", "preview", "sarga", "acting-graph", SourceDialect.KOTLIN)
    }

    private class RecordedEvents(
        private val history: List<OperationEvent<PipelineRun>>,
    ) : Operation<PipelineRun> {
        override val id = "run-1"
        var cancelled = false
            private set

        override fun events(): Stream<OperationEvent<PipelineRun>> = history.stream()

        override fun cancel(): Result<Unit> {
            cancelled = true
            return Result.success(Unit)
        }
    }

    private fun errorCode(result: Result<*>): String =
        assertInstanceOf(Result.Failure::class.java, result).diagnostics.single().code
}
