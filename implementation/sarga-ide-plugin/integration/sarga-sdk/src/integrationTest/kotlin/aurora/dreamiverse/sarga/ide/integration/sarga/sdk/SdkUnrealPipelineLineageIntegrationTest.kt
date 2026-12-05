package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineRun
import com.fasterxml.jackson.databind.ObjectMapper
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path

/** Verifies the authored Course C++ and Blender handoff in independent installed IDE sessions. */
@EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
@EnabledIfEnvironmentVariable(named = "SARGA_UNREAL_WORKFLOW_COURSE_PROJECT", matches = ".+")
@Timeout(PIPELINE_QUALIFICATION_TIMEOUT)
class SdkUnrealPipelineLineageIntegrationTest {
    @Test
    fun keepsTheProjectAndImportedContentReceiptsThroughTheReviewedPackageStage() {
        val course = SdkCourseDebugFixture("SARGA_UNREAL_WORKFLOW_COURSE_PROJECT")
        val created = execute(course, "descriptor")
        val project = receipt(created, "descriptor", "project")
        assertTrue(Files.isRegularFile(Path.of(project.uri).resolve("Source/Course/Course.Build.cs")))

        val mapped = execute(course, "map", mapOf("project" to project))
        assertEquals(OperationPhase.REUSED, mapped.states["descriptor"])
        val map = receipt(mapped, "map", "content", project)
        assertTrue(Files.isRegularFile(Path.of(map.uri)))

        val imported = execute(course, "blender-import", mapOf("project" to project))
        val content = receipt(imported, "blender-import", "content", project)
        assertTrue(Files.isRegularFile(Path.of(content.uri).resolve("sarga-unreal-content.json")))

        val result = execute(course, "package", mapOf("project" to project, "content" to content))
        val packaged = receipt(result, "package", "package", project, content)
        SargaSdkAdapter().use { fresh ->
            val saved = courseValue(fresh.bind(course.target)).artefacts
            val opened = courseValue(saved.open(packaged))
            assertEquals(packaged, opened.ref)
            assertTrue(opened.dependencyReceiptIds.containsAll(listOf(project.receiptId, content.receiptId)))
            val report = ObjectMapper().readTree(checkNotNull(opened.representation))
            val packagedProject = Path.of(URI(report.required("project").textValue())).parent
            val cookedBeacon =
                packagedProject.resolve(
                    "Saved/Cooked/Mac/Course/Content/Props/candidate/StaticMeshes/Beacon.uasset",
                )
            assertTrue(Files.size(cookedBeacon) > 0)
        }
    }

    private fun execute(
        course: SdkCourseDebugFixture,
        stage: String,
        bindings: Map<String, ArtefactRef> = emptyMap(),
    ): PipelineRun =
        SargaSdkAdapter().use { sdk ->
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
            val graph = courseValue(pipelines.graph(request))
            val reviewed =
                request.copy(
                    stageId = stage,
                    graphRevision = graph.revision,
                    inputBindings = bindings,
                    grant = course.grant("pipeline.stage"),
                )
            courseValue(courseTerminal(pipelines.run(reviewed)))
        }

    private fun receipt(
        result: PipelineRun,
        stage: String,
        slot: String,
        vararg inputs: ArtefactRef,
    ): ArtefactRef {
        val lineage = result.receiptLineage.single { it.stageId == stage && it.outputId == slot }
        assertTrue(lineage.dependencyReceiptIds.containsAll(inputs.map { checkNotNull(it.receiptId) }))
        return lineage.receipt
    }
}

private const val PIPELINE_QUALIFICATION_TIMEOUT = 600L
