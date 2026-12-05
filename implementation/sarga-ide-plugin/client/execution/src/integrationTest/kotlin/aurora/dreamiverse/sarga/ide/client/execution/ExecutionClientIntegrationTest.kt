package aurora.dreamiverse.sarga.ide.client.execution

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildRunRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugCommand
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugSessionRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.LaunchRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunDestinationQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunSession
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import aurora.dreamiverse.sarga.ide.integration.gradle.GradleAdapter
import aurora.dreamiverse.sarga.ide.integration.sarga.sdk.SargaSdkAdapter
import aurora.dreamiverse.sarga.ide.service.creative.artefacts.ArtefactService
import aurora.dreamiverse.sarga.ide.service.execution.build.BuildService
import aurora.dreamiverse.sarga.ide.service.execution.debugger.DebuggerService
import aurora.dreamiverse.sarga.ide.service.execution.run.RunService
import aurora.dreamiverse.sarga.ide.service.execution.runtime.inspection.RuntimeInspectionService
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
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
import java.util.concurrent.TimeUnit

@EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
class ExecutionClientIntegrationTest {
    @TempDir
    lateinit var root: Path

    @Test
    @EnabledIfEnvironmentVariable(named = "SARGA_LOTUSRING_PROJECT", matches = ".+")
    @EnabledOnOs(OS.MAC, architectures = ["aarch64"])
    @Timeout(LOTUS_EXECUTION_TIMEOUT_SECONDS)
    fun launchesTheReviewedLotusArchiveAndRefusesItsChangedBytes() =
        withClient("component-band") { client, request ->
            val operation = client.buildAndRun(request)
            val firstPass = events(operation)
            val completed = success(checkNotNull(firstPass.last().terminal))
            val process = completed.roles.single()
            val output = process.build
            assertTrue(output in firstPass.single { it.stage == "build-output" }.outputs)
            assertEquals("local-desktop", process.destinationId)
            val query = RunDestinationQuery(request.build.target, output, entry = process.entryId, role = process.role)
            assertEquals(
                listOf(process.destinationId),
                success(client.runCatalogue.destinationOptions(query)).map { it.id },
            )
            val rendered = completed.outputs.single { it.format == "sarga-run-output" }
            assertEquals("final.blend", Path.of(rendered.uri).fileName.toString())
            assertEquals(rendered.identity, digest(Path.of(rendered.uri)))
            assertTrue(firstPass.all { it.operationId == operation.id })
            assertEquals(firstPass.indices.map(Int::toLong), firstPass.map { it.sequence })
            assertEquals(firstPass, events(operation))

            assertEquals(
                "execution.unapproved",
                failed(terminal(client.rerun(process, request.launch.grant.copy(trusted = false)))).code,
            )
            val retried = success(terminal(client.rerun(process, request.launch.grant))).roles.single()
            assertEquals(output, retried.build)
            assertTrue(retried.id != process.id)
            assertEquals("run.inactive", failed(client.stop(process)).code)

            Files.writeString(Path.of(output.uri), "modified after build")
            val existing = events(client.runExisting(request.launch.copy(build = output)))
            assertEquals("artefact.modified", failed(checkNotNull(existing.last().terminal)).code)
            assertTrue(existing.none { it.snapshot != null })
        }

    @Test
    @EnabledIfEnvironmentVariable(named = "SARGA_LOTUSRING_PROJECT", matches = ".+")
    @EnabledOnOs(OS.MAC, architectures = ["aarch64"])
    fun reviewsLotusDestinationAndDebugChoicesBeforeBuilding() =
        withClient("component-band") { client, request ->
            assertEquals(listOf("local"), success(client.destinations(request.build.target)).map { it.id })
            assertEquals(
                request.build.declaredAction,
                success(client.buildCatalogue.actions(request.build.target)).single { it.id == request.build.action },
            )
            assertTrue(success(client.validate(request.build)).isEmpty())
            val missing =
                events(client.buildAndRun(request.copy(launch = request.launch.copy(destinationId = "android"))))
            assertEquals("sdk.unsupported", failed(checkNotNull(missing.last().terminal)).code)
            assertEquals("execution.unapproved", failed(terminal(client.debugGame(request, "main"))).code)
            val debug = request.copy(debugGrant = grant(request.build.target, "debug.attach"))
            assertEquals("execution.debug-role", failed(terminal(client.debugGame(debug, "server"))).code)
            assertEquals(
                "execution.debug-role",
                failed(terminal(client.buildAndRun(debug.copy(launch = debug.launch.copy(roles = emptyList()))))).code,
            )
            assertFalse(Files.exists(root.resolve("build/sarga/ide")))
        }

