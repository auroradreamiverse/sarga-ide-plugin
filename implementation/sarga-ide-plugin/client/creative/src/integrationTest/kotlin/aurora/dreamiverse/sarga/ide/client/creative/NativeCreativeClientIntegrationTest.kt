package aurora.dreamiverse.sarga.ide.client.creative

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import aurora.dreamiverse.sarga.ide.integration.sarga.sdk.SargaSdkAdapter
import aurora.dreamiverse.sarga.ide.service.creative.artefacts.ArtefactService
import aurora.dreamiverse.sarga.ide.service.creative.assets.AssetService
import aurora.dreamiverse.sarga.ide.service.creative.media.MediaService
import aurora.dreamiverse.sarga.ide.service.creative.pipelines.PipelineService
import aurora.dreamiverse.sarga.ide.service.creative.storyboards.StoryboardService
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import java.nio.file.Path

@EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
class NativeCreativeClientIntegrationTest {
    @Test
    @Timeout(COURSE_PIPELINE_TIMEOUT_SECONDS)
    @EnabledIfEnvironmentVariable(named = "SARGA_UNREAL_HANDOFF_PROJECT", matches = ".+")
    fun reopensTheExactCourseAssetAndItsSeparateDescriptorStage() =
        withCourse("SARGA_UNREAL_HANDOFF_PROJECT") { client, target ->
            val lookup = PipelineQuery(target, "course", null, grant(target, "pipeline.discover"))
            val entry = success(client.discoverPipelines(lookup)).items.single { it.id == ":course-artefacts" }
            val selection =
                PipelineRequest(
                    target,
                    checkNotNull(entry.ref),
                    null,
                    emptyList(),
                    null,
                    grant(target, "pipeline.inspect"),
                    entry,
                )
            val graph = success(client.pipeline(selection))
            assertTrue(graph.handoffs.any { it.fromNode == "descriptor" && it.toNode == "blender-import" })

            val stage = selection.copy(graphRevision = graph.revision, grant = grant(target, "pipeline.stage"))
            val upstream = terminal(client.runPipeline(stage.copy(stageId = "descriptor")))
            val descriptor = upstream.stageReceipts.getValue("descriptor").single()
            assertEquals(descriptor, success(client.open(descriptor)).ref)

            val handoff = stage.copy(stageId = "blender-import", inputBindings = mapOf("project" to descriptor))
            val produced = terminal(client.runPipeline(handoff))
            assertEquals(OperationPhase.REUSED, produced.states["descriptor"])
            val mesh = produced.stageReceipts.getValue("blender-import").single()
            val receipt = success(client.open(mesh))
            val asset = success(client.asset(mesh))
            assertEquals(mesh, receipt.ref)
            assertEquals(mesh, asset.asset)
            assertTrue(checkNotNull(descriptor.receiptId) in receipt.dependencyReceiptIds)
            val dependency = checkNotNull(asset.provenance).dependencies.single { it.receiptId == descriptor.receiptId }
            assertEquals(descriptor.identity, dependency.digest)
        }

    @Test
    @EnabledIfEnvironmentVariable(named = "SARGA_UNREAL_HANDOFF_PROJECT", matches = ".+")
    fun reopensTheRetainedCourseMeshAndDescriptorReceipts() =
        withCourse("SARGA_UNREAL_HANDOFF_PROJECT") { client, target ->
            val query = ArtefactQuery(target, "sarga.artifact.uri", null, null)
            val retained = success(client.artefacts(query)).items
            val meshes =
                retained.filter {
                    it.metadata["stageId"] == "blender-import" && it.metadata["availability"] == "current"
                }
            val mesh = meshes.map { success(client.open(it.ref)) }.first { it.dependencyReceiptIds.isNotEmpty() }
            val descriptor =
                retained.single {
                    it.ref.receiptId in mesh.dependencyReceiptIds && it.metadata["stageId"] == "descriptor"
                }
            val opened = success(client.open(descriptor.ref))
            val asset = success(client.asset(mesh.ref))
            val upstream = checkNotNull(asset.provenance).dependencies.single { it.receiptId == opened.ref.receiptId }
            assertEquals(opened.ref.identity, upstream.digest)
            assertEquals(mesh.ref, asset.asset)
        }

    @Test
    @EnabledIfEnvironmentVariable(named = "SARGA_UNREAL_MEDIA_PROJECT", matches = ".+")
    fun opensTheSameCourseFrameAsAnArtefactAndMediaPreview() =
        withCourse("SARGA_UNREAL_MEDIA_PROJECT") { client, target ->
            val query = ArtefactQuery(target, "sarga-unreal-frame", null, null)
            val frame = success(client.artefacts(query)).items.first { it.metadata["availability"] == "current" }.ref
            val opened = success(client.open(frame))
            val media = success(client.preview(MediaRequest(target, frame, null, null, null, null, null)))

            assertEquals(frame, opened.ref)
            assertEquals(frame, media.source)
            assertEquals(frame, media.preview)
            assertEquals(frame.uri, media.resource)
            assertEquals("image", media.kind)
            assertEquals("current", media.metadata["availability"])
        }

    private fun withCourse(
        environment: String,
        run: (CreativeClient, TargetRef) -> Unit,
    ) {
        val root = Path.of(checkNotNull(System.getenv(environment))).toRealPath()
        val sdk = checkNotNull(System.getenv("SARGA_SDK_EXECUTABLE"))
        val target =
            TargetRef(
                WorkspaceRef("creative-course", root.toUri(), 1),
                ":",
                "course",
                sdk,
                "reviewed-course",
                SourceDialect.KOTLIN,
            )
        SargaSdkAdapter().use { adapter ->
            val providers = success(adapter.bind(target))
            val boards = StoryboardService(providers.storyboards)
            val media = MediaService(providers.media)
            val client =
                CreativeClient(
                    ArtefactService(providers.artefacts),
                    PipelineService(providers.pipelines),
                    AssetService(providers.assets),
                    boards,
                    media,
                    ShotPreviewFlow(boards, media),
                )
            run(client, target)
        }
    }

    private fun grant(
        target: TargetRef,
        action: String,
    ) = ActionGrant(target.workspace, action, true, target.graphFingerprint, "reviewed Course stage")

    private fun <T> terminal(operation: Operation<T>): T =
        operation.events().use { success(checkNotNull(it.toList().last().terminal)) }

    private fun <T> success(result: Result<T>): T =
        when (result) {
            is Result.Success -> result.value
            is Result.Failure -> error(result.diagnostics.joinToString { "${it.code}: ${it.message}" })
        }

    private companion object {
        const val COURSE_PIPELINE_TIMEOUT_SECONDS = 240L
    }
}
