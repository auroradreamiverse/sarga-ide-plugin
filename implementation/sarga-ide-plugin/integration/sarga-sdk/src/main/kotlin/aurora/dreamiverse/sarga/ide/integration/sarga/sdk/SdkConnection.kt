package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.FutureTask
import java.util.concurrent.atomic.AtomicBoolean

internal data class SdkReply(val exitCode: Int, val output: String, val errors: String)

class SdkConnection internal constructor(
    private val executable: Path,
    val workspace: WorkspaceRef,
    val revision: String,
    internal val commands: Set<String>,
    internal val installedModules: Set<String>,
) : AutoCloseable {
    val handle: String get() = executable.toString()
    private val active = ConcurrentHashMap.newKeySet<Process>()
    private val closed = AtomicBoolean()

    internal val documentation = SdkDocumentationBrowser(this)
    internal val artefacts = SdkArtefactProvider(workspace)
    internal val runs = SdkRunProvider(this)

    internal fun start(arguments: List<String>, stdout: Path? = null, stderr: Path? = null): Process {
        check(!closed.get()) { "The Sarga SDK workspace connection is closed." }
        val process = spawn(executable, Path.of(workspace.root), arguments, stdout, stderr)
        active.add(process)
        process.onExit().thenAccept { active.remove(it) }
        if (closed.get()) {
            terminate(process)
            error("The Sarga SDK workspace connection is closed.")
        }
        return process
    }

    internal fun execute(arguments: List<String>, onStart: (Process) -> Unit = {}): SdkReply {
        val process = start(arguments)
        try {
            onStart(process)
            return collect(process)
        } finally {
            terminate(process)
        }
    }

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            runs.close()
            active.forEach(::terminate)
        }
    }

    companion object {
        internal fun query(executable: Path, root: Path, arguments: List<String>): SdkReply {
            val process = spawn(executable, root, arguments)
            return try {
                collect(process)
            } finally {
                terminate(process)
            }
        }

        internal fun terminate(process: Process) {
            if (!process.isAlive) return
            process.descendants().use { descendants -> descendants.forEach { it.destroy() } }
            process.destroy()
        }

        private fun spawn(
            executable: Path,
            root: Path,
            arguments: List<String>,
            stdout: Path? = null,
            stderr: Path? = null,
        ): Process =
            ProcessBuilder(listOf(executable.toString()) + arguments)
                .directory(root.toFile())
                .redirectInput(ProcessBuilder.Redirect.PIPE)
                .apply {
                    stdout?.let { redirectOutput(it.toFile()) }
                    stderr?.let { redirectError(it.toFile()) }
                }
                .start()
                .also { it.outputStream.close() }

        private fun collect(process: Process): SdkReply {
            val output = FutureTask { process.inputStream.reader(Charsets.UTF_8).use { it.readText() } }
            val errors = FutureTask { process.errorStream.reader(Charsets.UTF_8).use { it.readText() } }
            Thread.startVirtualThread(output)
            Thread.startVirtualThread(errors)
            val exitCode = process.waitFor()
            return SdkReply(exitCode, output.get(), errors.get())
        }
    }
}
