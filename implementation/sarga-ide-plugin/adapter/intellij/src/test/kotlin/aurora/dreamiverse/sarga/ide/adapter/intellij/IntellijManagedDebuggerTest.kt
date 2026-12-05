package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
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
import com.intellij.execution.executors.DefaultDebugExecutor
import com.intellij.execution.impl.ConsoleViewImpl
import com.intellij.execution.ui.RunContentManager
import com.intellij.openapi.application.EDT
import com.intellij.openapi.util.Disposer
import com.intellij.xdebugger.XDebuggerManager
import com.intellij.xdebugger.impl.XDebugSessionImpl
import com.intellij.xdebugger.impl.ui.XDebugSessionTab
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assume.assumeTrue
import java.awt.GraphicsEnvironment
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

internal class IntellijManagedDebuggerTest : IntellijSdkPlatformTestCase() {
    fun testAttachingThePackagedDebuggerKeepsTheExactBlenderRunAliveAfterDetach() =
        verifyManagedBlenderRun(detachBeforeExit = true)

    fun testDebuggerDisplaysTheNativeTranslationAndClosesWhenBlenderExits() =
        verifyManagedBlenderRun(detachBeforeExit = false)

    private fun verifyManagedBlenderRun(detachBeforeExit: Boolean) {
        assumeTrue(
            "The installed Blender observation fixture requires macOS ARM64.",
            System.getProperty("os.name").startsWith("Mac") && System.getProperty("os.arch") == "aarch64",
        )
        val source = environmentPath("SARGA_LOTUSRING_PROJECT").resolve("lotus-ring")
        val sdk = environmentPath("SARGA_SDK_EXECUTABLE")
        assertTrue(GraphicsEnvironment.isHeadless())
        val sandbox = Files.createTempDirectory("sarga-intellij-attach-").toRealPath()
        try {
            val workspace = Files.createDirectory(sandbox.resolve("lotus-ring"))
            val target = copyAuthoringInputs(source, workspace, sdk)
            interact(120_000) {
                withContext(Dispatchers.IO) {
                    verifyRun(target, workspace, detachBeforeExit)
                }
            }
        } finally {
            sandbox.toFile().deleteRecursively()
        }
    }

    private suspend fun verifyRun(
        target: TargetRef,
        workspace: Path,
        detachBeforeExit: Boolean,
    ) {
        SargaSdkAdapter().use { sdk ->
            val archive = buildArchive(sdk, target)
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
            val operation = sdk.launch(sdk.resolve(launch).value(), approval)
            try {
                val run = observeRunningBlender(operation, target, workspace, detachBeforeExit)
                val result = operation.completed()
                assertEquals(run.id, result.roles.single().id)
                assertTrue(
                    "The original SDK run must publish its output.",
                    result.outputs.any {
                        it.format ==
                            "sarga-run-output"
                    },
                )
            } finally {
                operation.cancel()
            }
        }
    }

    private suspend fun observeRunningBlender(
        operation: Operation<RunSession>,
        target: TargetRef,
        workspace: Path,
        detachBeforeExit: Boolean,
    ): RunRef {
        val paused = AtomicReference<ProcessHandle>()
        try {
            return coroutineScope {
                // Blender can finish before the SDK delivers its first run snapshot to the test.
                val owned =
                    async {
                        val child =
                            awaitChild(workspace) { command, _ ->
                                command.substringAfterLast('/').equals("blender", ignoreCase = true)
                            }
                        signal(child, "-STOP")
                        paused.set(child)
                        child
                    }
                val snapshot =
                    operation.events().use { events ->
                        events.filter { it.stage == "started" && it.snapshot != null }.findFirst().orElseThrow()
                    }
                val run = checkNotNull(snapshot.snapshot).roles.single()
                assertNotNull(run.sdkReview)
                val child = owned.await()
                inspectDebugger(target, run, workspace, child, detachBeforeExit)
                if (detachBeforeExit) {
                    assertTrue("Detaching IntelliJ must leave the reviewed Blender process alive.", child.isAlive)
                } else {
                    assertFalse("The original Blender process completed.", child.isAlive)
                }
                run
            }
        } finally {
            paused.get()?.takeIf { it.isAlive }?.let { signal(it, "-CONT") }
        }
    }

    private fun buildArchive(
        sdk: SargaSdkAdapter,
        target: TargetRef,
    ): ArtefactRef =
        checkNotNull(
            sdk
                .build(
                    BuildRequest(
                        target,
                        "jvm",
                        "main",
                        "macos",
                        "aarch64",
                        "local-jvm",
                        "plan-archive",
                        grant(target, "plan-archive"),
                    ),
                ).completed()
                .primary,
        )