    @Test
    @EnabledIfEnvironmentVariable(named = "SARGA_LOTUSRING_PROJECT", matches = ".+")
    @EnabledOnOs(OS.MAC, architectures = ["aarch64"])
    @Timeout(LOTUS_EXECUTION_TIMEOUT_SECONDS)
    fun attachesToTheHostedLotusRunAndDetachesWithoutStoppingIt() =
        withClient("component-band") { client, request ->
            val approval = grant(request.build.target, "debug.attach")
            val operation = client.buildAndRun(request.copy(debugGrant = approval))
            try {
                val role = liveRole(operation)
                val closed =
                    whileBlenderIsLive(role) {
                        val attach = DebugRequest(role, null, role.build.identity, approval)
                        val attached = success(terminal(client.attach(attach)))
                        assertEquals(role, attached.run)
                        assertEquals("observe", attached.mode)
                        val pause = DebugCommand(role, "pause", null, null, null, null, attached.sessionId)
                        assertEquals("sdk.debug-observation-only", failed(client.debug(pause)).code)
                        success(client.detach(role))
                        DebugSessionRef(role, attached.sessionId)
                    }
                assertEquals("debug.not-attached", failed(terminal(client.observeDebug(closed))).code)
                assertTrue(success(terminal(operation)).outputs.any { it.format == "sarga-run-output" })
            } finally {
                operation.cancel()
            }
        }

    @Test
    fun returnsNativeCompileFailureWithoutStartingLaunch() =
        withClient { client, request ->
            Files.writeString(root.resolve("src/main/sarga/example/Main.sarga"), "this violates Sarga syntax")
            val standalone = failed(terminal(client.build(request.build)))
            val collected = events(client.buildAndRun(request))
            val failure = failed(checkNotNull(collected.last().terminal))
            assertEquals(OperationPhase.FAILED, collected.last().phase)
            assertEquals(standalone.code, failure.code)
            assertTrue(failure.message.isNotBlank())
            assertTrue(collected.any { it.stage == "compile" })
            assertTrue(collected.none { it.stage == "process-started" })
            assertFalse(Files.exists(root.resolve("build/sarga/ide/runs")))
        }

    private fun withClient(
        lotusTarget: String? = null,
        run: (ExecutionClient, BuildRunRequest) -> Unit,
    ) {
        val project = root.toRealPath()
        if (lotusTarget != null) copyLotus(project) else writeModel()
        val target =
            TargetRef(
                WorkspaceRef("launch-review", project.toUri(), 1),
                ":",
                lotusTarget ?: "main",
                System.getenv("SARGA_SDK_EXECUTABLE"),
                digest(project.resolve("sarga.project.json")),
                SourceDialect.KOTLIN,
            )
        GradleAdapter().use { gradle ->
            SargaSdkAdapter().use { sdk ->
                val build = BuildService(gradle, sdk)
                val runs = RunService(sdk)
                val launch = GameLaunchFlow(ArtefactService(success(sdk.bind(target)).artefacts), build, runs)
                val client =
                    ExecutionClient(
                        build,
                        runs,
                        launch,
                        DebugAttachFlow(launch, DebuggerService(sdk)),
                        RuntimeInspectionService(sdk),
                    )
                val buildRequest =
                    if (lotusTarget != null) {
                        val action = success(build.actions(target)).single { it.id == "plan-archive" }
                        BuildRequest(
                            target,
                            action.variant,
                            action.roles.single(),
                            action.platform,
                            action.architecture,
                            action.profile,
                            action.id,
                            grant(target, action.id).copy(selectionFingerprint = action.selectionFingerprint),
                            action,
                        )
                    } else {
                        BuildRequest(target, "main", "model", "jvm", "any", null, "compile", grant(target, "compile"))
                    }
                val launchRequest =
                    LaunchRequest(
                        target,
                        null,
                        if (lotusTarget != null) "local-desktop" else "local",
                        buildRequest.variant,
                        lotusTarget?.removePrefix("component-")?.let { ":$it" },
                        null,
                        emptyList(),
                        listOf(if (lotusTarget != null) "main" else "client"),
                        false,
                        grant(target, "run"),
                    )
                run(client, BuildRunRequest(buildRequest, launchRequest))
            }
        }
    }

