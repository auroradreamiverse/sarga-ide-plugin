package aurora.dreamiverse.sarga.ide.adapter.debugprotocol

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.LaunchRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunSession
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import aurora.dreamiverse.sarga.ide.integration.sarga.sdk.SargaSdkAdapter
import com.google.gson.Gson
import org.eclipse.lsp4j.debug.ConfigurationDoneArguments
import org.eclipse.lsp4j.debug.DisconnectArguments
import org.eclipse.lsp4j.debug.ExitedEventArguments
import org.eclipse.lsp4j.debug.InitializeRequestArguments
import org.eclipse.lsp4j.debug.OutputEventArguments
import org.eclipse.lsp4j.debug.ProcessEventArguments
import org.eclipse.lsp4j.debug.ProcessEventArgumentsStartMethod
import org.eclipse.lsp4j.debug.ProgressEndEventArguments
import org.eclipse.lsp4j.debug.ProgressStartEventArguments
import org.eclipse.lsp4j.debug.SetExceptionBreakpointsArguments
import org.eclipse.lsp4j.debug.TerminateArguments
import org.eclipse.lsp4j.debug.TerminatedEventArguments
import org.eclipse.lsp4j.debug.launch.DSPLauncher
import org.eclipse.lsp4j.debug.services.IDebugProtocolClient
import org.eclipse.lsp4j.debug.services.IDebugProtocolServer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.function.Function

@EnabledOnOs(OS.MAC, architectures = ["aarch64"])
@EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
@EnabledIfEnvironmentVariable(named = "SARGA_LOTUSRING_PROJECT", matches = ".+")
@EnabledIfEnvironmentVariable(named = "SARGA_DAP_APPLICATION", matches = ".+")
@Timeout(LOTUS_DEBUG_TEST_SECONDS)
class LotusRingDebugAdapterIntegrationTest {
    @TempDir
    lateinit var sandbox: Path

    @Test
    fun rejectsAnUnsupportedProjectDialectBeforeOpeningThePackagedProtocol() {
        val installation = Path.of(checkNotNull(System.getenv("SARGA_DAP_APPLICATION")))
        val command = installation.resolve("bin/adapter.debug-protocol").toString()
        val output = sandbox.resolve("invalid-adapter.out")
        val errors = sandbox.resolve("invalid-adapter.log")
        val process =
            ProcessBuilder(command, "--target", """{"dialect":"python"}""")
                .directory(sandbox.toFile())
                .redirectOutput(output.toFile())
                .redirectError(errors.toFile())
                .start()
        try {
            process.outputStream.close()
            assertTrue(process.waitFor(DAP_WAIT_SECONDS, TimeUnit.SECONDS))
            assertEquals(2, process.exitValue())
            assertEquals(0L, Files.size(output))
            assertTrue(Files.readString(errors).contains("Unknown Sarga project dialect."))
        } finally {
            if (process.isAlive) process.destroyForcibly()
        }
    }

    @Test
    fun reportsRealBlenderCheckpointsAndExactExitFromThePackagedAdapter() {
        val target = copyProject()
        withAdapter(target) { server, editor ->
            withRun(target) { run, role ->
                withPausedBlender(role) {
                    server.attach(mapOf("sarga" to attachRequest(role))).await()
                    val progress = editor.progressStart.next()
                    assertEquals("Attach to Sarga run", progress.title)
                    assertTrue(progress.cancellable)
                    assertEquals(progress.progressId, editor.progressEnd.next().progressId)
                    val process = editor.processes.next()
                    assertEquals(ProcessEventArgumentsStartMethod.ATTACH, process.startMethod)
                    assertProcess(role, process)
                    server.configurationDone(ConfigurationDoneArguments()).await()
                }
                editor.completion.await()
                assertEquals(0, editor.exits.next().exitCode)
                val output = editor.console.toList().joinToString("") { it.output }
                assertTrue(output.contains("translation"), output)
                assertTrue(output.contains(".py"), output)
                assertTrue(value(run).outputs.any { it.format == "sarga-run-output" })
            }
        }
    }

    @Test
    fun detachesAnObservedBlenderRunAndRejectsOwnershipChanges() {
        val target = copyProject()
        withAdapter(target) { server, editor ->
            withRun(target) { run, role ->
                withPausedBlender(role) {
                    server.attach(mapOf("sarga" to attachRequest(role))).await()
                    assertProcess(role, editor.processes.next())
                    assertRejection("debug session's own launch", server.terminate(TerminateArguments()))
                    val stop = DisconnectArguments().apply { terminateDebuggee = true }
                    assertRejection("supported disconnect action", server.disconnect(stop))
                    val filters = SetExceptionBreakpointsArguments().apply { this.filters = arrayOf("uncaught") }
                    assertRejection("supported exception filters", server.setExceptionBreakpoints(filters))
                    filters.filters = emptyArray()
                    assertTrue(
                        server
                            .setExceptionBreakpoints(filters)
                            .await()
                            .breakpoints
                            .isEmpty(),
                    )
                    server.disconnect(DisconnectArguments().apply { terminateDebuggee = false }).await()
                }
                editor.completion.await()
                assertTrue(editor.exits.isEmpty())
                assertTrue(value(run).outputs.any { it.format == "sarga-run-output" })
            }
        }
    }

