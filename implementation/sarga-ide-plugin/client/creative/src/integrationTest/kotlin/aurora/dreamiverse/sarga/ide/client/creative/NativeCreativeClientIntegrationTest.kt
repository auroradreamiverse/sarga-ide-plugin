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
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardActionQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardProductionRequest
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
import java.time.Duration
import javax.imageio.ImageIO

@EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
class NativeCreativeClientIntegrationTest {
    @Test
    @Timeout(COURSE_PIPELINE_TIMEOUT_SECONDS)
    @EnabledIfEnvironmentVariable(named = "SARGA_UNREAL_HANDOFF_PROJECT", matches = ".+")
    fun reopensTheExactCourseAssetAndItsSeparateDescriptorStage() =
        withProject("SARGA_UNREAL_HANDOFF_PROJECT") { client, target ->
            val selection = pipelineSelection(client, target)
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
        withProject("SARGA_UNREAL_HANDOFF_PROJECT") { client, target ->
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

            val selection = pipelineSelection(client, target)
            assertEquals(selection.pipeline, success(client.pipeline(selection)).pipeline)
            val denied = client.runPipeline(selection.copy(stageId = "descriptor"))
            assertEquals("pipeline.unapproved", failure(denied))
        }

    @Test
    @EnabledIfEnvironmentVariable(named = "SARGA_UNREAL_MEDIA_PROJECT", matches = ".+")
    fun opensTheSameCourseFrameAsAnArtefactAndMediaPreview() =
        withProject("SARGA_UNREAL_MEDIA_PROJECT") { client, target ->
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

    @Test
    @EnabledIfEnvironmentVariable(named = "SARGA_UNREAL_STORYBOARD_PROJECT", matches = ".+")
    fun opensTheFirstRetainedFrameFromEachSelectedArrivalOutput() {
        val environment = "SARGA_UNREAL_STORYBOARD_PROJECT"
        val board =
            withProject(environment, "boards") { client, target ->
                success(client.boards(target, null)).items.single { it.title == "Arrival" }.board
            }
        withProject(environment, "boards") { client, _ ->
            val shot = success(client.shot(board, "arrival"))
            val position = shot.start ?: Duration.ZERO
            val outputs = shot.media.filter { it.format == "unreal.storyboard.media" }
            assertEquals(2, outputs.map { it.receiptId }.toSet().size)
            val kinds =
                outputs.map { receipt ->
                    val evidence = shot.savedPreviews.single { it.content.receiptId == receipt.receiptId }
                    val first = evidence.ranges.single().start
                    assertEquals(8L, first)
                    val view = success(client.shotPreview(board, shot.id, position, receipt))
                    val direct = MediaRequest(checkNotNull(receipt.target), receipt, "main", first, first, null, null)
                    val expected = success(client.preview(direct))
                    val frame = checkNotNull(view.preview)
                    assertEquals(expected.preview, frame)
                    assertEquals(frame.uri, view.resource)
                    assertEquals("image", view.kind)
                    assertEquals(receipt.receiptId, view.metadata["mediaReceiptId"])
                    assertEquals(board.identity, view.metadata["boardRevision"])
                    assertEquals(shot.id, view.metadata["shot"])
                    assertTrue(checkNotNull(ImageIO.read(Path.of(frame.uri).toFile())).width > 0)
                    assertEquals(evidence.profileId, view.profile)
                    view.settings.getValue("kind")
                }
            assertEquals(setOf("cutscene", "animatic"), kinds.toSet())
        }
    }

    @Test
    @Timeout(COURSE_PIPELINE_TIMEOUT_SECONDS)
    @EnabledIfEnvironmentVariable(named = "SARGA_STORYBOARD_REVIEW_PROJECT", matches = ".+")
    fun keepsTheAuthoredHarbourReviewAndDeniesAnUnapprovedProduction() =
        withProject("SARGA_STORYBOARD_REVIEW_PROJECT", "main") { client, target ->
            val board = success(client.boards(target, null)).items.single { it.title == "Harbour review" }.board
            val action =
                success(client.storyboardActions(StoryboardActionQuery(board))).single { it.id == "harbour-arrival" }
            assertEquals(board.identity, action.boardRevision)
            assertEquals("installed", action.profile)
            val approval = grant(target, "storyboard.run").copy(trusted = false)
            val denied = client.produceBoard(StoryboardProductionRequest(board, action, approval))
            assertEquals("storyboard.unapproved", failure(denied))
        }

    private fun pipelineSelection(
        client: CreativeClient,
        target: TargetRef,
    ): PipelineRequest {
        val lookup = PipelineQuery(target, "course", null, grant(target, "pipeline.discover"))
        val entry = success(client.discoverPipelines(lookup)).items.single { it.id == ":course-artefacts" }
        return PipelineRequest(
            target,
            checkNotNull(entry.ref),
            null,
            emptyList(),
            null,
            grant(target, "pipeline.inspect"),
            entry,
        )
    }

    private fun <T> withProject(
        environment: String,
        name: String = "course",
        run: (CreativeClient, TargetRef) -> T,
    ): T {
        val root = Path.of(checkNotNull(System.getenv(environment))).toRealPath()
        val sdk = checkNotNull(System.getenv("SARGA_SDK_EXECUTABLE"))
        val target =
            TargetRef(
                WorkspaceRef("creative-review", root.toUri(), 1),
                ":",
                name,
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
            return run(client, target)
        }
    }

    private fun grant(
        target: TargetRef,
        action: String,
    ) = ActionGrant(target.workspace, action, true, target.graphFingerprint, "reviewed Course stage")

    private fun <T> terminal(operation: Operation<T>): T =
        operation.events().use { success(checkNotNull(it.toList().last().terminal)) }

    private fun failure(operation: Operation<*>): String =
        operation.events().use { events ->
            val terminal = events.toList().last().terminal as Result.Failure
            terminal.diagnostics.single().code
        }

    private fun <T> success(result: Result<T>): T =
        when (result) {
            is Result.Success -> result.value
            is Result.Failure -> error(result.diagnostics.joinToString { "${it.code}: ${it.message}" })
        }

    private companion object {
        const val COURSE_PIPELINE_TIMEOUT_SECONDS = 240L
    }
}
