package aurora.dreamiverse.sarga.ide.service.project.scaffolding

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.FileHash
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldPlan
import java.io.DataOutputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.util.HexFormat

internal class ScaffoldValidator {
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
        fun hash(path: Path): FileHash =
            FileHash(
                "sha256",
                hex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(path))),
            )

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

        internal fun settings(root: Path): Path {
            val candidates = listOf(root.resolve("settings.gradle.kts"), root.resolve("settings.gradle"))
            return candidates.singleOrNull { Files.isRegularFile(it, NOFOLLOW_LINKS) }
                ?: error("Select a project with an unambiguous Gradle settings file.")
        }

        private fun hex(bytes: ByteArray): String = HexFormat.of().formatHex(bytes)
    }
}

internal inline fun <T> scaffoldResult(code: String, run: () -> Result<T>): Result<T> = try {
    run()
} catch (failure: Exception) {
    Result.failure(listOf(Diagnostic(code, "error", failure.message ?: failure.javaClass.simpleName, null, null, null)))
}
