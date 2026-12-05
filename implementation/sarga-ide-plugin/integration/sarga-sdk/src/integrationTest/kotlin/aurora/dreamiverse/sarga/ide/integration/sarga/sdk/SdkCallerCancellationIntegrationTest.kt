package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTimeoutPreemptively
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

@EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
@EnabledIfEnvironmentVariable(named = "SARGA_REFERENCE_CHECKOUT", matches = ".+")
@EnabledOnOs(OS.LINUX, OS.MAC)
class SdkCallerCancellationIntegrationTest {
    @TempDir
    lateinit var root: Path

    @ParameterizedTest
    @ValueSource(strings = ["version", "operation-search", "pipeline-search", "pipeline-graph", "init"])
    fun preservesTheInterruptAndCancelsTheSelectedSdkRequest(command: String) {
        val project = InstalledSdkProject(root)
        val launcher = writeSdkLauncher(root, "/sdk-interrupted-request.sh")
        val installed =
            if (command == "pipeline-graph") {
                project.initializePublishedStarter("acting-preview")
            } else {
                project.initialize()
            }
        val target = installed.copy(sdk = launcher.toString(), target = "acting-preview")
        registerPreview(project.root)
        val fault = launcher.resolveSibling("interrupted-command")
        val query = PipelineQuery(target, ":acting-preview", null, grant(target, "pipeline.discover"))
        SargaSdkAdapter().use { adapter ->
            Files.writeString(fault, command)
            assertCancelled(interrupt(launcher) { sdkRequest(adapter, target, query, command) })
            val temporary = launcher.resolveSibling("native-temporary")
            if (Files.exists(temporary)) {
                assertFalse(Files.exists(Path.of(Files.readString(temporary).trim())))
            }
            assertFalse(Files.exists(project.root.resolve("review")))
            assertFalse(Files.exists(project.root.resolve("build/sarga/ide")))

            Files.delete(fault)
            val rebound = value(adapter.bind(target)).pipelines
            assertEquals(":acting-preview", value(rebound.discover(query)).items.single().id)
        }
    }

    @Test
    fun publishesCancelledBuildEventsWhenTheSdkBindingIsInterrupted() {
        val project = InstalledSdkProject(root)
        val launcher = writeSdkLauncher(root, "/sdk-interrupted-request.sh")
        val target = project.initialize().copy(sdk = launcher.toString())
        Files.writeString(launcher.resolveSibling("interrupted-command"), "version")
        SargaSdkAdapter().use { adapter ->
            val operation = interrupt(launcher) { adapter.build(build(target)) }
            val terminal = operation.events().use { it.toList().last() }
            assertCancelled(checkNotNull(terminal.terminal))
            assertEquals(OperationPhase.CANCELLED, terminal.phase)
            assertTrue(terminal.outputs.isEmpty())
            assertFalse(Files.exists(project.root.resolve("build/sarga/ide")))
        }
    }

    @Test
    fun reportsCancellationWhenAnInterruptedRequestReadsTheSavedCatalogue() {
        val project = InstalledSdkProject(root)
        val target = project.initialize()
        registerPreview(project.root)
        val query = PipelineQuery(target, ":acting-preview", null, grant(target, "pipeline.discover"))
        SargaSdkAdapter().use { adapter ->
            val pipelines = value(adapter.bind(target)).pipelines
            val interrupted =
                FutureTask {
                    Thread.currentThread().interrupt()
                    val reply = pipelines.discover(query)
                    reply to Thread.currentThread().isInterrupted
                }
            Thread.startVirtualThread(interrupted)
            val (reply, stillInterrupted) = interrupted.get(REQUEST_TIMEOUT.toSeconds(), TimeUnit.SECONDS)
            assertCancelled(reply)
            assertTrue(stillInterrupted)
            assertEquals(":acting-preview", value(pipelines.discover(query)).items.single().id)
        }
    }

