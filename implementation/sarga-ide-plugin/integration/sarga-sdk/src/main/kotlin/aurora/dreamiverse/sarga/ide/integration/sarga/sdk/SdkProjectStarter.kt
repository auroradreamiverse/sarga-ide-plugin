package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Bytes
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StarterFile
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path

/** Uses the SDK initializer in a temporary directory and returns its authored files. */
internal object SdkProjectStarter {
    fun prepare(
        name: String,
        initialize: (Path, List<String>) -> SdkReply,
    ): Result<List<StarterFile>> =
        try {
            require(name.matches(Regex("[A-Za-z0-9][A-Za-z0-9_-]*"))) { "Invalid Sarga starter name." }
            val scratch = Files.createTempDirectory("sarga-ide-starter-")
            try {
                val root = scratch.resolve(name)
                val reply = initialize(scratch, listOf("init", root.toString(), "--timeout-seconds", "90"))
                when (reply.exitCode) {
                    0 -> {
                        Result.success(read(root))
                    }

                    else -> {
                        val message =
                            reply.errors.ifBlank { reply.output }.trim().ifEmpty {
                                "The Sarga SDK initializer exited with code ${reply.exitCode}."
                            }
                        sdkFailure("sdk.init", message)
                    }
                }
            } finally {
                Files.walk(scratch).use { paths ->
                    paths.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists)
                }
            }
        } catch (failure: Exception) {
            sdkFailure("sdk.init", failure.message ?: failure.javaClass.simpleName)
        }

    private fun read(root: Path): List<StarterFile> {
        require(Files.isDirectory(root, NOFOLLOW_LINKS)) { "The SDK initializer produced no project directory." }
        val transient = setOf(".gradle", ".sarga", "build", ".git")
        val files =
            Files.walk(root).use { paths ->
                paths
                    .filter { Files.isRegularFile(it, NOFOLLOW_LINKS) }
                    .filter { root.relativize(it).none { segment -> segment.toString() in transient } }
                    .sorted()
                    .map { file ->
                        val relative = root.relativize(file).joinToString("/")
                        StarterFile(
                            relative,
                            Bytes(Files.readAllBytes(file)),
                            relative == "gradlew" && Files.isExecutable(file),
                        )
                    }.toList()
            }
        require(files.isNotEmpty()) { "The SDK initializer produced no authored project files." }
        return files
    }
}
