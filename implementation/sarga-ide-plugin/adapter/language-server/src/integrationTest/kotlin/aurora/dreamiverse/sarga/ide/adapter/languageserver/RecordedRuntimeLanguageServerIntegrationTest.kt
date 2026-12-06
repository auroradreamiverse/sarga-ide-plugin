package aurora.dreamiverse.sarga.ide.adapter.languageserver

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CaptureRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.InspectionQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RuntimeCapture
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkRunReview
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import org.eclipse.lsp4j.InitializedParams
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.util.Properties
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

@EnabledIfEnvironmentVariable(named = "SARGA_LSP_RUNTIME_RECORDING", matches = ".+")
@EnabledIfEnvironmentVariable(named = "SARGA_HOME", matches = ".+")
@Timeout(RECORDED_RUNTIME_TIMEOUT_SECONDS)
class RecordedRuntimeLanguageServerIntegrationTest {
    @Test
    fun reopensTheExactLotusTraceAfterTheEditorSessionChanges() {
        val file = Path.of(checkNotNull(System.getenv("SARGA_LSP_RUNTIME_RECORDING")))
        val saved = Properties().apply { Files.newBufferedReader(file).use { load(it) } }
        val root = Path.of(URI.create(saved.required("workspaceUri"))).toRealPath()
        session { server, editor ->
            val target = importLotusCup(server, editor, root)
            val trace = saved.output(target, "trace")
            val run = saved.run(target)
            inspectRecordedTrace(server, saved, trace, run, target)
        }
    }

    private fun importLotusCup(
        server: TestServer,
        editor: Editor,
        root: Path,
    ): TargetRef {
        await(server.initialize(initialize(root)))
        server.initialized(InitializedParams())
        val workspace = checkNotNull(editor.changes.next().project).workspace
        val grant = ActionGrant(workspace, "gradle.import", true, "", "Reopen the LotusRing cup target")
        val project = value(await(server.refresh(WorkflowRequest(grant))))
        return project.targets.single { it.ref.target == "component-cup" }.ref
    }

    private fun inspectRecordedTrace(
        server: TestServer,
        saved: Properties,
        trace: ArtefactRef,
        run: RunRef,
        target: TargetRef,
    ) {
        val context =
            ActionContextSelection(
                ActionContextSubject(workflow = ActionWorkflowSelection(run = run)),
                target.workspace,
            )
        val selection = value(await(server.actionContext(context))).actions.single { it.id == "run.results" }.candidates.single()
        val workflow = checkNotNull(selection.workflow)
        val results = checkNotNull(workflow.runResults)
        assertEquals(run, workflow.run)
        assertEquals(saved.required("runOperationId"), results.operationId)
        assertTrue(results.outputs.isEmpty() && results.logs.isEmpty() && results.liveLogs.isEmpty())

        val sequence = saved.required("sequence").toLong()
        val query = InspectionQuery(run, null, null, setOf("boundary", "process", "source"), sequence, trace.receiptId)
        val observed = value(await(server.inspectRuntime(query)))
        assertEquals("recorded", observed.mode)
        assertEquals(sequence, observed.sequence)
        assertEquals(saved.required("observationRevision"), observed.revision)
        assertEquals(run.build.identity, observed.settings["buildDigest"])
        assertTrue(observed.sources.any { it.nativeInputId.endsWith(".py") && it.generatedDigest != null })
        val receipt =
            RuntimeCapture(
                run,
                trace,
                null,
                null,
                checkNotNull(observed.profile),
                observed.settings,
                "trace",
                observationSequence = observed.sequence,
                observationRevision = observed.revision,
            )
        assertTrue(value(await(server.compareCaptures(Comparison(receipt, receipt)))).differences.isEmpty())

        val grant =
            ActionGrant(
                target.workspace,
                "inspection.capture",
                true,
                target.graphFingerprint,
                "Review the captured trace",
            )
        val capture = CaptureRequest(query, "trace", null, grant, observed)
        verifyFailure("inspection.capture-selection", await(server.captureRuntime(WorkflowRequest(capture))))
        val handoff = RuntimeToolSelection(run, "frame-debugger", grant.copy(action = "inspection.open-native"))
        verifyFailure("sdk.unsupported", await(server.openRuntimeTool(handoff)))
        val insights = Confirmed(trace, handoff.grant.copy(selectionFingerprint = trace.identity))
        verifyFailure("inspection.unapproved", await(server.openSavedInsights(insights)))
    }

    private fun Properties.run(target: TargetRef): RunRef {
        val owner =
            SdkRunReview(
                required("hostSession"),
                required("hostGeneration"),
                required("sdkRevision"),
                required("graphRevision"),
                required("planId"),
                required("planRevision"),
                required("buildFingerprint"),
            )
        val id = required("runId")
        return RunRef(
            id,
            output(target, "build"),
            required("destinationId"),
            required("roleId"),
            required("processRef"),
            id,
            required("runOperationId"),
            ":cup",
            owner,
        )
    }

    private fun Properties.output(
        target: TargetRef,
        key: String,
    ) = ArtefactRef(
        URI.create(required("$key.uri")),
        required("$key.format"),
        required("$key.digest"),
        target,
        required("$key.operationId"),
        null,
        required("$key.receiptId"),
    )

    private fun Properties.required(key: String) = checkNotNull(getProperty(key)) { "Missing runtime proof $key." }

    private fun <T> await(reply: CompletableFuture<T>): T = reply.get(RECORDED_RUNTIME_RPC_SECONDS, TimeUnit.SECONDS)

    private fun <T> value(reply: WorkflowReply<T>): T =
        checkNotNull(reply.value) { reply.diagnostics.joinToString { "${it.code}: ${it.message}" } }

    private fun verifyFailure(
        code: String,
        reply: WorkflowReply<*>,
    ) {
        assertNull(reply.value)
        assertEquals(code, reply.diagnostics.single().code)
    }
}

private const val RECORDED_RUNTIME_RPC_SECONDS = 120L
private const val RECORDED_RUNTIME_TIMEOUT_SECONDS = 180L
