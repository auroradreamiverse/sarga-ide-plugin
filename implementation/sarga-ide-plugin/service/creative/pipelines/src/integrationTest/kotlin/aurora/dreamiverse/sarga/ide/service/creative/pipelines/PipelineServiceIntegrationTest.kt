package aurora.dreamiverse.sarga.ide.service.creative.pipelines

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineHandoff
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import aurora.dreamiverse.sarga.ide.integration.sarga.sdk.SargaSdkAdapter
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

@EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
class PipelineServiceIntegrationTest {
    @TempDir
    lateinit var root: Path

    @Test
    @EnabledIfEnvironmentVariable(named = "SARGA_REFERENCE_CHECKOUT", matches = ".+")
    fun `discovers the acting preview and shows the declared animation handoff`() {
        val target = target()
        SargaSdkAdapter().use { sdk ->
            writeIdentity(sdk, target)
            val actual = Path.of(System.getenv("SARGA_REFERENCE_CHECKOUT"), "examples/blender/acting/pipelines/preview.yaml")
            val source = Files.createDirectory(root.resolve("pipelines")).resolve("preview.yaml")
            Files.copy(actual, source)
            register(":acting-preview")
            val service = PipelineService(success(sdk.bind(target)).pipelines)
            val query = PipelineQuery(target, "acting", null, grant(target, "pipeline.discover"))
            val entry = success(service.discover(query)).items.single()
            assertEquals(":acting-preview", entry.id)
            assertTrue(entry.runnable)

            val ref = checkNotNull(entry.ref)
            val request = PipelineRequest(target, ref, null, emptyList(), null, grant(target, "pipeline.inspect"))
            val graph = success(service.graph(request))
            assertEquals(ref, graph.pipeline)
            assertFalse(graph.resolved)
            assertEquals(setOf("performance", "preview"), graph.nodes.map { it.id }.toSet())
            assertEquals(listOf(PipelineHandoff("performance", "animation", "preview", "animation", null)), graph.handoffs)
            assertEquals("sarga.blender.render-tool@1", graph.nodes.single { it.id == "preview" }.inputTypes["blender"])
            assertEquals("pipeline.authored-graph", graph.diagnostics.single().code)
            assertFalse(Files.exists(root.resolve("build/sarga/ide")))
        }
    }

    @Test
    fun `retains the installed SDK failure and the log for an approved whole pipeline invocation`() {
        val target = target()
        SargaSdkAdapter().use { sdk ->
            writeIdentity(sdk, target)
            Files.writeString(Files.createDirectory(root.resolve("pipelines")).resolve("preview.yaml"),
                "schema_version: 1\npipeline: {id: example.review, version: 1}\n")
            register(":preview")
            val service = PipelineService(success(sdk.bind(target)).pipelines)
            val query = PipelineQuery(target, null, null, grant(target, "pipeline.discover"))
            val entry = success(service.discover(query)).items.single()
            val request = PipelineRequest(target, checkNotNull(entry.ref), null, emptyList(), null,
                grant(target, "pipeline.run"), entry)
            val operation = service.run(request)
            val events = operation.events().use { it.toList() }
            val terminal = events.last()
            assertEquals(OperationPhase.FAILED, terminal.phase)
            val failure = terminal.terminal as Result.Failure
            assertEquals("sdk.command", failure.diagnostics.single().code)
            val snapshot = checkNotNull(terminal.snapshot)
            assertNull(snapshot.graph)
            assertTrue(snapshot.states.isEmpty())
            val receipt = snapshot.evidence.single()
            assertEquals(operation.id, receipt.producer)
            assertEquals(target, receipt.target)
            assertTrue(Files.readString(Path.of(receipt.uri)).contains("sarga.project.json"))

            val unapproved = service.run(request.copy(grant = request.grant?.copy(trusted = false)))
            val refused = unapproved.events().use { it.toList().single().terminal } as Result.Failure
            assertEquals("pipeline.unapproved", refused.diagnostics.single().code)

            register(":updated")
            val stale = service.run(request)
            val changed = stale.events().use { it.toList().last().terminal } as Result.Failure
            assertEquals("pipeline.registration-changed", changed.diagnostics.single().code)
        }
    }

    private fun register(id: String) {
        Files.writeString(root.resolve("sarga.run.json"), """{"pipelines":[{"id":"$id","source":"pipelines/preview.yaml"}]}""")
    }

    private fun target(): TargetRef =
        TargetRef(WorkspaceRef("pipeline", root.toUri(), 1), ":", "main",
            System.getenv("SARGA_SDK_EXECUTABLE"), "project-revision", SourceDialect.KOTLIN)

    private fun grant(target: TargetRef, action: String) =
        ActionGrant(target.workspace, action, true, target.graphFingerprint, "approved")

    private fun writeIdentity(sdk: SargaSdkAdapter, target: TargetRef) {
        val request = ScaffoldRequest(
            target.workspace, root.toUri(), "preview-studio", "project", target.sdk, target.dialect,
            "default", emptyList(), emptySet(), emptyList(), true,
        )
        val identity = success(sdk.prepareScaffold(request)).single { it.relativePath == "sarga.build.json" }
        Files.write(root.resolve(identity.relativePath), identity.content.toByteArray())
    }

    private fun <T> success(result: Result<T>): T = when (result) {
        is Result.Success -> result.value
        is Result.Failure -> error(result.diagnostics.joinToString { it.message })
    }
}