    @Test
    fun detachesFromARealBlenderRunBeforeAnEditorTransportIsConnected() {
        val target = copyProject()
        withRun(target) { run, role ->
            withPausedBlender(role) {
                DapTestTransport.withServer(target) { server, _, _ ->
                    val options =
                        initialize().apply {
                            supportsProgressReporting = true
                            supportsInvalidatedEvent = true
                        }
                    server.initialize(options).await()
                    server.attach(mapOf("sarga" to attachRequest(role))).await()
                    server.configurationDone(ConfigurationDoneArguments()).await()
                    server.disconnect(DisconnectArguments().apply { terminateDebuggee = false }).await()
                }
            }
            assertTrue(value(run).outputs.any { it.format == "sarga-run-output" })
        }
    }

    private fun copyProject(): TargetRef {
        val source = Path.of(checkNotNull(System.getenv("SARGA_LOTUSRING_PROJECT"))).resolve("lotus-ring")
        val project = Files.createDirectory(sandbox.resolve("lotus-ring")).toRealPath()
        val inputs =
            listOf("sarga.build.json", "sarga.run.json", "sarga.project.json", "blender-package.local.properties")
        inputs.forEach { input -> Files.copy(source.resolve(input), project.resolve(input)) }
        Files.walk(source.resolve("src")).use { paths ->
            paths.forEach { path -> Files.copy(path, project.resolve(source.relativize(path))) }
        }
        val manifest = Files.readAllBytes(project.resolve("sarga.project.json"))
        val fingerprint = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(manifest))
        val sdk = checkNotNull(System.getenv("SARGA_SDK_EXECUTABLE"))
        return TargetRef(
            WorkspaceRef("lotus-observation", project.toUri(), 1),
            ":",
            "direct-ring",
            sdk,
            fingerprint,
            SourceDialect.KOTLIN,
        )
    }

    private fun withAdapter(
        target: TargetRef,
        work: (IDebugProtocolServer, LotusDebugEditor) -> Unit,
    ) {
        val installation = Path.of(checkNotNull(System.getenv("SARGA_DAP_APPLICATION")))
        val command = installation.resolve("bin/adapter.debug-protocol").toString()
        val selection = Gson().toJsonTree(target).asJsonObject.apply { addProperty("dialect", target.dialect.id) }
        val errors = sandbox.resolve("debug-adapter.log")
        val process =
            ProcessBuilder(command, "--target", selection.toString())
                .directory(Path.of(target.workspace.root).toFile())
                .redirectError(errors.toFile())
                .start()
        try {
            withEditor(process, work)
            assertTrue(process.waitFor(DAP_WAIT_SECONDS, TimeUnit.SECONDS))
            assertEquals(0, process.exitValue(), Files.readString(errors))
        } finally {
            if (process.isAlive) process.destroyForcibly()
        }
    }

    private fun withEditor(
        process: Process,
        work: (IDebugProtocolServer, LotusDebugEditor) -> Unit,
    ) {
        Executors.newVirtualThreadPerTaskExecutor().use { executor ->
            try {
                val editor = LotusDebugEditor()
                val launcher =
                    DSPLauncher.createClientLauncher(
                        editor,
                        process.inputStream,
                        process.outputStream,
                        executor,
                        Function.identity(),
                    )
                launcher.startListening()
                val init =
                    InitializeRequestArguments().apply {
                        adapterID = "sarga"
                        pathFormat = "path"
                        supportsProgressReporting = true
                        supportsInvalidatedEvent = true
                        linesStartAt1 = true
                        columnsStartAt1 = true
                    }
                val server = launcher.remoteProxy
                val capabilities = server.initialize(init).await()
                assertTrue(capabilities.supportsCancelRequest)
                assertFalse(capabilities.supportsTerminateRequest)
                work(server, editor)
            } finally {
                process.outputStream.close()
                if (!process.waitFor(DAP_WAIT_SECONDS, TimeUnit.SECONDS)) process.destroyForcibly()
            }
        }
    }

    private fun withRun(
        target: TargetRef,
        work: (Operation<RunSession>, RunRef) -> Unit,
    ) {
        SargaSdkAdapter().use { owner ->
            val build =
                BuildRequest(
                    target,
                    "jvm",
                    "main",
                    "macos",
                    "aarch64",
                    "local-jvm",
                    "plan-archive",
                    grant(target, "plan-archive"),
                )
            val archive = checkNotNull(value(owner.build(build)).primary)
            val inputs = checkNotNull(archive.launch)
            val approval = grant(target, "run")
            val launch =
                LaunchRequest(
                    target,
                    archive,
                    "local-desktop",
                    inputs.variant,
                    inputs.entries.single(),
                    null,
                    emptyList(),
                    inputs.roles,
                    false,
                    approval,
                )
            val run = owner.launch(value(owner.resolve(launch)), approval)
            try {
                val started =
                    run.events().use { events ->
                        events.filter { it.stage == "started" && it.snapshot != null }.findFirst().orElseThrow()
                    }
                work(run, checkNotNull(started.snapshot).roles.single())
            } finally {
                run.cancel()
            }
        }
    }
}

