package aurora.dreamiverse.sarga.ide.service.creative.assets

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.AssetConversion
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.AssetView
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
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat

@EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
@EnabledIfEnvironmentVariable(named = "SARGA_UNREAL_ASSET_REVIEW_PROJECT", matches = ".+")
@Timeout(UNREAL_ASSET_TIMEOUT_SECONDS)
class UnrealAssetServiceIntegrationTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun appliesBothReviewedUnrealRecipesAndReopensTheExactPriorReceipt() {
        val target = copyCourse()
        val (imported, reimported) =
            SargaSdkAdapter().use { sdk ->
                val providers = value(sdk.bind(target))
                val project = produce(providers.pipelines, target, "descriptor", "project")
                val source = produce(providers.pipelines, target, "source", "asset")
                val service = AssetService(providers.assets)
                val first = convert(service, target, "import", source)
                assertDependencies(first, project, source)

                val second = convert(service, target, "reimport", first.asset)
                assertNotEquals(first.asset.receiptId, second.asset.receiptId)
                assertDependencies(second, project, source, first.asset)
                first.asset to second.asset
            }

        SargaSdkAdapter().use { fresh ->
            val service = AssetService(value(fresh.bind(target)).assets)
            val reopened = value(service.inspect(reimported))
            assertEquals(reimported, reopened.asset)
            val prior = checkNotNull(reopened.provenance).dependencies.single { it.receiptId == imported.receiptId }
            assertEquals(imported.identity, prior.digest)
        }
    }

    private fun convert(
        service: AssetService,
        target: TargetRef,
        action: String,
        anchor: ArtefactRef,
    ): AssetView {
        val recipe = value(service.inspect(anchor)).recipes.single { it.action == action }
        assertTrue(recipe.prerequisites.isEmpty())
        val request = AssetConversion(anchor, target, recipe.id, null, grant(target, "asset.convert"), recipe)
        val operation = service.convert(request)
        val result = completed(operation)
        assertEquals(operation.id, result.asset.producer)
        assertEquals(recipe.settings, result.settings)
        return result
    }

    private fun assertDependencies(
        view: AssetView,
        vararg expected: ArtefactRef,
    ) {
        val dependencies = checkNotNull(view.provenance).dependencies.associate { it.receiptId to it.digest }
        assertEquals(expected.associate { checkNotNull(it.receiptId) to it.identity }, dependencies)
    }

    private fun produce(
        pipelines: SdkPipelineAccess,
        target: TargetRef,
        stage: String,
        output: String,
    ): ArtefactRef {
        val query = PipelineQuery(target, "course", null, grant(target, "pipeline.discover"))
        val entry = value(pipelines.discover(query)).items.single { it.id == ":course-artefacts" }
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
        val graph = value(pipelines.graph(selection))
        val reviewed =
            selection.copy(stageId = stage, graphRevision = graph.revision, grant = grant(target, "pipeline.stage"))
        val result = completed(pipelines.run(reviewed))
        return result.receiptLineage.single { it.stageId == stage && it.outputId == output }.receipt
    }

    private fun copyCourse(): TargetRef {
        val source = Path.of(checkNotNull(System.getenv("SARGA_UNREAL_ASSET_REVIEW_PROJECT"))).toRealPath()
        val project = root.toRealPath()
        val files =
            listOf(
                "sarga.project.json",
                "sarga.run.json",
                "sarga.build.json",
                "course-artefacts.yaml",
                "Beacon.blend",
                "blender-package.local.properties",
            )
        files.forEach { Files.copy(source.resolve(it), project.resolve(it)) }
        for (directory in listOf("src", "build/plans")) {
            Files.createDirectories(project.resolve(directory).parent)
            Files.walk(source.resolve(directory)).use { paths ->
                paths.forEach { path -> Files.copy(path, project.resolve(source.relativize(path))) }
            }
        }
        val bytes = Files.readAllBytes(project.resolve("sarga.project.json"))
        val fingerprint = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))
        val sdk = checkNotNull(System.getenv("SARGA_SDK_EXECUTABLE"))
        val workspace = WorkspaceRef("unreal-recipe", project.toUri(), 1L)
        return TargetRef(workspace, ":", "course", sdk, fingerprint, SourceDialect.KOTLIN)
    }

    private fun grant(
        target: TargetRef,
        action: String,
    ): ActionGrant = ActionGrant(target.workspace, action, true, target.graphFingerprint, "approved")

    private fun <T> completed(operation: Operation<T>): T =
        value(checkNotNull(operation.events().use { it.toList().last().terminal }))

    private fun <T> value(result: Result<T>): T =
        when (result) {
            is Result.Success -> result.value
            is Result.Failure -> error(result.diagnostics.joinToString { it.message })
        }
}

private const val UNREAL_ASSET_TIMEOUT_SECONDS = 600L
