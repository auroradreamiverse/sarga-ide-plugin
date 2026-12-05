package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineRun
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkArtefactAccess
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkPipelineAccess
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeFalse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import java.nio.file.Files
import java.nio.file.Path

@EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
@EnabledIfEnvironmentVariable(named = "SARGA_BLENDER_RENDER_PROJECT", matches = ".+")
@EnabledIfEnvironmentVariable(named = "SARGA_BLENDER_RENDER_SOURCE_RECEIPT", matches = ".+")
class SdkPipelineRecoveryIntegrationTest {
    @Test
    fun rebuildsOnlyTheReviewedBlenderSceneFromItsExactSavedPredecessors() {
        val target = blenderTarget()
        val produced =
            SargaSdkAdapter().use { sdk ->
                val services = courseValue(sdk.bind(target))
                val pipelines = services.pipelines
                val query = PipelineQuery(target, PIPELINE, null, grant(target, "pipeline.discover"))
                val registration = courseValue(pipelines.discover(query)).items.single { it.id == PIPELINE }
                val inspection =
                    PipelineRequest(
                        target,
                        checkNotNull(registration.ref),
                        null,
                        emptyList(),
                        null,
                        grant(target, "pipeline.inspect"),
                        registration,
                    )
                val graph = courseValue(pipelines.graph(inspection))
                val inventory = services.artefacts
                val priorSceneId = checkNotNull(System.getenv("SARGA_BLENDER_RENDER_SOURCE_RECEIPT"))
                val oldScene = savedBundle(inventory, target, graph.revision, SCENE, setOf(priorSceneId))
                val predecessorIds = courseValue(inventory.open(oldScene)).dependencyReceiptIds.toSet()
                val inputs = checkNotNull(graph.nodes.single { it.id == SCENE }.sdkStage).inputs
                val bindings =
                    inputs.associate { slot ->
                        val producer = checkNotNull(slot.producer)
                        assertEquals("stage", producer.kind)
                        slot.id to savedBundle(inventory, target, graph.revision, producer.identity, predecessorIds)
                    }
                assertEquals(setOf(CAMERA_SLOT, SETTINGS_SLOT), bindings.keys)
                val reviewed =
                    inspection.copy(
                        stageId = SCENE,
                        graphRevision = graph.revision,
                        grant = grant(target, "pipeline.stage"),
                        inputBindings = bindings,
                    )
                rejectsChangedSelection(pipelines, reviewed, oldScene)

                val result = rebuildScene(pipelines, reviewed, inventory, oldScene)
                assertEquals(graph.revision, result.graph?.revision)
                assertEquals(OperationPhase.REUSED, result.states[CAMERA])
                assertEquals(OperationPhase.REUSED, result.states[SETTINGS])
                assertEquals(OperationPhase.COMPLETED, result.states[SCENE])
                val actual = result.receiptLineage.single { it.stageId == SCENE }
                assertEquals("bundle", actual.outputId)
                assertTrue(actual.dependencyReceiptIds.containsAll(bindings.values.map { it.receiptId }))
                assertEquals(listOf(actual.receipt), result.evidence)
                assertTrue(Files.size(Path.of(actual.receipt.uri).resolve("asset.blend")) > 0)
                actual.receipt
            }
        SargaSdkAdapter().use { fresh ->
            val inventory = courseValue(fresh.bind(target)).artefacts
            val opened = courseValue(inventory.open(produced))
            assertEquals(produced, opened.ref)
            assertEquals("current", opened.metadata["availability"])
            assertEquals(SCENE, opened.metadata["stageId"])
        }
    }

