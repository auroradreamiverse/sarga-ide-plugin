package aurora.dreamiverse.sarga.ide.service.project.scaffolding

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.FileChange
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.FileHash
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Uri
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import java.io.DataOutputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.util.HexFormat

internal object ScaffoldValidator {
    fun modulePaths(
        root: Path,
        destination: Path,
        changes: List<FileChange>,
    ) {
        require(
            destination != root && destination.normalize() == destination && destination.startsWith(root) &&
                destination.parent.toRealPath() == destination.parent && Files.notExists(destination, NOFOLLOW_LINKS),
        ) {
            "The reviewed destination is no longer available."
        }
        val paths = changes.map { Path.of(it.path) }
        require(paths.distinct().size == paths.size && paths.any { it.startsWith(destination) && it != destination }) {
            "The preview contains duplicate paths or no destination files."
        }
        val settings = settings(root)
        for (change in changes) {
            val path = Path.of(change.path)
            require(path.normalize() == path) { "Invalid scaffold path: $path" }
            require(
                when {
                    path.startsWith(destination) && path != destination -> change.before == null
                    path == settings -> change.before != null
                    else -> path == root.resolve("sarga.project.json")
                },
            ) { "A file is outside the reviewed module registration: $path" }
        }
    }

    fun hash(path: Path): FileHash =
        FileHash(
            "sha256",
            hex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(path))),
        )

    fun fingerprint(
        workspace: WorkspaceRef,
        destination: Uri,
        changes: List<FileChange>,
    ): String {
        val digest = MessageDigest.getInstance("SHA-256")
        DataOutputStream(DigestOutputStream(OutputStream.nullOutputStream(), digest)).use { output ->
            output.writeUTF(workspace.id)
            output.writeUTF(workspace.root.toASCIIString())
            output.writeLong(workspace.revision)
            output.writeUTF(destination.toASCIIString())
            output.writeInt(changes.size)
            for (change in changes) {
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

internal inline fun <T> scaffoldResult(code: String, run: () -> Result<T>): Result<T> = try {
    run()
} catch (failure: Exception) {
    Result.failure(listOf(Diagnostic(code, "error", failure.message ?: failure.javaClass.simpleName, null, null, null)))
}