    private suspend fun inspectDebugger(
        target: TargetRef,
        run: RunRef,
        workspace: Path,
        nativeProcess: ProcessHandle,
        detachBeforeExit: Boolean,
    ) {
        val debugger = XDebuggerManager.getInstance(project)
        val content = RunContentManager.getInstance(project)
        val selection = DebugRequest(run, run.nativeBinding?.worldId, run.build.identity, grant(target, "debug.attach"))
        val name = "Sarga ${target.target} · ${run.nativeBinding?.roleId ?: run.role} · process ${run.processId}"
        var debuggerTab: XDebugSessionTab? = null
        try {
            SargaDebugProcess.start(project, target, selection)
            val child =
                awaitChild(workspace) { _, args ->
                    "aurora.dreamiverse.sarga.ide.adapter.debugprotocol.DebugAdapterMain" in args
                }
            val session = awaitAttachedSession(name, debugger)
            val createdTab = CompletableDeferred<XDebugSessionTab>()
            withContext(Dispatchers.EDT) {
                session.runWhenTabReady { tab ->
                    if (tab != null) createdTab.complete(tab)
                }
            }
            debuggerTab = withTimeout(10_000) { createdTab.await() }
            assertTrue(withContext(Dispatchers.EDT) { session.debugProcess is SargaDebugProcess })
            if (detachBeforeExit) {
                withContext(Dispatchers.EDT) { session.stop() }
            } else {
                resumeAndObserveNativeOutput(session, nativeProcess)
            }
            withTimeout(25_000) {
                while (child.isAlive) delay(25)
            }
            assertTrue(withContext(Dispatchers.EDT) { debugger.debugSessions.none { it.sessionName == name } })
        } finally {
            withContext(NonCancellable + Dispatchers.EDT) {
                debugger.debugSessions.firstOrNull { it.sessionName == name }?.stop()
                debuggerTab?.let { tab ->
                    val removed =
                        tab.runContentDescriptor?.let {
                            content.removeRunContent(DefaultDebugExecutor.getDebugExecutorInstance(), it)
                        }
                    if (removed != true) Disposer.dispose(tab)
                }
            }
        }
    }

    private suspend fun resumeAndObserveNativeOutput(
        session: XDebugSessionImpl,
        nativeProcess: ProcessHandle,
    ) {
        val console = withContext(Dispatchers.EDT) { session.consoleView as ConsoleViewImpl }
        signal(nativeProcess, "-CONT")
        withTimeout(25_000) {
            while (true) {
                val output =
                    withContext(Dispatchers.EDT) {
                        console.flushDeferredText()
                        console.editor
                            ?.document
                            ?.text
                            .orEmpty()
                    }
                if ("translation" in output && ".py" in output) break
                delay(25)
            }
        }
    }

    private suspend fun awaitAttachedSession(
        name: String,
        debugger: XDebuggerManager,
    ): XDebugSessionImpl =
        withTimeout(20_000) {
            var attached: XDebugSessionImpl? = null
            while (attached == null) {
                attached =
                    withContext(Dispatchers.EDT) {
                        val session =
                            debugger.debugSessions.singleOrNull {
                                it.sessionName == name
                            } as? XDebugSessionImpl
                        checkNotNull(session) { "IntelliJ closed the attach session before SDK admission." }
                        session.takeIf { it.isPauseActionSupported() && it.hasSessionTab }
                    }
                if (attached == null) delay(25)
            }
            attached
        }

    private fun copyAuthoringInputs(
        source: Path,
        workspace: Path,
        sdk: Path,
    ): TargetRef {
        val files =
            listOf("sarga.build.json", "sarga.run.json", "sarga.project.json", "blender-package.local.properties")
        files.forEach { name -> Files.copy(source.resolve(name), workspace.resolve(name)) }
        source.resolve("src").toFile().copyRecursively(workspace.resolve("src").toFile())
        val manifest = Files.readAllBytes(workspace.resolve("sarga.project.json"))
        val digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(manifest))
        return TargetRef(
            WorkspaceRef("lotus-intellij", workspace.toUri(), 1),
            ":",
            "direct-ring",
            sdk.toString(),
            digest,
            SourceDialect.KOTLIN,
        )
    }

    private suspend fun awaitChild(
        workspace: Path,
        matches: (String, List<String>) -> Boolean,
    ): ProcessHandle =
        withTimeout(10_000) {
            var selected: ProcessHandle? = null
            while (selected == null) {
                selected =
                    ProcessHandle.current().descendants().use { descendants ->
                        descendants
                            .filter { child ->
                                val args =
                                    child
                                        .info()
                                        .arguments()
                                        .orElse(emptyArray())
                                        .toList()
                                val ownerArgs =
                                    child
                                        .parent()
                                        .map {
                                            it
                                                .info()
                                                .arguments()
                                                .orElse(
                                                    emptyArray(),
                                                ).toList()
                                        }.orElse(emptyList())
                                child.isAlive && (args + ownerArgs).any { workspace.toString() in it } &&
                                    matches(child.info().command().orElse(""), args)
                            }.toList()
                            .singleOrNull()
                    }
                if (selected == null) delay(25)
            }
            selected
        }

    private fun signal(
        process: ProcessHandle,
        name: String,
    ) {
        val command = ProcessBuilder("/bin/kill", name, process.pid().toString()).start()
        try {
            assertTrue(command.waitFor(5, TimeUnit.SECONDS))
            assertEquals(0, command.exitValue())
        } finally {
            if (command.isAlive) command.destroyForcibly()
        }
    }

    private fun grant(
        target: TargetRef,
        action: String,
    ) = ActionGrant(
        target.workspace,
        action,
        true,
        target.graphFingerprint,
        "Review LotusRing for IntelliJ debugger observation",
    )

    private fun <T> Operation<T>.completed(): T = checkNotNull(events().use { it.toList().last().terminal }).value()

    private fun <T> Result<T>.value(): T =
        when (this) {
            is Result.Success -> value
            is Result.Failure -> error(diagnostics.joinToString { "${it.code}: ${it.message}" })
        }
}
