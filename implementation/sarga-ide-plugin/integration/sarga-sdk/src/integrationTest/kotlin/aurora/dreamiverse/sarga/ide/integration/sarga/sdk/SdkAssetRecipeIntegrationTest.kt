package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.AssetConversion
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkPipelineAccess
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.ImageIO

@EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
@EnabledIfEnvironmentVariable(named = "SARGA_IMAGE_REVIEW_PROJECT", matches = ".+")
class SdkAssetRecipeIntegrationTest {
    @TempDir
    lateinit var root: Path

    @Test
    @Timeout(IMAGE_RECIPE_TIMEOUT_SECONDS)
    fun appliesTheReviewedImageImportRecipeAndReopensTheDerivedReceipt() {
        val project = copyImageFixture()
        val target =
            TargetRef(
                WorkspaceRef("image-recipe", project.toUri(), 1L),
                ":",
                "main",
                checkNotNull(System.getenv("SARGA_SDK_EXECUTABLE")),
                sdkFixtureDigest(project.resolve("sarga.project.json")),
                SourceDialect.KOTLIN,
            )
        val review =
            ActionGrant(target.workspace, "pipeline.discover", true, target.graphFingerprint, "approved")
        val output =
            SargaSdkAdapter().use { adapter ->
                val providers = courseValue(adapter.bind(target))
                val source = verifySourceImage(providers.pipelines, target, review)
                val assets = providers.assets
                val recipe = courseValue(assets.inspect(source)).recipes.single { it.action == "import" }
                assertTrue(recipe.prerequisites.isEmpty())

                val grant = review.copy(action = "asset.convert")
                val conversion = AssetConversion(source, target, recipe.id, null, grant, recipe)
                val declined = courseTerminal(assets.convert(conversion.copy(grant = grant.copy(trusted = false))))
                assertEquals("asset.unapproved", (declined as Result.Failure).diagnostics.single().code)
                val converted = courseValue(courseTerminal(assets.convert(conversion)))
                val saved = courseValue(providers.artefacts.open(converted.asset))
                assertEquals(listOf(source), converted.dependencies)
                assertEquals(recipe.settings, converted.settings)
                assertTrue(source.receiptId in saved.dependencyReceiptIds)
                val media = Path.of(saved.ref.uri).resolve("media")
                val image = Files.list(media).use { it.filter(Files::isRegularFile).findFirst().orElseThrow() }
                assertTrue(checkNotNull(ImageIO.read(image.toFile())).width > 0)
                saved
            }

        SargaSdkAdapter().use { reopened ->
            val providers = courseValue(reopened.bind(target))
            val saved = courseValue(providers.artefacts.open(output.ref))
            assertEquals(output.ref, saved.ref)
            assertEquals(output.dependencyReceiptIds, saved.dependencyReceiptIds)
        }
    }

    private fun verifySourceImage(
        pipelines: SdkPipelineAccess,
        target: TargetRef,
        review: ActionGrant,
    ): ArtefactRef {
        val entry = courseValue(pipelines.discover(PipelineQuery(target, "picture", null, review))).items.single()
        val inspect =
            PipelineRequest(
                target,
                checkNotNull(entry.ref),
                null,
                emptyList(),
                null,
                review.copy(action = "pipeline.inspect"),
                entry,
            )
        val graph = courseValue(pipelines.graph(inspect))
        val verify = graph.nodes.single { it.sdkStage?.operation == "image.verify" }
        val stage =
            inspect.copy(
                stageId = verify.id,
                graphRevision = graph.revision,
                grant = review.copy(action = "pipeline.stage"),
            )
        val result = courseValue(courseTerminal(pipelines.run(stage)))
        return result.stageReceipts.getValue(verify.id).single()
    }

    private fun copyImageFixture(): Path {
        val source = Path.of(checkNotNull(System.getenv("SARGA_IMAGE_REVIEW_PROJECT"))).toRealPath()
        val project = root.toRealPath()
        listOf("sarga.build.json", "sarga.run.json", "sarga.project.json").forEach { manifest ->
            Files.copy(source.resolve(manifest), project.resolve(manifest))
        }
        for (directory in listOf("src", "media", "pipelines")) {
            Files.walk(source.resolve(directory)).use { paths ->
                paths.forEach { path -> Files.copy(path, project.resolve(source.relativize(path))) }
            }
        }
        return project
    }

    private companion object {
        const val IMAGE_RECIPE_TIMEOUT_SECONDS = 600L
    }
}
