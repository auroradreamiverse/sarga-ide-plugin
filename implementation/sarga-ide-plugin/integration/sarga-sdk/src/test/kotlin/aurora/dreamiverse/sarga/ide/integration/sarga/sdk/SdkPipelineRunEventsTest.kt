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
    fun keepsTheSdkDiagnosticWithItsReportedStage() {
        val record = records.first().deepCopy()
        val stage = sdkIdeText(record, "stageId")
        (record.required("result") as ObjectNode)
            .putArray("diagnostics")
            .addObject()
            .put("code", "BLENDER_PLAN_REUSED")
            .put("message", "The camera plan is current.")
            .put("severity", "info")
        val observed = observe(listOf(record) + records.drop(1))
        val matches = observed.filter { event -> event.diagnostics.any { it.code == "BLENDER_PLAN_REUSED" } }
        assertEquals(listOf(stage), matches.map { it.stage })
    }

    @Test
    fun keepsOnlyTheIndividuallyReviewedSceneSettingsOutput() {
        val stage = "capture-scene-settings/materialize"
        val completion = records.last().deepCopy()
        val result = completion.required("result") as ObjectNode
        val reviewed = result.items("stages").single { sdkIdeText(it, "stageId") == stage }
        result.putArray("stages").add(reviewed)
        val events = records.dropLast(1).filter { sdkIdeText(it, "stageId") == stage } + listOf(completion)

        val terminal = observe(events, selectedStage = stage).last()
        val run = (terminal.terminal as Result.Success).value
        val receipt = run.stageReceipts.getValue(stage).single()
        assertEquals(mapOf(stage to OperationPhase.COMPLETED), run.states)
        assertEquals(listOf(receipt), terminal.outputs)
        assertEquals(listOf(stage), run.receiptLineage.map { it.stageId })
        assertEquals(native, receipt.nativeOperationId)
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
            "wrong declared format",
            "wrong declared revision",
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
            "wrong declared format" -> item.put("format", "sarga.artifact.uri")
            "wrong declared revision" -> item.put("formatVersion", 2)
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

    @ParameterizedTest
    @ValueSource(
        strings = [
            "completed stage repeats as running",
            "completed stage changes in final snapshot",
            "running stage becomes unexecuted",
        ],
    )
    fun refusesToReplaceAReportedTerminalStageOutcome(reason: String) {
        val started = reason == "running stage becomes unexecuted"
        val state = if (started) "running" else "completed"
        val index = records.indexOfFirst { it.path("state").textValue() == state }
        val stageId = sdkIdeText(records[index], "stageId")
        val observed =
            if (reason.endsWith("final snapshot")) {
                val final = records.last().required("result")
                val completed = final.items("stages").single { it.path("stageId").textValue() == stageId } as ObjectNode
                completed.put("state", "unexecuted")
                records
            } else {
                val changed = if (started) "unexecuted" else "running"
                val update = records[index].deepCopy().put("state", changed)
                (update.required("result") as ObjectNode).put("state", changed).putArray("receipts")
                records.take(index + 1) + listOf(update) + records.drop(index + 1)
            }

        val terminal = observe(observed).last()

        assertEquals(OperationPhase.FAILED, terminal.phase)
        val failure = terminal.terminal as Result.Failure
        assertEquals("Sarga changed an already reported pipeline stage outcome.", failure.diagnostics.single().message)
    }

    @ParameterizedTest
    @ValueSource(strings = ["running", "failed", "cancelled"])
    fun rejectsASuccessfulExecutionWithAnUnsuccessfulStage(state: String) {
        val terminal = records.last()
        val stage = terminal.required("result").items("stages").last() as ObjectNode
        stage.put("state", state).putArray("receipts")

        val final = observe(listOf(terminal)).last()

        assertEquals(OperationPhase.FAILED, final.phase)
        val failure = final.terminal as Result.Failure
        assertEquals(
            "Sarga reported an unsuccessful stage in a successful pipeline.",
            failure.diagnostics.single().message,
        )
    }

    @Test
    fun keepsTheNativeStageErrorWhenTheTerminalEnvelopeOmitsIt() {
        val recovery = recorded("blender-recovery-observe.json")
        val nativeId = sdkIdeText(recovery.last().required("result"), "runId")
        recovery.last().putArray("diagnostics")

        val observed = observe(recovery, nativeId)

        val terminal = observed.last()
        assertEquals(OperationPhase.FAILED, terminal.phase)
        val diagnostics = (terminal.terminal as Result.Failure).diagnostics
        assertEquals(listOf("CONTRACT_MISMATCH"), diagnostics.map { it.code })
        assertEquals(diagnostics, terminal.diagnostics)
        val snapshot = checkNotNull(observed.last { it.snapshot != null }.snapshot)
        assertEquals(OperationPhase.REUSED, snapshot.states["build-camera/materialize"])
        assertTrue(snapshot.receiptLineage.isNotEmpty())
    }

    @ParameterizedTest
    @ValueSource(strings = ["cancelled", "failed"])
    fun reportsAPipelineInterruptionWithoutDroppingVerifiedOutputs(outcome: String) {
        val completed = records.indexOfFirst { it.path("state").textValue() == "completed" }
        val terminal = records.last().put("status", outcome)
        terminal.putNull("result").putArray("diagnostics")

        val observed = observe(records.take(completed + 1) + listOf(terminal))

        val final = observed.last()
        val cancelled = outcome == "cancelled"
        assertEquals(if (cancelled) OperationPhase.CANCELLED else OperationPhase.FAILED, final.phase)
        assertEquals(
            listOf(if (cancelled) SDK_CANCELLED_CODE else "pipeline.execution"),
            final.diagnostics.map { it.code },
        )
        assertEquals(1, final.outputs.size)
        assertEquals(completedReceipt(records[completed]), final.outputs.single().receiptId)
    }

    @ParameterizedTest
    @ValueSource(strings = ["duplicate", "omitted", "omitted stage selection", "skipped stage selection"])
    fun requiresAnUnambiguousTerminalRecordForTheReviewedExecution(dimension: String) {
        val terminal = records.last()
        val stages = (terminal.required("result") as ObjectNode).withArray("stages")
        val last = stages.last() as ObjectNode
        val requested = sdkIdeText(last, "stageId").takeIf { dimension.endsWith("stage selection") }
        val expected =
            when (dimension) {
                "duplicate" -> {
                    stages.add(last.deepCopy())
                    "Sarga repeated a stage in the final pipeline result."
                }

                "skipped stage selection" -> {
                    last.put("state", "unexecuted").putArray("receipts")
                    "Sarga skipped the individually reviewed pipeline stage."
                }

                else -> {
                    stages.remove(stages.size() - 1)
                    "Sarga omitted a reviewed stage from the successful pipeline result."
                }
            }
        val events = observe(listOf(terminal), selectedStage = requested)
        assertRejected(events)
        val result = events.last().terminal as Result.Failure
        assertEquals(expected, result.diagnostics.single().message)
    }

    @Test
    fun keepsTheRealRenderReceiptWhenAnInitiallyUnexecutedStageLaterRuns() {
        val index = records.indexOfFirst { it.path("state").textValue() == "running" }
        val pending = records[index].deepCopy().put("state", "unexecuted")
        (pending.required("result") as ObjectNode).put("state", "unexecuted").putArray("receipts")
        val updates = records.take(index) + listOf(pending) + records.drop(index)
        val terminal = observe(updates).last()

        val result = (terminal.terminal as Result.Success).value
        val selected = sdkIdeText(pending, "stageId")
        assertEquals(OperationPhase.COMPLETED, result.states[selected])
        assertTrue(result.evidence.isNotEmpty())
    }

    private fun completedReceipt(event: ObjectNode): String =
        sdkIdeText(event.required("result").items("receipts").single(), "receiptId")

    private fun observe(
        rows: List<ObjectNode>,
        operationId: String = native,
        selectedStage: String? = null,
    ): List<OperationEvent<PipelineRun>> {
        val operation =
            SdkOperation<PipelineRun>("pipeline") {
                val stream = SdkPipelineRunEvents(scope, ":review-frame", graph, operationId, this, selectedStage)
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
}

private fun recorded(name: String): List<ObjectNode> = sdkPipelineFixture(name).map { it as ObjectNode }
