package aurora.dreamiverse.sarga.ide.catalogue

import java.nio.file.Files
import java.nio.file.Path

/** Identifies the verified read-only source tree supplied to catalogue generation. */
class SargaCheckout private constructor(
    val root: Path,
    val revision: String,
) {
    companion object {
        private val fullRevision = Regex("[0-9a-f]{40}|[0-9a-f]{64}")
        private const val productModules = "gradle/product-modules.json"

        fun open(path: Path, expectedRevision: String): SargaCheckout {
            require(fullRevision.matches(expectedRevision)) { "Supply the full Sarga Git revision." }
            require(Files.isDirectory(path)) { "Sarga checkout directory does not exist: $path" }
            val root = path.toRealPath()
            val identity = git(root, "rev-parse", "--show-toplevel", "--verify", "HEAD")
            require(identity.status == 0) { "Cannot read the Sarga Git revision at $root: ${identity.output}" }
            val (topLevel, actualRevision) = identity.output.trimEnd().split('\n', limit = 2)
            require(Path.of(topLevel).toRealPath() == root) { "Expected the Sarga checkout root: $root" }
            require(actualRevision == expectedRevision) {
                "Sarga checkout at $root is at $actualRevision, expected $expectedRevision."
            }
            require(Files.isRegularFile(root.resolve(productModules))) {
                "Sarga checkout at $root is missing $productModules."
            }
            val changes = git(root, "diff", "--quiet", "--no-ext-diff", "--no-textconv", "HEAD", "--")
            require(changes.status == 0) {
                "Sarga checkout at $root must match the pinned commit. ${changes.output}".trimEnd()
            }
            return SargaCheckout(root, actualRevision)
        }

        private fun git(root: Path, vararg arguments: String): GitResult {
            val process = ProcessBuilder("git", "--no-optional-locks", "-C", root.toString(), *arguments)
                .redirectErrorStream(true)
                .start()
            val output = process.inputStream.bufferedReader().use { it.readText() }
            return GitResult(process.waitFor(), output)
        }

        private data class GitResult(val status: Int, val output: String)
    }
}
