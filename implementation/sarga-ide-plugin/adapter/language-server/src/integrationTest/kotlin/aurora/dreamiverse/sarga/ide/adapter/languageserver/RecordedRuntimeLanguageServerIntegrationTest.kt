package aurora.dreamiverse.sarga.ide.adapter.languageserver

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CaptureRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.InspectionQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RuntimeCapture
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RuntimeObservation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkRunReview
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import com.google.gson.GsonBuilder
import org.eclipse.lsp4j.InitializedParams
import org.eclipse.lsp4j.jsonrpc.json.adapters.EnumTypeAdapter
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

@EnabledIfEnvironmentVariable(named = "SARGA_HOME", matches = ".+")
@Timeout(RECORDED_RUNTIME_TIMEOUT_SECONDS)
class RecordedRuntimeLanguageServerIntegrationTest {
    @Test
    @EnabledIfEnvironmentVariable(named = "SARGA_LSP_RUNTIME_RECORDING", matches = ".+")
    fun keepsASavedPlanArchiveAvailableWithoutInventingANativeGameRole() {
        val recording = Path.of(checkNotNull(System.getenv("SARGA_LSP_RUNTIME_RECORDING")))
        val saved = Properties().apply { Files.newBufferedReader(recording).use { load(it) } }
        val root = Path.of(URI.create(saved.required("workspaceUri"))).toRealPath()
        session { server, editor ->
            val chosen = importLotusCup(server, editor, root)
            val catalogue = value(await(server.artefacts(ArtefactQuery(chosen, "sarga-plan-archive", null, null))))
            val exact = catalogue.items.single { it.ref.receiptId == saved.required("build.receiptId") }.ref
            assertEquals(saved.required("build.digest"), exact.identity)
            val launch = checkNotNull(exact.launch)
            assertEquals(listOf(":cup"), launch.entries)
            assertEquals(listOf("main"), launch.roles)

            val subject = ActionContextSubject(evidence = ActionEvidenceSelection(result = exact))
            val menu = value(await(server.actionContext(ActionContextSelection(subject, chosen.workspace))))
            val action = menu.actions.single { it.id == "run.saved-build" }
            val candidate = action.candidates.single()
            assertEquals(chosen, candidate.target)
            assertEquals(exact, candidate.evidence?.ref)
            assertNull(candidate.entryId)
            assertNull(candidate.role)
            assertNull(candidate.destination)
            assertEquals(exact, value(await(server.openArtefact(exact))).ref)
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "SARGA_LSP_RUNTIME_RECORDING", matches = ".+")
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

    @Test
    @EnabledIfEnvironmentVariable(named = "SARGA_LSP_RUNTIME_ROLE_OBSERVATION", matches = ".+")
    fun retainsOnlyTheExactPreviouslyRecordedRoleAcrossEditorSessions() {
        val observation = Path.of(checkNotNull(System.getenv("SARGA_LSP_RUNTIME_ROLE_OBSERVATION")))
        val gson =
            GsonBuilder()
                .registerTypeAdapterFactory(
                    EnumTypeAdapter.Factory(),
                ).also(::configureSargaJson)
                .create()
        val saved = Files.newBufferedReader(observation).use { gson.fromJson(it, RuntimeObservation::class.java) }
        val former = saved.run
        assertTrue(checkNotNull(former.build.launch).destinationKinds.isEmpty())
        val root = Path.of(checkNotNull(former.build.target?.moduleRoot)).toRealPath()

        session { server, _ ->
            await(server.initialize(initialize(root)))
            server.initialized(InitializedParams())
            val project = value(await(server.openProject(OpenProject(root.toUri()))))
            val target = project.targets.single { it.ref.target == "component-cup" }.ref
            val run = former.copy(build = former.build.copy(target = target))
            val selection =
                ActionContextSelection(
                    ActionContextSubject(workflow = ActionWorkflowSelection(run = run)),
                    target.workspace,
                )

            val actions = value(await(server.actionContext(selection))).actions
            val choice = actions.single { it.id == "run.results" }.candidates.single()
            assertEquals(listOf("run.results"), actions.map { it.id })
            assertEquals(former.role, choice.label)
            assertEquals(run, choice.workflow?.run)
            assertEquals(former.nativeOperationId, choice.workflow?.runResults?.operationId)

            val oldWorkspace =
                selection.copy(
                    workspace = target.workspace.copy(revision = target.workspace.revision + 1),
                )
            verifyFailure("actions.workspace-stale", await(server.actionContext(oldWorkspace)))
            val receipt =
                value(await(server.artefacts(ArtefactQuery(target, "sarga-run-output", null, null))))
                    .items
                    .single { it.ref.nativeOperationId == former.nativeOperationId }
            val reopened = value(await(server.openArtefact(receipt.ref)))
            assertEquals(receipt.ref, reopened.ref)
            assertEquals(target, reopened.ref.target)
            assertEquals(former.nativeOperationId, reopened.ref.nativeOperationId)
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
        val savedContext = value(await(server.actionContext(context)))
        assertEquals(run.build.uri, savedContext.scope.resource)
        assertEquals(target, savedContext.scope.preferredTarget)
        val selection =
            savedContext
                .actions
                .single {
                    it.id == "run.results"
                }.candidates
                .single()
        val workflow = checkNotNull(selection.workflow)
        val results = checkNotNull(workflow.runResults)
        assertEquals(run, workflow.run)
        assertEquals(saved.required("runOperationId"), results.operationId)
        assertTrue(results.outputs.isEmpty() && results.logs.isEmpty() && results.liveLogs.isEmpty())

        val orphaned = run.copy(build = run.build.copy(target = null))
        val unowned = context.copy(subject = ActionContextSubject(workflow = ActionWorkflowSelection(run = orphaned)))
        verifyFailure("actions.workflow", await(server.actionContext(unowned)))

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

        val restartGrant = grant.copy(action = "run", trusted = false, confirmation = "")
        val restart = WorkflowRequest(Confirmed(run, restartGrant))
        verifyFailure("sdk.run-review", await(server.rerun(restart)))
        val earlierTarget = target.copy(graphFingerprint = "earlier-runtime-graph")
        val staleRun = run.copy(build = run.build.copy(target = earlierTarget))
        verifyFailure("workspace.target", await(server.stopRun(staleRun)))
        verifyFailure("workspace.target", await(server.inspectRuntime(query.copy(run = staleRun))))
        val retained = value(await(server.openArtefact(trace)))
        assertEquals(trace.receiptId, retained.ref.receiptId)
        assertEquals(trace.identity, retained.ref.identity)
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
