package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineHandoff
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkPipelineAccess
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

@EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
@EnabledIfEnvironmentVariable(named = "SARGA_REFERENCE_CHECKOUT", matches = ".+")
class SdkAuthoredGraphIntegrationTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun keepsStoryboardOrderingSeparateFromTypedMediaHandoffs() {
        val project = InstalledSdkProject(root)
        val target = project.initialize()
        val source = copyPipeline(project, "storyboard/animatic/workflows/typed-review.yaml")
        val original = Files.readString(source)

        SargaSdkAdapter().use { adapter ->
            val pipelines = value(adapter.bind(target)).pipelines
            val request = inspection(pipelines, target, source)
            val graph = value(pipelines.graph(request))
            assertFalse(graph.resolved)
            assertEquals(setOf("sheet", "publish", "compose", "deliver"), graph.nodes.map { it.id }.toSet())
            assertEquals(mapOf("publish" to listOf("sheet")), graph.dependencies)
            assertEquals(
                setOf(
                    PipelineHandoff("sheet", "frames", "compose", "frames", null),
                    PipelineHandoff("compose", "composition", "deliver", "composition", null),
                ),
                graph.handoffs.toSet(),
            )
            val deliver = graph.nodes.single { it.id == "deliver" }
            assertEquals("sarga.media.codec@2", deliver.inputTypes["codec"])
            assertEquals(original, Files.readString(source))
            assertFalse(Files.exists(project.root.resolve("build/sarga/ide")))
        }
    }

    @Test
    fun reportsTheTypedInputsOfAnAuthoredCompositionAndChecksItsSource() {
        val project = InstalledSdkProject(root)
        val target = project.initialize()
        val source = copyPipeline(project, "blender/acting/pipelines/workflow.yaml")

        SargaSdkAdapter().use { adapter ->
            val pipelines = value(adapter.bind(target)).pipelines
            val request = inspection(pipelines, target, source)
            val graph = value(pipelines.graph(request))
            assertFalse(graph.resolved)
            val composition = graph.nodes.single()
            assertEquals("review (example.acting.review@1)", composition.label)
            assertEquals(
                mapOf(
                    "cast" to "sarga.acting.blender-program@1",
                    "rig" to "sarga.blender.native-asset-bundle@1",
                    "blender" to "sarga.blender.acting-tool@1",
                ),
                composition.inputTypes,
            )
            assertEquals(emptyMap<String, List<String>>(), graph.dependencies)
            val unsupported = request.copy(pipeline = request.pipeline.copy(format = "json"))
            assertEquals("sdk.unsupported", failure(pipelines.graph(unsupported)))
            val external = Files.copy(source, root.resolve("outside-project.yaml"))
            val outside = request.copy(pipeline = request.pipeline.copy(uri = external.toUri()))
            assertEquals("pipeline.source", failure(pipelines.graph(outside)))
            Files.delete(source)
            assertEquals("pipeline.source", failure(pipelines.graph(request)))
        }
    }

    @Test
    fun keepsBlenderPreviewParametersSeparateFromItsArtifactAndToolInputs() {
        val project = InstalledSdkProject(root)
        val target = project.initialize()
        val source = Files.writeString(project.root.resolve("workspace-preview.yaml"), previewSource)

        SargaSdkAdapter().use { adapter ->
            val pipelines = value(adapter.bind(target)).pipelines
            val graph = value(pipelines.graph(inspection(pipelines, target, source)))
            assertEquals(setOf("sample", "alternate"), graph.nodes.map { it.id }.toSet())
            for (stage in graph.nodes) {
                assertEquals(
                    mapOf(
                        "subject" to "sarga.blender.render-request@1",
                        "workspace" to "sarga.blender.workspace-blend@2",
                        "blender" to "sarga.blender.render-tool@1",
                    ),
                    stage.inputTypes,
                )
                assertEquals(mapOf("parameters" to "sarga.blender.preview-frame-parameters@1"), stage.parameterTypes)
            }
            assertTrue(graph.handoffs.isEmpty())
        }
    }

    private fun copyPipeline(
        project: InstalledSdkProject,
        example: String,
    ): Path {
        val reference = Path.of(checkNotNull(System.getenv("SARGA_REFERENCE_CHECKOUT")))
        val original = reference.resolve("examples").resolve(example)
        return Files.copy(original, project.root.resolve(original.fileName))
    }

    private fun inspection(
        pipelines: SdkPipelineAccess,
        target: TargetRef,
        source: Path,
    ): PipelineRequest {
        val name = source.fileName.toString()
        val id = ":" + name.removeSuffix(".yaml")
        val declarations = Path.of(target.workspace.root).resolve("sarga.run.json")
        Files.writeString(declarations, """{"pipelines":[{"id":"$id","source":"$name"}]}""")
        val discovery = ActionGrant(target.workspace, "pipeline.discover", true, target.graphFingerprint, "approved")
        val entry = value(pipelines.discover(PipelineQuery(target, id, null, discovery))).items.single()
        val ref = checkNotNull(entry.ref)
        val grant = ActionGrant(target.workspace, "pipeline.inspect", true, target.graphFingerprint, "approved")
        return PipelineRequest(target, ref, null, emptyList(), null, grant, entry)
    }

    private fun <T> value(result: Result<T>): T =
        when (result) {
            is Result.Success -> result.value
            is Result.Failure -> error(result.diagnostics.joinToString { it.message })
        }

    private fun failure(result: Result<*>): String = (result as Result.Failure).diagnostics.single().code

    private val previewSource =
        """
        schema_version: 1
        pipeline:
          id: example.workspace-preview
          version: 1
          parameters:
            sample-options:
              type: {id: sarga.blender.preview-frame-parameters, version: 1}
              default: {options: null}
          inputs:
            request:
              kind: component
              contract: {kind: concrete, type: {id: sarga.blender.render-request, version: 1}}
            prepared:
              kind: artifact
              contract: {kind: execution, contract: {id: sarga.blender.workspace-blend, version: 2, shape: DIRECTORY}}
          tools:
            blender: {contract: {id: sarga.blender.render-tool, version: 1}}
          steps:
            sample:
              uses: {id: sarga.rendering.frames.preview-workspace, version: 1}
              parameters: {parameter: sample-options}
              bindings: {subject: {input: request}, workspace: {input: prepared}, blender: {input: blender}}
            alternate:
              uses: {id: sarga.rendering.frames.preview-workspace, version: 1}
              parameters:
                literal:
                  type: {id: sarga.blender.preview-frame-parameters, version: 1}
                  payload: {options: null}
              bindings: {subject: {input: request}, workspace: {input: prepared}, blender: {input: blender}}
          outputs:
            frames: {step: sample, output: frames}
            alternate-frames: {step: alternate, output: frames}
        """.trimIndent()
}
