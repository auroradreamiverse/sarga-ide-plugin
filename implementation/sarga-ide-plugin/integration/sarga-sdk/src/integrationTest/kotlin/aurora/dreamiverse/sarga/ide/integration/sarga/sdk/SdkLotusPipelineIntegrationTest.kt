package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ObjectNode
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeFalse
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
class SdkLotusPipelineIntegrationTest {
    @TempDir
    lateinit var root: Path

    @Test
    @Timeout(PIPELINE_TIMEOUT_SECONDS)
    fun runsTheRegisteredLotusCupPetalAndPublishesItsBlenderOutput() {
        val project = copyLotusProject(root, "lotus-cup-petal")
        val pipeline = registerCupPetal(project)
        val output = project.resolve("build/results/studio/cup-petal-json.blend")
        assertFalse(Files.exists(output))
        val workspace = WorkspaceRef("lotus-cup-petal", project.toUri(), 1L)
        val sdk = checkNotNull(System.getenv("SARGA_SDK_EXECUTABLE"))
        val target =
            TargetRef(workspace, ":", "main", sdk, "lotus-cup-petal-graph", SourceDialect.KOTLIN)

        SargaSdkAdapter().use { adapter ->
            val pipelines = value(adapter.bind(target)).pipelines
            val query = PipelineQuery(target, SELECTOR, null, grant(target, "pipeline.discover"))
            val registration = value(pipelines.discover(query)).items.single()
            val source = checkNotNull(registration.ref)
            assertEquals(SELECTOR, registration.id)
            assertEquals(pipeline.toUri(), source.uri)
            assertTrue(registration.runnable)
            val inspection =
                PipelineRequest(
                    target,
                    source,
                    null,
                    emptyList(),
                    null,
                    grant(target, "pipeline.inspect"),
                    registration,
                )
            val inspected = pipelines.graph(inspection)
            assumeFalse(inspected.rejectsLotusOfficialCapability(), LOTUS_UNSUPPORTED_UNREAL)
            val graph = value(inspected)
            val requested =
                inspection.copy(graphRevision = graph.revision, grant = grant(target, "pipeline.run"))

            val operation = pipelines.run(requested)
            val events = operation.events().use { it.toList() }
            val terminal = checkNotNull(events.last().terminal)
            val sdkCapabilityRejected = terminal.rejectsLotusOfficialCapability()
            if (sdkCapabilityRejected) {
                assertEquals(OperationPhase.FAILED, events.last().phase)
                assertFalse(Files.exists(output))
            }
            assumeFalse(sdkCapabilityRejected, LOTUS_UNSUPPORTED_UNREAL)
            val receipt = value(terminal)
            assertEquals(OperationPhase.COMPLETED, events.last().phase)
            assertEquals(source, receipt.pipeline)
            assertTrue(receipt.diagnostics.isEmpty())
            assertEquals(graph.revision, receipt.graph?.revision)
            assertTrue(receipt.evidence.isNotEmpty())
            assertEquals(receipt.evidence, events.last().outputs)
            for (saved in receipt.evidence) {
                assertEquals(operation.id, saved.producer)
                assertEquals(target, saved.target)
                assertTrue(checkNotNull(saved.receiptId).isNotBlank())
            }
            assertTrue(Files.size(output) > 0L)
        }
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
        val raw = Files.newInputStream(original).use(yaml::loadFromInputStream)
        val source = json.valueToTree<JsonNode>(raw)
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
    ) = ActionGrant(target.workspace, action, true, target.graphFingerprint, "approved")

    private fun <T> value(result: Result<T>): T =
        when (result) {
            is Result.Success -> result.value
            is Result.Failure -> error(result.diagnostics.joinToString { it.message })
        }

    private companion object {
        const val SELECTOR = ":lotus-cup-petal-review"
        const val PIPELINE_TIMEOUT_SECONDS = 600L
    }
}
