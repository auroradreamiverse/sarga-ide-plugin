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
import org.junit.jupiter.api.Assertions.assertFalse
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
        session { server, _ ->
            val target = openLotusBand(server, root)
            val request = reviewedBand(server, target)
            assertBandOutput(server, request)
        }
    }

    @Test
    fun attachesAndDetachesFromTheLiveLotusBandWithoutStoppingIt() {
        val root = Path.of(checkNotNull(System.getenv("SARGA_LSP_LOTUS_RUNTIME_PROJECT"))).toRealPath()
        session { server, editor ->
            val target = openLotusBand(server, root)
            val request = reviewedBand(server, target)
            val noApproval = WorkflowRequest(DebugLaunchSelection(request, "main"))
            assertEquals("execution.unapproved", failure(await(server.launchDebug(noApproval))))
            val grant =
                ActionGrant(target.workspace, "debug.attach", true, target.graphFingerprint, "Observe the live band")
            val token = "observe-lotus-band"
            val playing = server.buildAndRun(WorkflowRequest(request.copy(debugGrant = grant), token))
            try {
                val role = liveRole(editor, token, playing)
                withPausedFixtureBlender(role) { assertDebugLifecycle(server, editor, role, grant) }
                val completed = value(await(playing, LOTUS_NATIVE_SECONDS))
                assertTrue(completed.outputs.any { it.format == "sarga-run-output" })
            } finally {
                if (!playing.isDone) playing.cancel(true)
            }
        }
    }

    private fun liveRole(
        editor: Editor,
        token: String,
        playing: CompletableFuture<WorkflowReply<RunSession>>,
    ): RunRef {
        val wire =
            GsonBuilder()
                .registerTypeAdapterFactory(EnumTypeAdapter.Factory())
                .also(::configureSargaJson)
                .create()
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(LOTUS_NATIVE_SECONDS)
        while (System.nanoTime() < deadline) {
            val progress = editor.progress.poll(1, TimeUnit.SECONDS)
            if (progress == null) {
                if (playing.isDone) {
                    val terminal = await(playing)
                    val details = terminal.diagnostics.joinToString { it.message }
                    error(details.ifBlank { "LotusRing completed before publishing an attachable role." })
                }
                continue
            }
            if (progress.token.left != token) continue
            val event = progress.value.right as JsonObject
            val phase = wire.fromJson(event.get("phase"), OperationPhase::class.java)
            check(phase !in setOf(OperationPhase.FAILED, OperationPhase.CANCELLED)) {
                event.get("diagnostics").toString()
            }
            if (phase != OperationPhase.RUNNING || event.get("stage").asString != "started") continue
            return wire.fromJson(event.getAsJsonObject("snapshot"), RunSession::class.java).roles.single()
        }
        error("The reviewed LotusRing launch produced no live process.")
    }

    private fun assertDebugLifecycle(
        server: TestServer,
        editor: Editor,
        role: RunRef,
        grant: ActionGrant,
    ) {
        val selected =
            ActionContextSelection(
                ActionContextSubject(workflow = ActionWorkflowSelection(run = role)),
                grant.workspace,
            )
        val before = value(await(server.actionContext(selected))).actions
        assertEquals(
            role,
            before
                .single { it.id == "run.stop" }
                .candidates
                .single()
                .workflow
                ?.run,
        )
        assertFalse(before.any { it.id == "run.detach" })
        val request = DebugRequest(role, null, role.build.identity, grant)
        val attached = value(await(server.attachDebug(WorkflowRequest(request))))
        assertEquals(role, attached.run)
        assertEquals("observe", attached.mode)
        val pause = DebugCommand(role, "pause", null, null, null, null, attached.sessionId)
        assertEquals("sdk.debug-observation-only", failure(await(server.debugCommand(pause))))
        val session = DebugSessionRef(role, attached.sessionId)
        val after = value(await(server.actionContext(selected))).actions
        assertEquals(
            session,
            after
                .single { it.id == "run.detach" }
                .candidates
                .single()
                .workflow
                ?.debugger,
        )
        assertLiveObservation(server, editor, session)
        assertTrue(await(server.detachDebug(role)).diagnostics.isEmpty())
        assertEquals("debug.not-attached", failure(await(server.observeDebug(WorkflowRequest(session)))))
    }

    private fun assertLiveObservation(
        server: TestServer,
        editor: Editor,
        session: DebugSessionRef,
    ) {
        val token = "lotus-debug-observer"
        val observing = server.observeDebug(WorkflowRequest(session, token))
        try {
            val checkpoint =
                generateSequence { editor.untilToken(token).value.right as JsonObject }
                    .first { it.get("stage").asString == "checkpoint" }
            assertEquals(session.sessionId, checkpoint.getAsJsonObject("snapshot").get("sessionId").asString)
            assertFalse(observing.isDone)
            val operation = CancelOperation(checkpoint.get("operationId").asString)
            val workspace = checkNotNull(session.run.build.target).workspace
            val subject = ActionContextSubject(workflow = ActionWorkflowSelection(operationId = operation.id))
            val context = value(await(server.actionContext(ActionContextSelection(subject, workspace))))
            val cancel =
                context.actions
                    .single { it.id == "operation.cancel" }
                    .candidates
                    .single()
                    .workflow
                    ?.active
            assertEquals(operation.id, cancel?.id)
            assertEquals(workspace, cancel?.workspace)
            assertEquals(
                "operation.unavailable",
                failure(
                    await(
                        server.actionContext(
                            ActionContextSelection(subject, workspace.copy(revision = workspace.revision + 1)),
                        ),
                    ),
                ),
            )
            assertTrue(await(server.cancel(operation)).diagnostics.isEmpty())
            assertEquals(OperationPhase.CANCELLED, await(observing).phase)
        } finally {
            if (!observing.isDone) observing.cancel(true)
        }
    }

    private fun openLotusBand(
        server: TestServer,
        root: Path,
    ): TargetRef {
        val authored = root.resolve("lotus-ring").toRealPath()
        await(server.initialize(initialize(authored)))
        server.initialized(InitializedParams())
        val project = value(await(server.openProject(OpenProject(authored.toUri()))))
        return project.targets.single { it.ref.module == ":" && it.ref.target == "component-band" }.ref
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
        val first = await(server.buildAndRun(WorkflowRequest(request)), LOTUS_NATIVE_SECONDS)
        assertEquals(OperationPhase.COMPLETED, first.phase) { first.diagnostics.joinToString { it.message } }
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
        val rerun = server.rerun(WorkflowRequest(Confirmed(role, request.launch.grant)))
        val repeated = value(await(rerun, LOTUS_NATIVE_SECONDS))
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

    private fun <T> await(
        reply: CompletableFuture<T>,
        timeoutSeconds: Long = LOTUS_RPC_TIMEOUT_SECONDS,
    ): T = reply.get(timeoutSeconds, TimeUnit.SECONDS)

    private fun <T> value(reply: WorkflowReply<T>): T =
        checkNotNull(reply.value) { reply.diagnostics.joinToString { "${it.code}: ${it.message}" } }

    private fun failure(reply: WorkflowReply<*>): String {
        assertNull(reply.value)
        return reply.diagnostics.single().code
    }
}

