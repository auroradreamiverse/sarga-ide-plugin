package aurora.dreamiverse.sarga.ide.service.creative.assets

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.AssetConversion
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.AssetQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkPipelineAccess
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import aurora.dreamiverse.sarga.ide.integration.sarga.sdk.SargaSdkAdapter
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat
import javax.imageio.ImageIO

@EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
@EnabledIfEnvironmentVariable(named = "SARGA_IMAGE_REVIEW_PROJECT", matches = ".+")
@Timeout(IMAGE_RECIPE_TIMEOUT_SECONDS)
class ImageAssetServiceIntegrationTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun convertsTheReviewedImageAndReopensTheDerivedReceipt() {
        val target = copyImageFixture()
        val output =
            SargaSdkAdapter().use { adapter ->
                val providers = value(adapter.bind(target))
                val source = verifySourceImage(providers.pipelines, target)
                val service = AssetService(providers.assets)
                val library =
                    AssetQuery(target, " ", " ", null, null, graphUsage = " ", operationId = source.nativeOperationId)
                val search = value(service.search(library))
                assertTrue(search.items.any { it.asset.receiptId == source.receiptId })

                val inspected = value(service.inspect(source))
                assertEquals(source, inspected.asset)
                val recipe = inspected.recipes.single { it.action == "import" }
                assertTrue(recipe.prerequisites.isEmpty())
                val conversion =
                    AssetConversion(source, target, recipe.id, null, grant(target, "asset.convert"), recipe)
                refusesAlteredRecipe(service, conversion)
                val operation = service.convert(conversion)
                val converted = value(last(operation))
                assertEquals(operation.id, converted.asset.producer)
                assertEquals(listOf(source), converted.dependencies)
                assertEquals(recipe.settings, converted.settings)
                val saved = value(providers.artefacts.open(converted.asset))
                assertTrue(source.receiptId in saved.dependencyReceiptIds)
                val media = Path.of(saved.ref.uri).resolve("media")
                val picture = Files.list(media).use { it.filter(Files::isRegularFile).findFirst().orElseThrow() }
                assertTrue(checkNotNull(ImageIO.read(picture.toFile())).width > 0)
                saved
            }

        SargaSdkAdapter().use { reopened ->
            val saved = value(value(reopened.bind(target)).artefacts.open(output.ref))
            assertEquals(output.ref, saved.ref)
            assertEquals(output.dependencyReceiptIds, saved.dependencyReceiptIds)
        }
    }

    private fun refusesAlteredRecipe(
        service: AssetService,
        conversion: AssetConversion,
    ) {
        val altered =
            listOf(
                conversion.copy(recipe = "earlier-recipe"),
                conversion.copy(source = conversion.source.copy(receiptId = null)),
                conversion.copy(destination = root.resolve("unreviewed.png").toUri()),
            )
        for (request in altered) {
            val failure = assertInstanceOf(Result.Failure::class.java, last(service.convert(request)))
            assertEquals("asset.conversion-selection", failure.diagnostics.single().code)
        }
    }

    private fun verifySourceImage(
        pipelines: SdkPipelineAccess,
        target: TargetRef,
    ): ArtefactRef {
        val entry =
            value(
                pipelines.discover(PipelineQuery(target, "picture", null, grant(target, "pipeline.discover"))),
            ).items.single()
        val source = checkNotNull(entry.ref)
        val request =
            PipelineRequest(target, source, null, emptyList(), null, grant(target, "pipeline.inspect"), entry)
        val graph = value(pipelines.graph(request))
        val stage = graph.nodes.single { it.sdkStage?.operation == "image.verify" }
        val reviewed =
            request.copy(
                stageId = stage.id,
                graphRevision = graph.revision,
                grant = grant(target, "pipeline.stage"),
            )
        return value(last(pipelines.run(reviewed))).stageReceipts.getValue(stage.id).single()
    }

    private fun copyImageFixture(): TargetRef {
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
        val workspace = WorkspaceRef("image-recipe", project.toUri(), 1L)
        val sdk = checkNotNull(System.getenv("SARGA_SDK_EXECUTABLE"))
        val bytes = Files.readAllBytes(project.resolve("sarga.project.json"))
        val fingerprint = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))
        return TargetRef(workspace, ":", "main", sdk, fingerprint, SourceDialect.KOTLIN)
    }

    private fun grant(
        target: TargetRef,
        action: String,
    ): ActionGrant = ActionGrant(target.workspace, action, true, target.graphFingerprint, "approved")

    private fun <T> last(operation: Operation<T>): Result<T> =
        checkNotNull(operation.events().use { it.toList().last().terminal })

    private fun <T> value(result: Result<T>): T =
        when (result) {
            is Result.Success -> result.value
            is Result.Failure -> error(result.diagnostics.joinToString { it.message })
        }
}

private const val IMAGE_RECIPE_TIMEOUT_SECONDS = 600L
