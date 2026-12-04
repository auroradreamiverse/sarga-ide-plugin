package aurora.dreamiverse.sarga.ide.adapter.languageserver

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildRunRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugCommand
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugSessionRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.LaunchRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunDestinationQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunSession
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import com.google.gson.GsonBuilder
import com.google.gson.JsonObject
import org.eclipse.lsp4j.InitializedParams
import org.eclipse.lsp4j.jsonrpc.json.adapters.EnumTypeAdapter
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

@EnabledIfEnvironmentVariable(named = "SARGA_LSP_LOTUS_RUNTIME_PROJECT", matches = ".+")
@EnabledIfEnvironmentVariable(named = "SARGA_HOME", matches = ".+")
@EnabledOnOs(OS.MAC, architectures = ["aarch64"])
@Timeout(LOTUS_RUNTIME_TIMEOUT_SECONDS)
class LotusRunLanguageServerIntegrationTest {
    @Test
    fun buildsAndRelaunchesTheReviewedLotusBandOverLsp() {
        val root = Path.of(checkNotNull(System.getenv("SARGA_LSP_LOTUS_RUNTIME_PROJECT"))).toRealPath()
        session { server, editor ->
            val target = importLotusBand(server, editor, root)
            val request = reviewedBand(server, target)
            assertBandOutput(server, request)
        }
    }

    @Test
    fun attachesAndDetachesFromTheLiveLotusBandWithoutStoppingIt() {
        val root = Path.of(checkNotNull(System.getenv("SARGA_LSP_LOTUS_RUNTIME_PROJECT"))).toRealPath()
        session { server, editor ->
            val target = importLotusBand(server, editor, root)
            val request = reviewedBand(server, target)
            val noApproval = WorkflowRequest(DebugLaunchSelection(request, "main"))
            assertEquals("execution.unapproved", failure(await(server.launchDebug(noApproval))))
            val grant =
                ActionGrant(target.workspace, "debug.attach", true, target.graphFingerprint, "Observe the live band")
            val token = "observe-lotus-band"
            val playing = server.buildAndRun(WorkflowRequest(request.copy(debugGrant = grant), token))
            val role = liveRole(editor, token)
            assertDebugLifecycle(server, role, grant)
            val completed = value(await(playing))
            assertTrue(completed.outputs.any { it.format == "sarga-run-output" })
        }
    }

    private fun liveRole(
        editor: Editor,
        token: String,
    ): RunRef {
        var event: JsonObject
        do {
            val progress = checkNotNull(editor.progress.poll(LOTUS_RPC_TIMEOUT_SECONDS, TimeUnit.SECONDS))
            event = progress.value.right as JsonObject
        } while (progress.token.left != token || event.get("stage").asString != "started")
        val wire =
            GsonBuilder()
                .registerTypeAdapterFactory(
                    EnumTypeAdapter.Factory(),
                ).also(::configureSargaJson)
                .create()
        return wire.fromJson(event.getAsJsonObject("snapshot"), RunSession::class.java).roles.single()
    }

    private fun assertDebugLifecycle(
        server: TestServer,
        role: RunRef,
        grant: ActionGrant,
    ) {
        val request = DebugRequest(role, null, role.build.identity, grant)
        val attached = value(await(server.attachDebug(WorkflowRequest(request))))
        assertEquals(role, attached.run)
        assertEquals("observe", attached.mode)
        val pause = DebugCommand(role, "pause", null, null, null, null, attached.sessionId)
        assertEquals("sdk.debug-observation-only", failure(await(server.debugCommand(pause))))
        assertTrue(await(server.detachDebug(role)).diagnostics.isEmpty())
        val session = DebugSessionRef(role, attached.sessionId)
        assertEquals("debug.not-attached", failure(await(server.observeDebug(WorkflowRequest(session)))))
    }

    private fun importLotusBand(
        server: TestServer,
        editor: Editor,
        root: Path,
    ): TargetRef {
        await(server.initialize(initialize(root)))
        server.initialized(InitializedParams())
        val workspace = checkNotNull(editor.changes.next().project).workspace
        val grant = ActionGrant(workspace, "gradle.import", true, "", "Review the LotusRing band target")
        val graph = value(await(server.refresh(WorkflowRequest(grant))))
        return graph.targets.single { it.ref.module == ":lotus-ring" && it.ref.target == "component-band" }.ref
    }

    private fun reviewedBand(
        server: TestServer,
        target: TargetRef,
    ): BuildRunRequest {
        val action = value(await(server.buildActions(target))).single { it.id == "plan-archive" }
        val authorization =
            ActionGrant(target.workspace, action.id, true, action.selectionFingerprint, "Build LotusRing band")
        val build =
            BuildRequest(
                target,
                action.variant,
                action.roles.single(),
                action.platform,
                action.architecture,
                action.profile,
                action.id,
                authorization,
                action,
            )
        assertTrue(value(await(server.validateBuild(build))).isEmpty())
        val launch =
            LaunchRequest(
                target,
                null,
                "local-desktop",
                build.variant,
                ":band",
                null,
                emptyList(),
                listOf("main"),
                false,
                ActionGrant(target.workspace, "run", true, target.graphFingerprint, "Run the reviewed LotusRing band"),
            )
        return BuildRunRequest(build, launch)
    }

    private fun assertBandOutput(
        server: TestServer,
        request: BuildRunRequest,
    ) {
        val first = await(server.buildAndRun(WorkflowRequest(request)))
        assertEquals(OperationPhase.COMPLETED, first.phase)
        val completed = value(first)
        val role = completed.roles.single()
        val output = completed.outputs.single { it.format == "sarga-run-output" }
        val blend = Path.of(output.uri)
        assertEquals("final.blend", blend.fileName.toString())
        val digest = MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(blend))
        assertEquals(output.identity, HexFormat.of().formatHex(digest))
        assertEquals("local-desktop", role.destinationId)
        val query = RunDestinationQuery(request.build.target, role.build, entry = role.entryId, role = role.role)
        assertEquals(listOf(role.destinationId), value(await(server.destinationOptions(query))).map { it.id })

        val declined = Confirmed(role, request.launch.grant.copy(trusted = false))
        assertEquals("execution.unapproved", failure(await(server.rerun(WorkflowRequest(declined)))))
        val repeated = value(await(server.rerun(WorkflowRequest(Confirmed(role, request.launch.grant)))))
        val retried = repeated.roles.single()
        assertEquals(role.build, retried.build)
        assertNotEquals(role.id, retried.id)
        assertEquals("run.inactive", failure(await(server.stopRun(role))))

        val buildFile = Path.of(role.build.uri)
        val bytes = Files.readAllBytes(buildFile)
        try {
            Files.writeString(buildFile, "Changed after the reviewed build")
            val changed = await(server.runExisting(WorkflowRequest(request.launch.copy(build = role.build))))
            assertEquals("artefact.modified", failure(changed))
        } finally {
            Files.write(buildFile, bytes)
        }
    }

    private fun <T> await(reply: CompletableFuture<T>): T = reply.get(LOTUS_RPC_TIMEOUT_SECONDS, TimeUnit.SECONDS)

    private fun <T> value(reply: WorkflowReply<T>): T =
        checkNotNull(reply.value) { reply.diagnostics.joinToString { "${it.code}: ${it.message}" } }

    private fun failure(reply: WorkflowReply<*>): String {
        assertNull(reply.value)
        return reply.diagnostics.single().code
    }
}

private const val LOTUS_RUNTIME_TIMEOUT_SECONDS = 360L
private const val LOTUS_RPC_TIMEOUT_SECONDS = 180L
