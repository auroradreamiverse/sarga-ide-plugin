package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import com.fasterxml.jackson.databind.ObjectMapper
import java.io.File
import java.nio.file.Files
import java.nio.file.Path

/** Ties the selected executable and its advertised command surface to one workspace revision. */
class SdkBindings : AutoCloseable {
    private val json = ObjectMapper()
    private val sessions = mutableMapOf<Pair<WorkspaceRef, String>, SdkConnection>()

    val pinnedSdk: Map<Pair<WorkspaceRef, String>, String>
        @Synchronized get() = sessions.mapValues { (_, connection) -> connection.revision }

    @Synchronized
    fun open(target: TargetRef): Result<SdkConnection> {
        val selection = target.workspace to target.sdk
        sessions[selection]?.let { return Result.success(it) }

        return try {
            val root = Path.of(target.workspace.root).toRealPath()
            val executable = executable(target.sdk)
            val version = request(executable, root, listOf("--version")).trim()
            require(version.startsWith("Sarga ") && version.length > "Sarga ".length) {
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
            val connection = SdkConnection(executable, target.workspace, version.removePrefix("Sarga "), commands, modules)
            sessions[selection] = connection
            Result.success(connection)
        } catch (failure: Exception) {
            sdkFailure("sdk.connection", failure.message ?: failure.javaClass.simpleName)
        }
    }

    @Synchronized
    internal fun find(target: TargetRef): SdkConnection? =
        sessions[target.workspace to target.sdk]

    @Synchronized
    fun release(workspace: WorkspaceRef) {
        sessions.entries.removeIf { (selection, session) ->
            val bound = selection.first
            val sameWorkspace = workspace.id == bound.id && workspace.root == bound.root
            if (sameWorkspace) session.close()
            sameWorkspace
        }
    }

    @Synchronized
    override fun close() {
        sessions.values.forEach(SdkConnection::close)
        sessions.clear()
    }

    internal fun executable(selection: String): Path {
        val candidate = Path.of(selection)
        val primary = if (candidate.isAbsolute) {
            if (Files.isDirectory(candidate)) {
                listOf("bin/sarga", "MacOS/Sarga", "Contents/MacOS/Sarga").map(candidate::resolve).firstOrNull(Files::isExecutable)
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
            (installation + path + local).firstOrNull(Files::isExecutable)
                ?: error("Install the Sarga SDK or select its executable.")
        }
        check(Files.isRegularFile(primary) && Files.isExecutable(primary)) { "Sarga SDK is not executable: $primary" }
        return primary.toRealPath()
    }

    private fun installedModules(executable: Path, root: Path): Set<String> {
        val prefix = listOf("modules", "list", "--format", "json", "--page-size", "25", "--page")
        val first = json.readTree(request(executable, root, prefix + "1"))
        val pageCount = first.path("pageCount").intValue()
        require(first.path("rows").isArray && pageCount >= 0) { "Invalid Sarga module catalogue." }
        val result = linkedSetOf<String>()
        for (page in 1..maxOf(1, pageCount)) {
            val response = if (page == 1) first else json.readTree(request(executable, root, prefix + page.toString()))
            require(response.path("page").intValue() == page && response.path("rows").isArray) {
                "Invalid page $page from the Sarga module catalogue."
            }
            response.path("rows").forEach { module ->
                val id = module.path("id").asText()
                require(id.isNotBlank() && result.add(id)) { "Invalid or duplicate Sarga module ID: $id" }
            }
        }
        require(first.path("totalCount").intValue() == result.size) { "The Sarga module catalogue is incomplete." }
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

    private val longCommands = listOf("compile --pipeline", "run pipeline search")
    private val commandLine = Regex("^ {2}([\\S]+(?: [\\S]+)*?) {2,}.*$")
}
