package aurora.dreamiverse.sarga.ide.contract.shared.contracts

import aurora.dreamiverse.sarga.ide.adapter.languageserver.SargaClientComposition
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.assertInstanceOf
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

@EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
class NativeCreativeContractIntegrationTest {
    @TempDir
    lateinit var sandbox: Path

    @Test
    @Timeout(CREATIVE_TIMEOUT_SECONDS)
    @EnabledIfEnvironmentVariable(named = "SARGA_STORYBOARD_REVIEW_PROJECT", matches = ".+")
    fun bindsAnAvailableHarbourActionToTheExactReviewedBoardRevision() {
        val target = sampleTarget("SARGA_STORYBOARD_REVIEW_PROJECT", listOf("art", "audio", "boards", "fonts"))
        SargaClientComposition().use { composition ->
            val editor = requireSuccess(composition.bindClients(target)).creative
            val header = requireSuccess(editor.boards(target, null)).items.single()
            val board = requireSuccess(editor.board(header.board))
            val shot = requireSuccess(editor.shot(board.board, "arrival"))
            val actions = requireSuccess(editor.storyboardActions(StoryboardActionQuery(board.board)))
            val action = actions.single { it.id == "harbour-arrival" }
            assertEquals(board.board.identity, action.boardRevision)
            assertEquals("installed", action.profile)
            val reviewed = StoryboardProductionRequest(board.board, action, approve(target, "storyboard.run"))
            val untrusted = reviewed.copy(grant = reviewed.grant.copy(trusted = false))
            assertEquals("storyboard.unapproved", failure(terminalResult(editor.produceBoard(untrusted))))
            val stale = reviewed.copy(action = action.copy(boardRevision = action.revision))
            assertNotEquals(board.board.identity, stale.action.boardRevision)
            assertEquals("storyboard.action-selection", failure(terminalResult(editor.produceBoard(stale))))
            assertEquals(shot.media, requireSuccess(editor.shot(board.board, shot.id)).media)
        }
    }

    @Test
    @Timeout(IMAGE_PIPELINE_TIMEOUT_SECONDS)
    @EnabledIfEnvironmentVariable(named = "SARGA_IMAGE_REVIEW_PROJECT", matches = ".+")
    fun convertsTheExactSavedPngUsingTheAdvertisedRecipe() {
        val target = sampleTarget("SARGA_IMAGE_REVIEW_PROJECT", listOf("media"))
        SargaClientComposition().use { composition ->
            val editor = requireSuccess(composition.bindClients(target)).creative
            val source = verifyOriginal(editor, target)
            val asset = requireSuccess(editor.asset(source))
            val recipe = asset.recipes.single { it.id == ":picture/import/import" }
            assertEquals("import", recipe.action)
            assertEquals(source, asset.asset)
            assertTrue(recipe.inputs.isNotEmpty())
            assertTrue(recipe.outputs.isNotEmpty())
            val approval = approve(target, "asset.convert")
            val conversion = AssetConversion(source, target, recipe.id, null, approval, recipe)
            val rejected = conversion.copy(grant = approval.copy(trusted = false))
            assertEquals("asset.unapproved", failure(terminalResult(editor.convert(rejected))))

            val converted = requireSuccess(terminalResult(editor.convert(conversion)))
            val receipt = requireSuccess(editor.open(converted.asset))
            assertNotEquals(source.receiptId, receipt.ref.receiptId)
            assertTrue(checkNotNull(source.receiptId) in receipt.dependencyReceiptIds)
        }
    }

    private fun verifyOriginal(
        editor: CreativeClientApi,
        target: TargetRef,
    ): ArtefactRef {
        val discover = approve(target, "pipeline.discover")
        val registration =
            requireSuccess(
                editor.discoverPipelines(PipelineQuery(target, "picture", null, discover)),
            ).items.single()
        val ref = checkNotNull(registration.ref)
        val review =
            PipelineRequest(target, ref, null, emptyList(), null, approve(target, "pipeline.inspect"), registration)
        val graph = requireSuccess(editor.pipeline(review))
        val stage = graph.nodes.single { it.sdkStage?.operation == "image.verify" }
        val selection =
            review.copy(
                stageId = stage.id,
                graphRevision = graph.revision,
                grant = approve(target, "pipeline.stage"),
            )
        return requireSuccess(terminalResult(editor.runPipeline(selection))).stageReceipts.getValue(stage.id).single()
    }

    private fun sampleTarget(
        environment: String,
        resources: List<String>,
    ): TargetRef {
        val original = Path.of(checkNotNull(System.getenv(environment))).toRealPath()
        val inputs = listOf("src", "pipelines", "sarga.run.json", "sarga.build.json", "sarga.project.json")
        return projectTarget(copyProjectInputs(sandbox, original, inputs + resources), "main")
    }

    private fun failure(result: Result<*>): String = assertInstanceOf<Result.Failure>(result).diagnostics.single().code
}

private const val CREATIVE_TIMEOUT_SECONDS = 240L

private const val IMAGE_PIPELINE_TIMEOUT_SECONDS = 600L