private const val LOTUS_RUNTIME_TIMEOUT_SECONDS = 1500L
private const val LOTUS_NATIVE_SECONDS = 600L
private const val LOTUS_RPC_TIMEOUT_SECONDS = 180L

private const val BLENDER_CHECKPOINT_SECONDS = 30L
private const val BLENDER_PROCESS_POLL_MILLIS = 25L
private const val BLENDER_SIGNAL_TIMEOUT_SECONDS = 5L

private fun withPausedFixtureBlender(
    run: RunRef,
    action: () -> Unit,
) {
    val root = Path.of(checkNotNull(run.build.target).workspace.root).toRealPath()
    val blender = findFixtureBlender(root)
    signalFixtureBlender(blender, "-STOP")
    try {
        action()
    } finally {
        if (blender.isAlive) signalFixtureBlender(blender, "-CONT")
    }
}

private fun findFixtureBlender(project: Path): ProcessHandle {
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(BLENDER_CHECKPOINT_SECONDS)
    do {
        val matches =
            ProcessHandle.current().descendants().use { descendants ->
                descendants
                    .filter { child ->
                        val executable =
                            child
                                .info()
                                .command()
                                .orElse("")
                                .substringAfterLast('/')
                        val owner =
                            child
                                .parent()
                                .map {
                                    it.info().arguments().orElse(
                                        emptyArray(),
                                    )
                                }.orElse(emptyArray())
                        val location = owner.dropWhile { it != "-C" }.getOrNull(1)
                        child.isAlive && executable.equals("blender", ignoreCase = true) &&
                            location?.let { Path.of(it).startsWith(project) } == true
                    }.toList()
            }
        check(matches.size <= 1) { "Expected one Blender process owned by the LotusRing test." }
        matches.singleOrNull()?.let { return it }
        Thread.sleep(BLENDER_PROCESS_POLL_MILLIS)
    } while (System.nanoTime() < deadline)
    error("The SDK did not start Blender for the isolated LotusRing project.")
}

private fun signalFixtureBlender(
    process: ProcessHandle,
    signal: String,
) {
    val command = ProcessBuilder("/bin/kill", signal, process.pid().toString()).start()
    check(command.waitFor(BLENDER_SIGNAL_TIMEOUT_SECONDS, TimeUnit.SECONDS) && command.exitValue() == 0) {
        "Blender process signal failed."
    }
}
