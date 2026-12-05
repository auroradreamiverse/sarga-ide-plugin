package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.AssetConversion
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.AssetView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineRun
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import com.fasterxml.jackson.databind.ObjectMapper
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

@EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
@Timeout(ASSET_WORKFLOW_TIMEOUT)
class SdkUnrealAssetRecipeIntegrationTest {
    @TempDir
    lateinit var workspace: Path

    @Test
    @EnabledIfEnvironmentVariable(named = "SARGA_UNREAL_ASSET_REVIEW_PROJECT", matches = ".+")
    fun preservesTheBlenderProjectAndPriorReceiptOnTheSameUnrealPackage() {
        val course = copyCourse("SARGA_UNREAL_ASSET_REVIEW_PROJECT", "Beacon.blend", "blender-package.local.properties")
        val project = courseValue(stage(course, "descriptor")).output("descriptor", "project")
        val source = courseValue(stage(course, "source")).output("source", "asset")
        val inputs = mapOf("project" to project, "asset" to source)
        val imported = materialize(course, "import", source, inputs)
        val reimported = materialize(course, "reimport", imported, inputs + ("prior" to imported))

        assertNotEquals(imported.receiptId, reimported.receiptId)
        SargaSdkAdapter().use { fresh ->
            val assets = courseValue(fresh.bind(course.target)).assets
            assertPackage(courseValue(assets.inspect(imported)), project, source)
            assertPackage(courseValue(assets.inspect(reimported)), project, source, imported)
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "SARGA_UNREAL_ASSET_TEXTURE_PROJECT", matches = ".+")
    fun reportsTheMissingBlenderTextureFromTheAuthoredUnrealImport() {
        val course = copyCourse("SARGA_UNREAL_ASSET_TEXTURE_PROJECT", "Beacon.gltf")
        val project = courseValue(stage(course, "descriptor")).output("descriptor", "project")
        val failure = stage(course, "blender-import", mapOf("project" to project)) as Result.Failure
        val missing = failure.diagnostics.single { it.message.contains("BeaconEnamel.png") }
        val source = checkNotNull(missing.sourceLocation)
        assertEquals("src/main/sarga/example/Course.sarga", source.file)
        assertEquals(IMPORT_SOURCE_LINE, source.line)
        assertEquals(IMPORT_SOURCE_COLUMN, source.column)
        assertTrue(missing.logReferences.any { it.endsWith("unreal-editor.log") })
    }

    private fun materialize(
        course: SdkCourseDebugFixture,
        action: String,
        anchor: ArtefactRef,
        inputs: Map<String, ArtefactRef>,
    ): ArtefactRef =
        SargaSdkAdapter().use { sdk ->
            val assets = courseValue(sdk.bind(course.target)).assets
            val asset = courseValue(assets.inspect(anchor))
            val recipe = asset.recipes.singleOrNull { it.action == action }
            val stage = "blender-$action"
            if (recipe == null) {
                courseValue(stage(course, stage, inputs)).output(stage, "content")
            } else {
                val native = checkNotNull(recipe.native)
                val pins = mapOf("asset" to native.source, "project" to native.project, "prior" to native.prior)
                assertEquals(recipe.settings["destinationPackage"], native.packagePath)
                inputs.forEach { (name, value) ->
                    val pin = checkNotNull(pins[name])
                    assertEquals(value.receiptId, pin.receiptId)
                    assertEquals(value.identity, pin.digest)
                }
                val request =
                    AssetConversion(anchor, course.target, recipe.id, null, course.grant("asset.convert"), recipe)
                courseValue(courseTerminal(assets.convert(request))).asset
            }
        }

    private fun assertPackage(
        view: AssetView,
        vararg inputs: ArtefactRef,
    ) {
        val native = ObjectMapper().readTree(view.metadata.getValue("nativeAsset"))
        assertEquals("/Game/Props/Beacon/StaticMeshes/Beacon", native.required("packagePath").textValue())
        val manifest = Path.of(view.asset.uri).resolve("sarga-unreal-content.json")
        assertTrue(Files.size(manifest) > 0L)
        val dependencies = checkNotNull(view.provenance).dependencies.associate { it.receiptId to it.digest }
        assertEquals(inputs.associate { checkNotNull(it.receiptId) to it.identity }, dependencies)
    }

    private fun copyCourse(
        environment: String,
        vararg assets: String,
    ): SdkCourseDebugFixture {
        val template = Path.of(checkNotNull(System.getenv(environment))).toRealPath()
        val files = listOf("sarga.project.json", "sarga.run.json", "sarga.build.json", "course-artefacts.yaml") + assets
        val root = workspace.toRealPath()
        files.forEach { Files.copy(template.resolve(it), root.resolve(it)) }
        for (directory in listOf("src", "build/plans")) {
            Files.createDirectories(root.resolve(directory).parent)
            Files.walk(template.resolve(directory)).use { paths ->
                paths.forEach { path -> Files.copy(path, root.resolve(template.relativize(path))) }
            }
        }
        return SdkCourseDebugFixture(root)
    }

    private fun stage(
        course: SdkCourseDebugFixture,
        stage: String,
        bindings: Map<String, ArtefactRef> = emptyMap(),
    ) = SargaSdkAdapter().use { sdk ->
        val pipelines = courseValue(sdk.bind(course.target)).pipelines
        val query = PipelineQuery(course.target, "course", null, course.grant("pipeline.discover"))
        val entry = courseValue(pipelines.discover(query)).items.single { it.id == ":course-artefacts" }
        val request =
            PipelineRequest(
                course.target,
                checkNotNull(entry.ref),
                null,
                emptyList(),
                null,
                course.grant("pipeline.inspect"),
                entry,
            )
        val resolved = courseValue(pipelines.graph(request))
        val reviewed =
            request.copy(
                stageId = stage,
                graphRevision = resolved.revision,
                inputBindings = bindings,
                grant = course.grant("pipeline.stage"),
            )
        courseTerminal(pipelines.run(reviewed))
    }
}

private fun PipelineRun.output(
    stage: String,
    slot: String,
): ArtefactRef = receiptLineage.single { it.stageId == stage && it.outputId == slot }.receipt

private const val ASSET_WORKFLOW_TIMEOUT = 600L
private const val IMPORT_SOURCE_LINE = 105
private const val IMPORT_SOURCE_COLUMN = 9
