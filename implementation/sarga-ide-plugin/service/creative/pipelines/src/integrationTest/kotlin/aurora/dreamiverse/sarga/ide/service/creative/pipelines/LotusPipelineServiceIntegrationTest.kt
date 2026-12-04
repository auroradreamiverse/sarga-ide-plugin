package aurora.dreamiverse.sarga.ide.service.creative.pipelines

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import aurora.dreamiverse.sarga.ide.integration.sarga.sdk.SargaSdkAdapter
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ObjectNode
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir
import org.snakeyaml.engine.v2.api.Load
import org.snakeyaml.engine.v2.api.LoadSettings
import java.nio.file.Files
import java.nio.file.Path

@EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
@EnabledIfEnvironmentVariable(named = "SARGA_LOTUSRING_PROJECT", matches = ".+")
class LotusPipelineServiceIntegrationTest {
    @TempDir
    lateinit var root: Path

    @Test
    @Timeout(LOTUS_PIPELINE_TIMEOUT_SECONDS)
    fun runsTheReviewedCupPetalWorkflowAndPublishesItsOwnedReceipt() {
        val project = copyProject()
        val declaration = registerCupPetal(project)
        val output = project.resolve("build/results/studio/cup-petal-json.blend")
        val workspace = WorkspaceRef("lotus-cup-petal", project.toUri(), 1L)
        val sdk = checkNotNull(System.getenv("SARGA_SDK_EXECUTABLE"))
        val target = TargetRef(workspace, ":", "main", sdk, "lotus-cup-petal-graph", SourceDialect.KOTLIN)
        assertFalse(Files.exists(output))
        SargaSdkAdapter().use { adapter ->
            val service = PipelineService(value(adapter.bind(target)).pipelines)
            val query = PipelineQuery(target, " $SELECTOR ", null, grant(target, "pipeline.discover"))
            val catalogue = value(service.discover(query))
            val entry = catalogue.items.single()
            val source = checkNotNull(entry.ref)
            assertEquals(SELECTOR, entry.id)
            assertEquals(declaration.toUri(), source.uri)
            assertEquals(catalogue.revision, entry.revision)
            assertTrue(entry.runnable)
            val inspection =
                PipelineRequest(target, source, null, emptyList(), null, grant(target, "pipeline.inspect"), entry)
            val graph = value(service.graph(inspection))
            val reviewed = inspection.copy(graphRevision = graph.revision, grant = grant(target, "pipeline.run"))
            checkDeclinedSelections(service, query, inspection, reviewed)
            val operation = service.run(reviewed)
            val events = operation.events().use { it.toList() }
            val terminal = events.last()
            val completed = value(checkNotNull(terminal.terminal))
            assertEquals(OperationPhase.COMPLETED, terminal.phase)
            assertEquals(source, completed.pipeline)
            assertEquals(graph.revision, completed.graph?.revision)
            assertTrue(events.zipWithNext().all { (left, right) -> left.sequence < right.sequence })
            assertTrue(completed.evidence.isNotEmpty())
            for (saved in completed.evidence) {
                assertEquals(operation.id, saved.producer)
                assertEquals(target, saved.target)
                assertTrue(checkNotNull(saved.receiptId).isNotBlank())
            }
            assertTrue(Files.size(output) > 0L)
        }
    }