    private fun sdkRequest(
        adapter: SargaSdkAdapter,
        target: TargetRef,
        query: PipelineQuery,
        command: String,
    ): Result<*> =
        when (command) {
            "version" -> {
                adapter.bind(target)
            }

            "operation-search" -> {
                adapter.check(build(target))
            }

            "pipeline-search" -> {
                value(adapter.bind(target)).pipelines.discover(query)
            }

            "pipeline-graph" -> {
                val pipelines = value(adapter.bind(target)).pipelines
                val entry = value(pipelines.discover(query)).items.single()
                val approval = grant(target, "pipeline.inspect")
                val request = PipelineRequest(target, checkNotNull(entry.ref), null, emptyList(), null, approval, entry)
                pipelines.graph(request)
            }

            "init" -> {
                value(adapter.bind(target)).project.prepareScaffold(scaffold(target))
            }

            else -> {
                error("Unknown SDK request: $command")
            }
        }

    private fun <T> interrupt(
        launcher: Path,
        request: () -> T,
    ): T {
        val completed =
            FutureTask {
                val reply = request()
                reply to Thread.currentThread().isInterrupted
            }
        val caller = Thread.startVirtualThread(completed)
        try {
            val marker = launcher.resolveSibling("waiting-process")
            val child =
                assertTimeoutPreemptively<ProcessHandle>(REQUEST_TIMEOUT) {
                    while (Files.notExists(marker)) {
                        check(!completed.isDone) {
                            "The SDK request returned before it could be interrupted: ${completed.get().first}"
                        }
                        Thread.sleep(POLL_MILLIS)
                    }
                    val pid = Files.readString(marker).trim().toLong()
                    ProcessHandle.of(pid).orElseThrow()
                }
            assertTrue(child.isAlive)
            caller.interrupt()
            val (reply, interrupted) = completed.get(REQUEST_TIMEOUT.toSeconds(), TimeUnit.SECONDS)
            assertTrue(interrupted, "The SDK request must preserve the caller's interrupt flag.")
            child.onExit().get(REQUEST_TIMEOUT.toSeconds(), TimeUnit.SECONDS)
            assertFalse(child.isAlive)
            return reply
        } finally {
            caller.interrupt()
        }
    }

    private fun registerPreview(project: Path) {
        val reference = Path.of(checkNotNull(System.getenv("SARGA_REFERENCE_CHECKOUT")))
        val workflows = Files.createDirectories(project.resolve("src/main/pipelines"))
        Files.copy(
            reference.resolve("examples/blender/acting/pipelines/preview.yaml"),
            workflows.resolve("preview.yaml"),
        )
        Files.writeString(
            project.resolve("sarga.run.json"),
            """{"pipelines":[{"id":":acting-preview","source":"src/main/pipelines/preview.yaml"}]}""",
        )
    }

    private fun build(target: TargetRef): BuildRequest =
        BuildRequest(target, target.target, "pipeline", "jvm", "any", null, "compile", grant(target, "compile"))

    private fun scaffold(target: TargetRef): ScaffoldRequest =
        ScaffoldRequest(
            workspace = target.workspace,
            parent = target.workspace.root,
            name = "review",
            kind = "project",
            sdk = target.sdk,
            dialect = target.dialect,
            starter = null,
            modules = emptyList(),
            capabilities = emptySet(),
            targets = emptyList(),
            wrapper = true,
        )

    private fun grant(
        target: TargetRef,
        action: String,
    ) = ActionGrant(target.workspace, action, true, target.graphFingerprint, "approved")

    private fun assertCancelled(reply: Result<*>) {
        val diagnostic = (reply as Result.Failure).diagnostics.single()
        assertEquals("sdk.cancelled", diagnostic.code, diagnostic.message)
    }

    private fun <T> value(reply: Result<T>): T =
        when (reply) {
            is Result.Success -> reply.value
            is Result.Failure -> error(reply.diagnostics.joinToString { it.message })
        }

    private companion object {
        val REQUEST_TIMEOUT: Duration = Duration.ofSeconds(15)
        const val POLL_MILLIS = 10L
    }
}
