package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import java.io.File
import java.nio.file.Files
import java.nio.file.Path

/** Ties the selected executable and its advertised command surface to one workspace revision. */
class SdkBindings : AutoCloseable {
    private val sessions = mutableMapOf<Pair<WorkspaceRef, String>, SdkConnection>()

    val pinnedSdk: Map<Pair<WorkspaceRef, String>, String>
        @Synchronized get() = sessions.mapValues { (_, connection) -> connection.revision }

    /** Opens the SDK connection for a selected target's workspace. */
    fun open(target: TargetRef): Result<SdkConnection> = open(target.workspace, target.sdk)

    internal fun openInstalled(workspace: WorkspaceRef): Result<SdkConnection> =
        runCatching { executable("sarga") }.fold(
            onSuccess = { open(workspace, it.toString()) },
            onFailure = { sdkFailure("sdk.connection", it.message ?: "The installed Sarga SDK is unavailable.") },
        )

    @Synchronized
    internal fun open(
        workspace: WorkspaceRef,
        sdk: String,
    ): Result<SdkConnection> {
        val selection = workspace to sdk
        sessions[selection]?.let { return Result.success(it) }

        return try {
            val root = Path.of(workspace.root).toRealPath()
            val executable = executable(sdk)
            val version = request(executable, root, listOf("--version")).trim().lineSequence().singleOrNull()
            require(version != null && version.startsWith("Sarga ")) {
                "The selected executable did not identify itself as the Sarga SDK."
            }
            val help = request(executable, root, listOf("--help"))
            val commands = help.lineSequence().mapNotNull { line ->
                commandLine.matchEntire(line)?.groupValues?.get(1)
                    ?: longCommands.firstOrNull { line.startsWith("  $it ") }
            }.toSet()
            require("--version" in commands && "modules list" in commands) {
                "The Sarga SDK did not report its command catalogue."
            }
            val modules = installedModules(executable, root)
            val refresh = help.lineSequence().any { it.startsWith("--refresh ") }
            val connection =
                SdkConnection(executable, workspace, version.removePrefix("Sarga "), commands, modules, refresh)
            sessions[selection] = connection
            Result.success(connection)
        } catch (failure: Exception) {
            sdkFailure("sdk.connection", failure)
        }
    }

    @Synchronized
    internal fun find(target: TargetRef): SdkConnection? =
        sessions[target.workspace to target.sdk]

    @Synchronized
    fun release(workspace: WorkspaceRef) {
        sessions.entries.removeIf { (selection, session) ->
            val bound = selection.first
            val sameWorkspace = workspace.id == bound.id && Path.of(bound.root).startsWith(Path.of(workspace.root))
            if (sameWorkspace) session.close()
            sameWorkspace
        }
    }

    @Synchronized
    override fun close() {
        sessions.values.forEach(SdkConnection::close)
        sessions.clear()
    }

    internal fun installedGradleHome(): Path? =
        runCatching { executable("sarga") }.getOrNull()?.parent?.parent?.takeIf { home ->
            Files.isDirectory(home.resolve("build-support/maven"))
        }

    private fun executable(selection: String): Path {
        val candidate = Path.of(selection)
        val primary = if (candidate.isAbsolute) {
            if (Files.isDirectory(candidate)) {
                val locations = listOf("bin/sarga", "MacOS/Sarga", "Contents/MacOS/Sarga")
                locations.map(candidate::resolve).firstOrNull(::isExecutableFile)
                    ?: error("No Sarga executable exists in the selected SDK directory: $candidate")
            } else {
                candidate
            }
        } else {
            require(selection == "sarga") { "Select the installed Sarga executable or SDK directory." }
            val installation = System.getenv("SARGA_HOME")?.let { home ->
                listOf(Path.of(home, "bin/sarga"), Path.of(home, "MacOS/Sarga"))
            }.orEmpty()
            val local = Path.of(System.getProperty("user.home"), ".local", "bin", "sarga")
            val path = System.getenv("PATH").orEmpty().split(File.pathSeparator)
                .filter(String::isNotBlank).map { Path.of(it, "sarga") }
            (installation + path + listOf(local)).firstOrNull(::isExecutableFile)
                ?: error("Install the Sarga SDK or select its executable.")
        }
        check(isExecutableFile(primary)) { "Sarga SDK is not executable: $primary" }
        return primary.toRealPath()
    }

    private fun isExecutableFile(file: Path): Boolean = Files.isRegularFile(file) && Files.isExecutable(file)

    private fun installedModules(executable: Path, root: Path): Set<String> {
        val pageSize = SdkCataloguePage.PAGE_SIZE.toString()
        val prefix = listOf("modules", "list", "--format", "json", "--page-size", pageSize, "--page")

        fun readPage(page: Int): SdkCataloguePage {
            val output = request(executable, root, prefix + page.toString())
            return SdkCataloguePage.read(output, page, "Invalid page $page from the Sarga module catalogue.")
        }
        val first = readPage(1)
        val result = linkedSetOf<String>()
        for (page in 1..first.pageCount) {
            val response = if (page == 1) first else readPage(page)
            require(response.totalCount == first.totalCount) { "The Sarga module catalogue changed during discovery." }
            response.rows.forEach { module ->
                val id = module.path("id").textValue()
                require(!id.isNullOrBlank() && result.add(id)) { "Invalid or duplicate Sarga module ID: $id" }
            }
        }
        return result
    }

    private fun request(executable: Path, root: Path, arguments: List<String>): String {
        val reply = SdkConnection.query(executable, root, arguments)
        check(reply.exitCode == 0) {
            reply.errors.ifBlank { reply.output }.trim().ifEmpty {
                "The selected Sarga SDK executable exited with code ${reply.exitCode}: $executable"
            }
        }
        return reply.output
    }

    private val longCommands = listOf("compile --pipeline", "run pipeline search", "validate --pipeline")
    private val commandLine = Regex("^ {2}([\\S]+(?: [\\S]+)*?) {2,}.*$")
}
