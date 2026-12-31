package aurora.dreamiverse.sarga.ide.adapter.languageserver

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Page
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineEntry
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineHandoff
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SharedRunSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetModel
import org.eclipse.lsp4j.InitializedParams
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.TimeUnit

@Timeout(PIPELINE_CONTEXT_TIMEOUT)
class PublicPipelineActionsIntegrationTest {
    @ParameterizedTest
    @ValueSource(strings = ["kotlin", "java"])
    @EnabledIfEnvironmentVariable(named = "SARGA_PIPELINE_SCOPE_FIXTURE", matches = ".+")
    fun keepsPublicPipelineActionsAndIndependentCapabilitiesAvailable(dialect: String) {
        val fixture = Path.of(checkNotNull(System.getenv("SARGA_PIPELINE_SCOPE_FIXTURE")))
        val root = fixture.resolve(dialect).toRealPath()
        session { server, _ ->
            server.initialize(initialize(root)).get(PIPELINE_CONTEXT_TIMEOUT, TimeUnit.SECONDS)
            server.initialized(InitializedParams())
            val opened =
                checkNotNull(
                    server.openProject(OpenProject(root.toUri())).get(PIPELINE_CONTEXT_TIMEOUT, TimeUnit.SECONDS).value,
                )
            val target = opened.targets.single { it.ref.target == "studio-library" }
            val listed = verifyTargetAndCatalogue(server, opened, target, root)
            verifyAuthoredPreview(server, opened, target, listed, root)
            verifyObservationScope(server, target, root)
        }
    }

    private fun verifyTargetAndCatalogue(
        server: TestServer,
        opened: ProjectSnapshot,
        target: TargetModel,
        root: Path,
    ): Page<PipelineEntry> {
        val available = target.capabilities.available
        assertTrue(
            available.containsAll(listOf("editor.analyze", "build.actions.list", "run.plan")),
            available.toString(),
        )
        assertFalse(available.any { it == "pipeline.graph" || it == "pipeline.start" })

        val menu = ActionContextSelection(ActionContextSubject(target = target.ref), opened.workspace)
        val targetActions =
            checkNotNull(
                server.actionContext(menu).get(PIPELINE_CONTEXT_TIMEOUT, TimeUnit.SECONDS).value,
            ).actions
        for (id in listOf("pipeline.view", "pipeline.run")) {
            assertNull(targetActions.single { it.id == id }.diagnostic)
        }
        assertNull(targetActions.single { it.id == "build.target" }.diagnostic)

        val reply =
            server
                .listPipelines(
                    PipelineList(target.ref, savedYamlOnly = true),
                ).get(PIPELINE_CONTEXT_TIMEOUT, TimeUnit.SECONDS)
        val listed = checkNotNull(reply.value) { reply.diagnostics.joinToString { it.message } }
        val entry = listed.items.single { it.id == ":lotus-m1-studio-assets" }
        val source = checkNotNull(entry.ref)
        val authored = root.resolve("src/main/pipelines/lotus-m1-studio-assets.yaml")
        assertEquals(authored.toUri(), source.uri)
        assertEquals(target.ref, source.target)
        assertEquals(root.relativize(authored).toString(), entry.origin)
        assertEquals(listed.revision, entry.revision)
        assertEquals("", entry.version)
        assertTrue(entry.runnable)

        val exact = PipelineRequest(target.ref, source, null, emptyList(), null, null, entry)

        fun runAction(selection: PipelineRequest): ContextualAction {
            val context = ActionWorkflowSelection(pipeline = PipelineContextSelection(selection))
            val request = ActionContextSelection(ActionContextSubject(workflow = context), opened.workspace)
            val reply = server.actionContext(request).get(PIPELINE_CONTEXT_TIMEOUT, TimeUnit.SECONDS)
            val result = checkNotNull(reply.value)
            return result.actions.single { it.id == "pipeline.run" }
        }
        assertNull(runAction(exact).diagnostic)
        val reviewed = runAction(exact.copy(profile = "review"))
        assertEquals(target.capabilities.unavailable.getValue("pipeline.graph"), reviewed.diagnostic)

        return listed
    }

    private fun verifyAuthoredPreview(
        server: TestServer,
        opened: ProjectSnapshot,
        target: TargetModel,
        listed: Page<PipelineEntry>,
        root: Path,
    ) {
        val ring = listed.items.single { it.id == ":lotus-m1-ring" }
        val ringSource = checkNotNull(ring.ref)
        val grant =
            ActionGrant(
                opened.workspace,
                "pipeline.inspect",
                true,
                target.ref.graphFingerprint,
                "Open the saved ring graph",
            )
        val preview =
            PipelineRequest(target.ref, ringSource, null, emptyList(), null, grant, ring, authoredPreview = true)
        val inspected = server.pipelineGraph(preview).get(PIPELINE_CONTEXT_TIMEOUT, TimeUnit.SECONDS)
        val graph = checkNotNull(inspected.value) { inspected.diagnostics.joinToString { it.message } }
        assertFalse(graph.resolved)
        assertEquals(ringSource.identity, graph.revision)
        assertEquals(
            listOf(
                "band",
                "cup-petal",
                "shoulder-petal",
                "center-diamond",
                "cup",
                "assembly",
            ),
            graph.nodes.map {
                it.id
            },
        )
        val assembly = graph.nodes.last()
        assertEquals(listOf("band", "cup", "shoulder_petal", "diamond"), assembly.authoredInputs.map { it.id })
        assertEquals("build/results/assets/lotus-ring.blend", assembly.authoredOutputs.single().path)
        assertTrue(PipelineHandoff("cup-petal", "component", "cup", "cup_petal", null) in graph.handoffs)
        assertEquals(listOf("cup-petal"), graph.dependencies.getValue("cup"))
        assertTrue(graph.diagnostics.isEmpty())
        assertFalse(Files.exists(root.resolve("build/results/assets/lotus-ring.blend")))
        val refused =
            server
                .runPipeline(
                    WorkflowRequest(preview.copy(grant = grant.copy(action = "pipeline.run"))),
                ).get(PIPELINE_CONTEXT_TIMEOUT, TimeUnit.SECONDS)
        assertEquals("pipeline.selection", refused.diagnostics.single().code)
    }

    private fun verifyObservationScope(
        server: TestServer,
        target: TargetModel,
        root: Path,
    ) {
        val live = server.listSharedPipelineRuns(target.ref).get(PIPELINE_CONTEXT_TIMEOUT, TimeUnit.SECONDS)
        val inventory = checkNotNull(live.value) { live.diagnostics.joinToString { it.message } }
        assertEquals(root.toUri(), inventory.scope.root)
        val selection = SharedRunSelection(target.ref, inventory.scope, UUID.randomUUID())
        val stale = selection.copy(scope = selection.scope.copy(sdkRevision = "stale-sdk"))
        val rejected =
            server
                .observeSharedPipelineRun(
                    WorkflowRequest(stale),
                ).get(PIPELINE_CONTEXT_TIMEOUT, TimeUnit.SECONDS)
        assertEquals("run.progress-scope", rejected.diagnostics.single().code)
        val unavailable =
            server
                .observeSharedPipelineRun(
                    WorkflowRequest(selection),
                ).get(PIPELINE_CONTEXT_TIMEOUT, TimeUnit.SECONDS)
        assertEquals("RUN_PROGRESS_UNAVAILABLE", unavailable.diagnostics.single().code)
    }
}

private const val PIPELINE_CONTEXT_TIMEOUT = 60L
