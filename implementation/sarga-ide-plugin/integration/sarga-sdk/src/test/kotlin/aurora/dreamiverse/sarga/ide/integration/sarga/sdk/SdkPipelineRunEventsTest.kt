package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationEvent
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineGraph
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineRun
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import com.fasterxml.jackson.databind.node.ObjectNode
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.nio.file.Path

class SdkPipelineRunEventsTest {
    @TempDir
    lateinit var root: Path

    private lateinit var scope: SdkBuildScope
    private lateinit var graph: PipelineGraph
    private lateinit var records: List<ObjectNode>
    private lateinit var native: String

    @BeforeEach
    fun loadTheRecordedReviewFrameExecution() {
        val project = root.toRealPath()
        val workspace = WorkspaceRef("course-review", project.toUri(), 1)
        val target =
            TargetRef(workspace, ":", "main", project.resolve("sarga").toString(), "project", SourceDialect.KOTLIN)
        scope = SdkBuildScope(project, target)
        val pipeline =
            ArtefactRef(
                project.resolve("workflows/review-frame.yaml").toUri(),
                "sarga-pipeline",
                "review",
                target,
                null,
                null,
            )
        val page = sdkPipelineFixture("blender-graph.json")
        val decoder = SdkResolvedPipelineGraph(pipeline)
        decoder.add(page)
        graph = decoder.build(sdkIdeText(page, "graphRevision"), sdkIdeText(page, "inputRevision"), null)
        records = recorded("blender-observe.json")
        native = sdkIdeText(records.last().required("result"), "runId")
    }

    @Test
    fun linksTheCompletedRenderToItsExactSceneCameraAndSettingsReceipts() {
        val observed = observe(records)
        val terminal = observed.last()
        val result = (terminal.terminal as Result.Success).value
        assertEquals(OperationPhase.COMPLETED, terminal.phase)
        assertEquals(graph.nodes.map { it.id }.toSet(), result.states.keys)
        assertTrue(result.states.values.all { it == OperationPhase.COMPLETED })
        assertEquals(4, result.evidence.size)
        val lineage = result.receiptLineage.associateBy { it.stageId }
        val scene = lineage.getValue("build-scene/materialize")
        val camera = lineage.getValue("build-camera/materialize")
        val settings = lineage.getValue("capture-scene-settings/materialize")
        val render = lineage.getValue("render-review/render")
        assertTrue(scene.dependencyReceiptIds.containsAll(listOf(camera.receipt.receiptId, settings.receipt.receiptId)))
        assertTrue(scene.receipt.receiptId in render.dependencyReceiptIds)
        assertEquals(native, render.receipt.nativeOperationId)
        assertEquals(terminal.operationId, render.receipt.producer)
    }

    @Test
    fun retainsVerifiedPredecessorsWhenTheRebuiltSceneFails() {
        val recovery = recorded("blender-recovery-observe.json")
        val run = sdkIdeText(recovery.last().required("result"), "runId")
        val observed = observe(recovery, run)
        val result = checkNotNull(observed.last { it.snapshot != null }.snapshot)
        val terminal = observed.last()
        assertEquals(OperationPhase.FAILED, terminal.phase)
        assertEquals(OperationPhase.REUSED, result.states["build-camera/materialize"])
        assertEquals(OperationPhase.REUSED, result.states["capture-scene-settings/materialize"])
        assertEquals(OperationPhase.FAILED, result.states["build-scene/materialize"])
        assertTrue(result.receiptLineage.all { it.receipt.nativeOperationId != run })
        assertTrue(result.evidence.isEmpty())
        assertFalse((terminal.terminal as Result.Failure).diagnostics.isEmpty())
    }

    @ParameterizedTest
    @ValueSource(strings = ["graph", "stage attribution", "state attribution", "undisclosed stage", "unknown state"])
    fun refusesAStageUpdateThatCannotBelongToTheAdmittedGraph(dimension: String) {
        val event = records.first()
        val result = event.required("result") as ObjectNode
        when (dimension) {
            "graph" -> {
                event.put("graphRevision", "other")
            }

            "stage attribution" -> {
                result.put("stageId", "other")
            }

            "state attribution" -> {
                result.put("state", "unexecuted")
            }

            "undisclosed stage" -> {
                event.put("stageId", "unreviewed")
                result.put("stageId", "unreviewed")
            }

            else -> {
                event.put("state", "unknown")
                result.put("state", "unknown")
            }
        }
        assertRejected(observe(records))
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "stage",
            "pipeline",
            "graph",
            "other run",
            "self dependency",
            "empty dependency",
            "different target",
            "changed receipt",
        ],
    )
    fun refusesInconsistentProducerOrReceiptEvidence(dimension: String) {
        val stage = records.first { it.path("result").path("receipts").size() > 0 }
        val item = stage.required("result").items("receipts").single() as ObjectNode
        val entry = item.required("workflow") as ObjectNode
        when (dimension) {
            "stage" -> item.put("stageId", "other")
            "pipeline" -> entry.put("pipelineRef", ":other")
            "graph" -> entry.put("graphRevision", "wrong")
            "other run" -> item.put("operationId", "other")
            "self dependency" -> item.putArray("dependencyReceiptIds").add(sdkIdeText(item, "receiptId"))
            "empty dependency" -> item.putArray("dependencyReceiptIds").add("")
            "different target" -> item.put("targetId", ":other")
            else -> item.put("digest", "0".repeat(64))
        }
        assertRejected(observe(records))
    }

    @ParameterizedTest
    @ValueSource(strings = ["pipelineRef", "graphRevision", "runId", "missing result"])
    fun refusesACompletedPipelineWithoutTheAdmittedIdentity(dimension: String) {
        val terminal = records.last()
        if (dimension == "missing result") {
            terminal.remove("result")
        } else {
            (terminal.required("result") as ObjectNode).put(dimension, "other")
        }
        val event = observe(records).last()
        assertEquals(OperationPhase.FAILED, event.phase)
        val failure = (event.terminal as Result.Failure).diagnostics.single()
        val expected =
            if (dimension == "missing result") {
                "Sarga ended a successful pipeline without an execution result."
            } else {
                "Sarga completed a different pipeline selection."
            }
        assertEquals(expected, failure.message)
    }

    private fun observe(
        rows: List<ObjectNode>,
        operationId: String = native,
    ): List<OperationEvent<PipelineRun>> {
        val operation =
            SdkOperation<PipelineRun>("pipeline") {
                val stream = SdkPipelineRunEvents(scope, ":review-frame", graph, operationId, this)
                rows.dropLast(1).forEach(stream::event)
                stream.finish(rows.last())
            }
        return operation.events().use { it.toList() }
    }

    private fun assertRejected(observed: List<OperationEvent<PipelineRun>>) {
        val terminal = observed.last()
        assertEquals(OperationPhase.FAILED, terminal.phase)
        assertTrue(terminal.outputs.isEmpty())
        assertEquals("sdk.operation", (terminal.terminal as Result.Failure).diagnostics.single().code)
    }

    private fun recorded(name: String): List<ObjectNode> = sdkPipelineFixture(name).map { it as ObjectNode }
}