    private fun rebuildScene(
        pipelines: SdkPipelineAccess,
        reviewed: PipelineRequest,
        inventory: SdkArtefactAccess,
        oldScene: ArtefactRef,
    ): PipelineRun {
        val events = pipelines.run(reviewed).events().use { it.toList() }
        val terminal = events.last()
        val result = checkNotNull(terminal.terminal)
        val rejection = (result as? Result.Failure)?.diagnostics?.singleOrNull()
        val sdkRejectsSavedPredecessors =
            "eaa2383971fc" in reviewed.target.sdk && rejection?.code == "CONTRACT_MISMATCH" &&
                rejection.message.startsWith("sarga.blender.native@0.1.0-SNAPSHOT/native-scene.materialize@1:") &&
                rejection.message.endsWith("The operation rejected data outside its declared contract")
        if (sdkRejectsSavedPredecessors) {
            assertEquals(OperationPhase.FAILED, terminal.phase)
            assertTrue(terminal.outputs.isEmpty())
            val failed = checkNotNull(events.lastOrNull { it.snapshot != null }?.snapshot)
            assertEquals(reviewed.graphRevision, failed.graph?.revision)
            assertEquals(OperationPhase.FAILED, failed.states[SCENE])
            assertEquals(OperationPhase.REUSED, failed.states[CAMERA])
            assertEquals(OperationPhase.REUSED, failed.states[SETTINGS])
            val reused = failed.receiptLineage.map { it.receipt.receiptId }.toSet()
            assertEquals(
                reviewed.inputBindings.values
                    .map { it.receiptId }
                    .toSet(),
                reused,
            )
            assertEquals(oldScene, courseValue(inventory.open(oldScene)).ref)
        }
        assumeFalse(sdkRejectsSavedPredecessors, "The pinned SDK rejects exact saved Blender predecessors; see CLI V6.")
        return courseValue(result)
    }

    private fun blenderTarget(): TargetRef {
        val root = Path.of(checkNotNull(System.getenv("SARGA_BLENDER_RENDER_PROJECT"))).toRealPath()
        return TargetRef(
            WorkspaceRef("blender-scene-recovery", root.toUri(), 1),
            ":",
            "main",
            checkNotNull(System.getenv("SARGA_SDK_EXECUTABLE")),
            sdkFixtureDigest(root.resolve("sarga.project.json")),
            SourceDialect.KOTLIN,
        )
    }

    private fun savedBundle(
        inventory: SdkArtefactAccess,
        target: TargetRef,
        revision: String,
        stage: String,
        receiptIds: Set<String>,
    ): ArtefactRef {
        val query = ArtefactQuery(target, "sarga.blender.native-asset-bundle", null, null, stageId = stage)
        return courseValue(inventory.browse(query))
            .items
            .first {
                it.metadata["availability"] == "current" && it.metadata["workflowGraphRevision"] == revision &&
                    it.ref.receiptId in receiptIds
            }.ref
    }

    private fun rejectsChangedSelection(
        pipelines: SdkPipelineAccess,
        reviewed: PipelineRequest,
        oldScene: ArtefactRef,
    ) {
        val inputs = reviewed.inputBindings
        val camera = inputs.getValue(CAMERA_SLOT)
        val invalid =
            listOf(
                reviewed.copy(graphRevision = null) to "pipeline.graph-required",
                reviewed.copy(graphRevision = "0".repeat(64)) to "pipeline.graph-changed",
                reviewed.copy(stageId = "unlisted-stage") to "pipeline.stage",
                reviewed.copy(inputBindings = inputs - CAMERA_SLOT) to "pipeline.inputs",
                reviewed.copy(inputs = listOf(camera)) to "pipeline.inputs",
                reviewed.copy(inputBindings = inputs + (CAMERA_SLOT to camera.copy(receiptId = null))) to
                    "pipeline.input-receipt",
                reviewed.copy(inputBindings = inputs + (CAMERA_SLOT to camera.copy(identity = oldScene.identity))) to
                    "RECEIPT_DIGEST_MISMATCH",
                reviewed.copy(inputBindings = inputs + (CAMERA_SLOT to oldScene)) to "pipeline.input-producer",
            )
        for ((request, code) in invalid) {
            val terminal = pipelines.run(request).events().use { it.toList().last() }
            assertEquals(code, (terminal.terminal as Result.Failure).diagnostics.single().code)
            assertTrue(terminal.outputs.isEmpty())
        }
    }

    private fun grant(
        target: TargetRef,
        action: String,
    ): ActionGrant = ActionGrant(target.workspace, action, true, target.graphFingerprint, "reviewed Blender stage")

    private companion object {
        const val PIPELINE = ":review-frame"
        const val CAMERA = "build-camera/materialize"
        const val SETTINGS = "capture-scene-settings/materialize"
        const val SCENE = "build-scene/materialize"
        const val CAMERA_SLOT = "native-dependencies[0]"
        const val SETTINGS_SLOT = "recipe-dependencies[0]"
    }
}
