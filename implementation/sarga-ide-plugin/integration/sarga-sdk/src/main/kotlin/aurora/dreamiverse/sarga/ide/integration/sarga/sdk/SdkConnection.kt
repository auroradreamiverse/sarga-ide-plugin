package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import com.fasterxml.jackson.databind.JsonNode
import java.io.IOException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

internal data class SdkReply(
    val exitCode: Int,
    val output: String,
    val errors: String,
)

class SdkConnection internal constructor(
    private val executable: Path,
    val workspace: WorkspaceRef,
    val revision: String,
    internal val commands: Set<String>,
    internal val installedModules: Set<String>,
    internal val advertisesRefresh: Boolean = false,
) : AutoCloseable {
    val handle: String get() = executable.toString()
    private val active = ConcurrentHashMap.newKeySet<Process>()
    private val ideSessions = mutableMapOf<Path, SdkIdeSession>()
    private var closed = false

    internal val artefacts = SdkArtefactProvider(this)
    internal val nativeRuns = SdkNativeRuns(this)
    internal val runs = SdkRunProvider(this)
    internal val debugger = SdkNativeDebugger(this)
    internal val ide: SdkIdeSession get() = ideAt(Path.of(workspace.root).toRealPath())

    @Synchronized
    internal fun ideAt(root: Path): SdkIdeSession {
        requireOpen()
        return ideSessions.getOrPut(root) { SdkIdeSession(this, root) }
    }

    @Synchronized
    internal fun producerAt(
        root: Path,
        producer: SdkReceiptProducerSettings,
    ): SdkIdeSession {
        requireOpen()
        val sessions = producerSessions.getOrPut(root) { mutableMapOf() }
        return sessions.getOrPut(producer) { SdkIdeSession(this, root, producer) }
    }

    private val producerSessions = mutableMapOf<Path, MutableMap<SdkReceiptProducerSettings, SdkIdeSession>>()

    internal fun editorRequest(
        target: TargetRef,
        operation: String,
        payload: Map<String, Any>,
    ): Result<JsonNode> =
        editorScope(target) { session, selected ->
            session.editor(selected, operation) { it.query(operation, payload) }
        }

    internal fun <T> editorScope(
        target: TargetRef,
        request: (SdkIdeSession, TargetRef) -> Result<T>,
    ): Result<T> {
        if (target.workspace != workspace) {
            return sdkFailure("sdk.workspace", "Select the active IDE workspace revision.")
        }
        return try {
            val scope = SdkBuildScope.resolve(target)
            request(ideAt(scope.root), scope.target)
        } catch (failure: IllegalArgumentException) {
            sdkFailure("sdk.editor-scope", failure)
        } catch (failure: IOException) {
            sdkFailure("sdk.editor-scope", failure)
        }
    }

    @Synchronized
    internal fun outputDirectory(relative: String): Path {
        requireOpen()
        val root = Path.of(workspace.root).toRealPath()
        var directory = root
        for (segment in Path.of(relative)) {
            val child = directory.resolve(segment)
            try {
                Files.createDirectory(child)
            } catch (_: FileAlreadyExistsException) {
                // Another operation may have created this directory.
            }
            directory = child.toRealPath()
            require(directory.startsWith(root)) {
                "The SDK output directory must be inside the workspace: $child"
            }
            require(Files.isDirectory(directory)) { "The SDK output path is not a directory: $child" }
        }
        return directory
    }

    @Synchronized
    internal fun start(
        arguments: List<String>,
        stdout: Path? = null,
        stderr: Path? = null,
        directory: Path = Path.of(workspace.root),
        expectsInput: Boolean = false,
    ): Process {
        requireOpen()
        val process = spawn(executable, directory, arguments, stdout, stderr, expectsInput)
        active.add(process)
        process.onExit().thenAccept { active.remove(it) }
        return process
    }

    internal fun execute(
        arguments: List<String>,
        directory: Path = Path.of(workspace.root),
        onErrorLine: ((String) -> Unit)? = null,
        onStart: (Process) -> Unit = {},
    ): SdkReply {
        val process = start(arguments, directory = directory)
        try {
            onStart(process)
            return collect(process, onErrorLine)
        } finally {
            terminate(process)
        }
    }

    internal fun request(
        arguments: List<String>,
        input: ByteArray,
        onStart: (Process) -> Unit = {},
        onRecord: ((String) -> Unit)? = null,
    ): SdkReply {
        val process = start(arguments, expectsInput = true)
        return try {
            onStart(process)
            process.outputStream.use { it.write(input) }
            if (onRecord == null) collect(process) else collectRecords(process, onRecord)
        } finally {
            terminate(process)
        }
    }

    private fun requireOpen() {
        check(!closed) { "The Sarga SDK workspace connection is closed." }
    }

    @Synchronized
    override fun close() {
        if (!closed) {
            closed = true
            runs.close()
            debugger.clear()
            active.forEach(::terminate)
        }
    }

    companion object {
        internal fun query(
            executable: Path,
            root: Path,
            arguments: List<String>,
        ): SdkReply {
            val process = spawn(executable, root, arguments)
            return try {
                collect(process)
            } finally {
                terminate(process)
            }
        }

        internal fun terminate(process: Process) {
            if (!process.isAlive) return
            val owned = process.descendants().use { it.toList() } + listOf(process.toHandle())
            val exited = CompletableFuture.allOf(*owned.map(ProcessHandle::onExit).toTypedArray())
            owned.forEach { it.destroy() }
            if (!awaitExit(exited)) {
                owned.filter(ProcessHandle::isAlive).forEach { it.destroyForcibly() }
                awaitExit(exited)
            }
        }

        private fun awaitExit(exited: CompletableFuture<Void>): Boolean =
            try {
                exited.get(EXIT_GRACE_MILLIS, TimeUnit.MILLISECONDS)
                true
            } catch (_: TimeoutException) {
                false
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                false
            }

        private const val EXIT_GRACE_MILLIS = 750L

        private fun spawn(
            executable: Path,
            root: Path,
            arguments: List<String>,
            stdout: Path? = null,
            stderr: Path? = null,
            expectsInput: Boolean = false,
        ): Process =
            ProcessBuilder(listOf(executable.toString()) + arguments)
                .directory(root.toFile())
                .redirectInput(ProcessBuilder.Redirect.PIPE)
                .apply {
                    stdout?.let { redirectOutput(it.toFile()) }
                    stderr?.let { redirectError(it.toFile()) }
                }.start()
                .also { if (!expectsInput) it.outputStream.close() }

        private fun collect(
            process: Process,
            onErrorLine: ((String) -> Unit)? = null,
        ): SdkReply {
            val output = FutureTask { process.inputStream.reader(Charsets.UTF_8).use { it.readText() } }
            Thread.startVirtualThread(output)
            val errors = readErrors(process, onErrorLine)
            val exitCode = process.waitFor()
            return SdkReply(exitCode, output.get(), errors.get())
        }

        private fun collectRecords(
            process: Process,
            onRecord: (String) -> Unit,
        ): SdkReply {
            val errors = readErrors(process)
            process.inputStream.bufferedReader(Charsets.UTF_8).forEachLine(onRecord)
            return SdkReply(process.waitFor(), "", errors.get())
        }

        private fun readErrors(
            process: Process,
            onLine: ((String) -> Unit)? = null,
        ): FutureTask<String> =
            FutureTask {
                process.errorStream.bufferedReader(Charsets.UTF_8).use { reader ->
                    if (onLine == null) {
                        reader.readText()
                    } else {
                        buildString {
                            reader.forEachLine {
                                appendLine(it)
                                onLine(it)
                            }
                        }
                    }
                }
            }.also { Thread.startVirtualThread(it) }
    }
}