    private fun writeModel() {
        val source = root.resolve("src/main/sarga/example/Main.sarga")
        Files.createDirectories(source.parent)
        Files.writeString(
            source,
            """
            package example

            import aurora.dreamiverse.sarga.libraries.foundation.model.CreativeContext
            import aurora.dreamiverse.sarga.libraries.foundation.model.CreativeModel
            import aurora.dreamiverse.sarga.libraries.foundation.model.CreativeModelProvider

            class MainModel : CreativeModelProvider {
                override fun buildModel(context: CreativeContext): CreativeModel =
                    context.model("launch-review") {}
            }
            """.trimIndent(),
        )
        Files.writeString(
            root.resolve("sarga.project.json"),
            """{"projects":[{"directory":"","projectPath":":"}],"schemaVersion":1,"targets":[""" +
                """{"id":":main","kind":"MODEL","providerClass":"example.MainModel"}]}""",
        )
    }

    private fun grant(
        target: TargetRef,
        action: String,
    ) = ActionGrant(target.workspace, action, true, target.graphFingerprint, "approved")

    private fun <T> events(operation: Operation<T>) = operation.events().use { it.toList() }

    private fun <T> terminal(operation: Operation<T>) = checkNotNull(events(operation).last().terminal)

    private fun failed(result: Result<*>) = (result as Result.Failure).diagnostics.first()
}

private fun <T> success(result: Result<T>): T =
    when (result) {
        is Result.Success -> result.value
        is Result.Failure -> error(result.diagnostics.joinToString { it.message })
    }

private fun liveRole(operation: Operation<RunSession>) =
    operation.events().use { stream ->
        val checkpoint =
            stream
                .filter { (it.stage == "started" && it.snapshot != null) || it.terminal != null }
                .findFirst()
                .orElseThrow { IllegalStateException("The SDK run ended without a process or terminal result.") }
        checkpoint.terminal?.let(::success)
        val snapshot = checkNotNull(checkpoint.snapshot) { "The SDK run completed without starting a live process." }
        snapshot.roles.single()
    }

private fun copyLotus(project: Path) {
    val source = Path.of(checkNotNull(System.getenv("SARGA_LOTUSRING_PROJECT"))).resolve("lotus-ring")
    val paths =
        listOf("sarga.build.json", "sarga.run.json", "sarga.project.json", "blender-package.local.properties")
    paths.forEach { path -> Files.copy(source.resolve(path), project.resolve(path)) }
    Files.walk(source.resolve("src")).use { files ->
        files.forEach { path -> Files.copy(path, project.resolve(source.relativize(path))) }
    }
}

private fun digest(file: Path): String =
    HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file)))

private const val LOTUS_EXECUTION_TIMEOUT_SECONDS = 180L

private const val BLENDER_START_SECONDS = 30L
private const val BLENDER_PROCESS_POLL_MILLIS = 25L

private fun <T> whileBlenderIsLive(
    binding: RunRef,
    action: () -> T,
): T {
    val project = Path.of(checkNotNull(binding.build.target).workspace.root).toString()
    val process = ownedBlender(project)
    // Preserve the live checkpoint through the independent SDK host's attachment review.
    signal(process, "-STOP")
    try {
        return action()
    } finally {
        if (process.isAlive) signal(process, "-CONT")
    }
}

private fun ownedBlender(project: String): ProcessHandle {
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(BLENDER_START_SECONDS)
    do {
        val processes =
            ProcessHandle.current().descendants().use { descendants ->
                descendants
                    .filter { child ->
                        val executable =
                            child
                                .info()
                                .command()
                                .orElse("")
                                .substringAfterLast('/')
                        val parentArguments = child.parent().map { it.info().arguments().orElse(emptyArray()) }
                        child.isAlive && executable.equals("blender", ignoreCase = true) &&
                            parentArguments.orElse(emptyArray()).contains(project)
                    }.toList()
            }
        check(processes.size <= 1) { "Expected one Blender process for the copied LotusRing project." }
        processes.singleOrNull()?.let { return it }
        Thread.sleep(BLENDER_PROCESS_POLL_MILLIS)
    } while (System.nanoTime() < deadline)
    error("The copied LotusRing project did not start Blender.")
}

private fun signal(
    process: ProcessHandle,
    signal: String,
) {
    val command = ProcessBuilder("/bin/kill", signal, process.pid().toString()).start()
    try {
        assertTrue(command.waitFor(BLENDER_START_SECONDS, TimeUnit.SECONDS))
        assertEquals(0, command.exitValue())
    } finally {
        if (command.isAlive) command.destroyForcibly()
    }
}