private class LotusDebugEditor : IDebugProtocolClient {
    val progressStart = LinkedBlockingQueue<ProgressStartEventArguments>()
    val progressEnd = LinkedBlockingQueue<ProgressEndEventArguments>()
    val processes = LinkedBlockingQueue<ProcessEventArguments>()
    val console = LinkedBlockingQueue<OutputEventArguments>()
    val exits = LinkedBlockingQueue<ExitedEventArguments>()
    val completion = CompletableFuture<TerminatedEventArguments>()

    override fun progressStart(args: ProgressStartEventArguments) {
        progressStart.add(args)
    }

    override fun progressEnd(args: ProgressEndEventArguments) {
        progressEnd.add(args)
    }

    override fun process(args: ProcessEventArguments) {
        processes.add(args)
    }

    override fun output(args: OutputEventArguments) {
        console.add(args)
    }

    override fun exited(args: ExitedEventArguments) {
        exits.add(args)
    }

    override fun terminated(args: TerminatedEventArguments) {
        completion.complete(args)
    }
}

private fun assertProcess(
    run: RunRef,
    event: ProcessEventArguments,
) {
    val expected = run.processId.toIntOrNull()?.takeIf { it > 0 }
    val observed: Int? = event.systemProcessId
    assertEquals(expected, observed)
    assertEquals(run.nativeBinding?.roleId ?: run.role, event.name)
}

private fun attachRequest(role: RunRef): DebugRequest =
    DebugRequest(role, null, role.build.identity, grant(checkNotNull(role.build.target), "debug.attach"))

private fun withPausedBlender(
    role: RunRef,
    action: () -> Unit,
) {
    val project = Path.of(checkNotNull(role.build.target).workspace.root).toString()
    val process = findOwnedBlender(project)

    // Keep the real process alive while the independent adapter opens its SDK connection.
    signalBlender(process, "-STOP")
    try {
        action()
    } finally {
        if (process.isAlive) signalBlender(process, "-CONT")
    }
}

private fun findOwnedBlender(project: String): ProcessHandle {
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(BLENDER_PROCESS_WAIT_SECONDS)
    do {
        val owned =
            ProcessHandle.current().descendants().use { descendants ->
                descendants
                    .filter { child ->
                        val command = child.info().command().orElse("")
                        val parentArguments = child.parent().map { it.info().arguments().orElse(emptyArray()) }
                        child.isAlive && command.substringAfterLast('/').equals("blender", ignoreCase = true) &&
                            parentArguments.orElse(emptyArray()).contains(project)
                    }.toList()
            }
        check(owned.size <= 1) { "The fixture must launch one Blender process." }
        owned.singleOrNull()?.let { return it }
        Thread.sleep(BLENDER_PROCESS_POLL_MILLIS)
    } while (System.nanoTime() < deadline)
    error("The SDK did not start a Blender process for the copied project.")
}

private fun signalBlender(
    process: ProcessHandle,
    signal: String,
) {
    val command = ProcessBuilder("/bin/kill", signal, process.pid().toString()).start()
    try {
        assertTrue(command.waitFor(DAP_WAIT_SECONDS, TimeUnit.SECONDS))
        assertEquals(0, command.exitValue())
    } finally {
        if (command.isAlive) command.destroyForcibly()
    }
}

private fun grant(
    target: TargetRef,
    action: String,
): ActionGrant =
    ActionGrant(target.workspace, action, true, target.graphFingerprint, "Review LotusRing for Blender observation")

private fun assertRejection(
    message: String,
    reply: CompletableFuture<*>,
) {
    val error = assertThrows(ExecutionException::class.java) { reply.await() }
    assertTrue(
        error.cause
            ?.message
            .orEmpty()
            .contains(message),
        error.cause?.message,
    )
}

private fun <T> CompletableFuture<T>.await(): T = get(DAP_WAIT_SECONDS, TimeUnit.SECONDS)

private fun <T> LinkedBlockingQueue<T>.next(): T = checkNotNull(poll(DAP_WAIT_SECONDS, TimeUnit.SECONDS))

private fun <T> value(operation: Operation<T>): T =
    value(
        checkNotNull(
            operation.events().use {
                it.toList().last().terminal
            },
        ),
    )

private fun <T> value(result: Result<T>): T =
    when (result) {
        is Result.Success -> result.value
        is Result.Failure -> error(result.diagnostics.joinToString { "${it.code}: ${it.message}" })
    }

private const val LOTUS_DEBUG_TEST_SECONDS = 180L
private const val DAP_WAIT_SECONDS = 40L
private const val BLENDER_PROCESS_WAIT_SECONDS = 5L
private const val BLENDER_PROCESS_POLL_MILLIS = 25L
