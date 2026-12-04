package aurora.dreamiverse.sarga.ide.service.project.scaffolding

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.FileHash
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.GradleAccess
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldPlan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import java.io.DataOutputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.util.HexFormat

internal class ScaffoldValidator(private val gradle: GradleAccess) {
    fun nativeRequest(request: ScaffoldRequest) {
        val starter = checkNotNull(request.selectedStarter)
        require(name.matches(request.name)) { "Use letters, digits, hyphens or underscores for the new directory name." }
        val targets = request.gameSelection?.targets?.map { it.targetId } ?: starter.targetIds
        require(
            request.modules.isEmpty() && request.capabilities.isEmpty() &&
                (request.targets.isEmpty() || request.targets.toSet() == targets.toSet()),
        ) { "Select only the targets and options offered by the SDK starter." }
        when (request.kind) {
            "project" -> {
                require(request.parentModule == null && starter.wrapperMode == "verified") {
                    "Choose the verified wrapper offered for the new project."
                }
            }

            "module", "submodule" -> {
                val parent = if (request.kind == "module") ":" else request.parentModule
                require(parent in starter.parentModuleIds && starter.wrapperMode == "preserve") {
                    "Choose an offered parent module and preserve the project's wrapper."
                }
                require(dialect(Path.of(request.workspace.root).toRealPath()) == request.dialect) {
                    "The module must inherit the project's Sarga dialect."
                }
            }

            else -> {
                error("Unknown scaffold kind: ${request.kind}")
            }
        }
    }

    fun request(request: ScaffoldRequest): ScaffoldLayout {
        require(request.gameSelection == null) { "Select an advertised SDK starter for a game project." }
        require(name.matches(request.name)) {
            "Use letters, digits, hyphens or underscores for the new directory name."
        }
        val root = Path.of(request.workspace.root).toRealPath()
        val parent = Path.of(request.parent).toRealPath()
        require(parent.startsWith(root) && Files.isDirectory(parent)) { "Select a parent inside the workspace." }
        val destination = parent.resolve(request.name)
        require(Files.notExists(destination, NOFOLLOW_LINKS)) { "The destination already exists: $destination" }

        val module = when (request.kind) {
            "project" -> ""
            "module" -> {
                require(parent == root && request.parentModule == null) { "Select the root project for a new module." }
                ":${request.name}"
            }
            "submodule" -> {
                val selected = request.parentModule
                require(parent != root && selected != null && modulePath.matches(selected)) {
                    "Select a Gradle module as the parent of the submodule."
                }
                "$selected:${request.name}"
            }

            else -> {
                error("Unknown scaffold kind: ${request.kind}")
            }
        }

        val sample = request.starter == "default"
        require(sample || request.starter == null || request.starter == "empty") {
            "The installed Sarga SDK exposes the default workflow and an empty starter."
        }
        require(request.capabilities.isEmpty()) {
            "The installed Sarga initializer cannot configure these workload capabilities: ${request.capabilities.sorted().joinToString()}."
        }
        require(request.targets.isEmpty() || (sample && request.targets.toSet() == setOf("main", "smoke"))) {
            "The selected starter cannot generate targets ${request.targets.joinToString()}."
        }
        require(!sample || request.dialect == SourceDialect.KOTLIN) {
            "The installed Sarga initializer supplies a Kotlin starter. Select an empty Java project."
        }
        require(request.modules.all { modulePath.matches(":$it") } && request.modules.distinct().size == request.modules.size) {
            "Each initial module must have a unique Gradle path with simple module names."
        }
        val settings = if (module.isEmpty()) null else {
            val dialect = dialect(root)
            require(request.dialect == dialect) { "The module must inherit the project's ${dialect.id} dialect." }
            settings(root)
        }
        return ScaffoldLayout(root, destination, module, settings, sample)
    }

    private fun dialect(root: Path): SourceDialect =
        when (val configured = gradle.dialect(root.toUri())) {
            is Result.Success -> configured.value
            is Result.Failure -> error(configured.diagnostics.joinToString { it.message })
        }

    fun unchanged(plan: ScaffoldPlan) {
        require(plan.fingerprint == fingerprint(plan)) { "The scaffold preview has changed. Preview the changes again." }
        val root = Path.of(plan.workspace.root).toRealPath()
        val destination = Path.of(plan.destination)
        require(destination != root && destination.normalize() == destination && destination.startsWith(root) &&
            destination.parent.toRealPath() == destination.parent && Files.notExists(destination, NOFOLLOW_LINKS)) {
            "The reviewed destination is no longer available."
        }
        val paths = plan.changes.map { Path.of(it.path) }
        require(paths.distinct().size == paths.size && paths.any { it.startsWith(destination) && it != destination }) {
            "The preview contains duplicate paths or no destination files."
        }
        for (change in plan.changes) {
            val path = Path.of(change.path)
            require(path.normalize() == path) { "Invalid scaffold path: $path" }
            if (path.startsWith(destination) && path != destination) {
                require(change.before == null && Files.notExists(path, NOFOLLOW_LINKS)) { "Destination file already exists: $path" }
            } else {
                require(path == settings(root) && change.before != null && hash(path) == change.before) {
                    "An existing file changed after preview: $path"
                }
            }
        }
        require(paths.count { !it.startsWith(destination) } <= 1) { "Only the project settings can be edited." }
    }

    companion object {
        private val name = Regex("[A-Za-z0-9][A-Za-z0-9_-]*")
        private val modulePath = Regex("(?::[A-Za-z0-9][A-Za-z0-9_-]*)+")

        fun hash(path: Path): FileHash = FileHash("sha256", hex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(path))))

        fun fingerprint(plan: ScaffoldPlan): String {
            val digest = MessageDigest.getInstance("SHA-256")
            DataOutputStream(DigestOutputStream(OutputStream.nullOutputStream(), digest)).use { output ->
                output.writeUTF(plan.workspace.id)
                output.writeUTF(plan.workspace.root.toASCIIString())
                output.writeLong(plan.workspace.revision)
                output.writeUTF(plan.destination.toASCIIString())
                output.writeInt(plan.changes.size)
                for (change in plan.changes) {
                    output.writeUTF(change.path.toASCIIString())
                    output.writeUTF(change.before?.algorithm.orEmpty())
                    output.writeUTF(change.before?.digest.orEmpty())
                    output.writeBoolean(change.executable)
                    val content = change.after.toByteArray()
                    output.writeInt(content.size)
                    output.write(content)
                }
            }
            return hex(digest.digest())
        }

        private fun settings(root: Path): Path {
            val candidates = listOf(root.resolve("settings.gradle.kts"), root.resolve("settings.gradle"))
            return candidates.singleOrNull { Files.isRegularFile(it, NOFOLLOW_LINKS) }
                ?: error("Select a project with an unambiguous Gradle settings file.")
        }

        private fun hex(bytes: ByteArray): String = HexFormat.of().formatHex(bytes)
    }
}

internal data class ScaffoldLayout(
    val root: Path,
    val destination: Path,
    val module: String,
    val settings: Path?,
    val sample: Boolean,
)

internal inline fun <T> scaffoldResult(code: String, run: () -> Result<T>): Result<T> = try {
    run()
} catch (failure: Exception) {
    Result.failure(listOf(Diagnostic(code, "error", failure.message ?: failure.javaClass.simpleName, null, null, null)))
}