    private fun checkDeclinedSelections(
        service: PipelineService,
        query: PipelineQuery,
        inspection: PipelineRequest,
        reviewed: PipelineRequest,
    ) {
        val approval = query.grant
        val rejected =
            listOf(
                approval.copy(workspace = approval.workspace.copy(revision = approval.workspace.revision + 1)),
                approval.copy(action = "pipeline.inspect"),
                approval.copy(selectionFingerprint = ""),
                approval.copy(selectionFingerprint = "earlier-project"),
                approval.copy(confirmation = ""),
            )
        for (invalid in rejected) {
            assertEquals("pipeline.unapproved", errorCode(service.discover(query.copy(grant = invalid))))
        }
        val all = value(service.discover(query.copy(term = " ")))
        assertTrue(all.items.any { it.id == SELECTOR })
        assertEquals("pipeline.unapproved", errorCode(service.graph(inspection.copy(grant = null))))
        val unknown = inspection.pipeline.copy(target = inspection.target.copy(target = "preview"))
        assertEquals("pipeline.selection", errorCode(service.graph(inspection.copy(pipeline = unknown))))
        val changed = inspection.pipeline.copy(identity = "changed")
        assertInstanceOf(Result.Failure::class.java, service.graph(inspection.copy(pipeline = changed)))

        val invalids =
            listOf(
                reviewed.copy(pipeline = unknown),
                reviewed.copy(pipeline = reviewed.pipeline.copy(identity = "")),
                reviewed.copy(profile = ""),
                reviewed.copy(inputBindings = mapOf("" to reviewed.pipeline)),
                reviewed.copy(inputs = listOf(unknown)),
                reviewed.copy(inputs = listOf(reviewed.pipeline.copy(identity = ""))),
                reviewed.copy(stageId = "", grant = grant(reviewed.target, "pipeline.stage")),
            )
        for (invalid in invalids) {
            val declined = service.run(invalid)
            val terminal = declined.events().use { it.toList().single().terminal }
            assertEquals("pipeline.selection", errorCode(checkNotNull(terminal)))
            assertEquals(Result.Success(Unit), declined.cancel())
        }
    }

    private fun errorCode(result: Result<*>): String =
        assertInstanceOf(Result.Failure::class.java, result).diagnostics.single().code

    private fun copyProject(): Path {
        val source = Path.of(checkNotNull(System.getenv("SARGA_LOTUSRING_PROJECT"))).resolve("lotus-ring")
        val project = Files.createDirectory(root.resolve("lotus-cup-petal")).toRealPath()
        val files =
            listOf("sarga.build.json", "sarga.run.json", "sarga.project.json", "blender-package.local.properties")
        files.forEach { file -> Files.copy(source.resolve(file), project.resolve(file)) }
        Files.walk(source.resolve("src")).use { paths ->
            paths.forEach { path -> Files.copy(path, project.resolve(source.relativize(path))) }
        }
        return project
    }

    private fun registerCupPetal(project: Path): Path {
        val json = ObjectMapper()
        val manifest = project.resolve("sarga.run.json")
        val run = json.readTree(manifest.toFile())
        val registration =
            run
                .path(
                    "pipelines",
                ).single { it.path("id").asText() == ":lotus-m1-studio-assets" } as ObjectNode
        val original = project.resolve(registration.path("source").asText())
        val yaml = Load(LoadSettings.builder().build())
        val source = json.valueToTree<JsonNode>(Files.newInputStream(original).use(yaml::loadFromInputStream))
        val declaration = source.path("pipeline") as ObjectNode
        declaration.put("id", "lotus.m1.cup-petal-review")
        for (section in listOf("workspaces", "steps", "outputs")) {
            val petal = declaration.path(section).required("cup-petal-json")
            declaration.set<JsonNode>(section, json.createObjectNode().set("cup-petal-json", petal))
        }
        val review = original.resolveSibling("lotus-cup-petal-review.yaml")
        json.writerWithDefaultPrettyPrinter().writeValue(review.toFile(), source)
        val configuration = registration.path("inputs").single { it.path("alias").asText() == "cup-petal-json" }
        registration.put("id", SELECTOR)
        registration.put("source", project.relativize(review).joinToString("/"))
        registration.putArray("inputs").add(configuration)
        json.writeValue(manifest.toFile(), run)
        return review
    }

    private fun grant(
        target: TargetRef,
        action: String,
    ): ActionGrant = ActionGrant(target.workspace, action, true, target.graphFingerprint, "approved")

    private fun <T> value(result: Result<T>): T =
        when (result) {
            is Result.Success -> result.value
            is Result.Failure -> error(result.diagnostics.joinToString { it.message })
        }
}

private const val SELECTOR = ":lotus-cup-petal-review"
private const val LOTUS_PIPELINE_TIMEOUT_SECONDS = 600L
