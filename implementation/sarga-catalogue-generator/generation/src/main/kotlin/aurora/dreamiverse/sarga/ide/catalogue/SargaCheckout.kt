package aurora.dreamiverse.sarga.ide.catalogue

import java.nio.file.Files
import java.nio.file.Path

/** Gives catalogue generation access to tracked files from a pinned, read-only Sarga checkout. */
class SargaCheckout private constructor(
    val root: Path,
    val revision: String,
    private val sources: Set<Path>,
) {
    fun trackedPaths(): List<Path> = sources.toList()

    fun readSource(relativePath: Path): String {
        require(relativePath in sources) { "Source is outside the pinned Sarga file inventory: $relativePath" }
        val checkedOutFile = root.resolve(relativePath)
        val actual = checkedOutFile.toRealPath()
        require(actual.startsWith(root) && Files.isRegularFile(actual)) {
            "Sarga source is not a regular file in the checkout: $relativePath"
        }
        return Files.readString(actual)
    }

    companion object {
        private val fullRevision = Regex("[0-9a-f]{40}|[0-9a-f]{64}")
        private val productManifest = Path.of("gradle", "product-modules.json")

        fun open(path: Path, expectedRevision: String): SargaCheckout {
            require(fullRevision.matches(expectedRevision)) { "Supply the full Sarga Git revision." }
            require(Files.isDirectory(path)) { "Sarga checkout directory does not exist: $path" }
            val root = path.toRealPath()
            val identity = git(root, "rev-parse", "--show-prefix", "--verify", "HEAD")
            require(identity.status == 0) { "Cannot read the Sarga Git revision at $root: ${identity.output.trim()}" }
            val (prefix, actualRevision) = identity.output.trimEnd().split('\n', limit = 2)
            require(prefix.isEmpty()) { "Expected the Sarga checkout root: $root" }
            require(actualRevision == expectedRevision) {
                "Sarga checkout at $root is at $actualRevision, expected $expectedRevision."
            }

            val tree = git(root, "ls-tree", "-r", "-z", actualRevision)
            check(tree.status == 0) { "Cannot enumerate files at Sarga revision $actualRevision: ${tree.output.trim()}" }
            val files = tree.output.splitToSequence('\u0000')
                .filter { it.startsWith("100") }
                .map { Path.of(it.substringAfter('\t')) }
                .toSet()
            require(productManifest in files) { "Sarga checkout at $root is missing $productManifest." }

            val changes = git(root, "diff", "--quiet", "--no-ext-diff", "--no-textconv", "HEAD", "--")
            require(changes.status == 0) { "Tracked files in the Sarga checkout at $root must match $actualRevision." }
            return SargaCheckout(root, actualRevision, files)
        }

        private fun git(root: Path, vararg arguments: String): GitResult {
            val process = ProcessBuilder("git", "--no-optional-locks", "-C", root.toString(), *arguments)
                .redirectErrorStream(true)
                .start()
            val output = process.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            return GitResult(process.waitFor(), output)
        }

        private data class GitResult(val status: Int, val output: String)
    }
}
