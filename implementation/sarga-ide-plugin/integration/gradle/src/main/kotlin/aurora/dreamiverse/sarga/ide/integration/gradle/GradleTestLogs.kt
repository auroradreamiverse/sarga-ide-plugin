package aurora.dreamiverse.sarga.ide.integration.gradle

import org.gradle.tooling.BuildLauncher
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.Path

/** Saves the native output of one target-test invocation in its build directory. */
internal class GradleTestLogs(private val root: Path, operationId: String) {
    private val directory = root.resolve("build/sarga/ide/test-runs/$operationId")
    private val stdout = directory.resolve("stdout.log")
    private val stderr = directory.resolve("stderr.log")
    val files: List<Path> get() = listOf(stdout, stderr)

    fun capture(launcher: BuildLauncher) {
        val existing = generateSequence(directory.parent) { it.parent }.first(Files::exists)
        require(existing.toRealPath().startsWith(root)) { "The test log directory must be inside the Gradle workspace." }
        Files.createDirectories(directory)
        Files.newOutputStream(stdout).use { output ->
            Files.newOutputStream(stderr).use { errors ->
                launcher.setStandardOutput(output).setStandardError(errors).run()
            }
        }
    }

    fun errorTail(): String = if (Files.notExists(stderr)) "" else Files.newByteChannel(stderr).use { input ->
        val size = input.size()
        val start = (size - MAX_DIAGNOSTIC_BYTES).coerceAtLeast(0)
        val buffer = ByteBuffer.allocate((size - start).toInt())
        input.position(start)
        while (buffer.hasRemaining()) {
            if (input.read(buffer) < 0) break
        }
        String(buffer.array(), 0, buffer.position(), Charsets.UTF_8)
    }

    private companion object {
        const val MAX_DIAGNOSTIC_BYTES = 65_536
    }
}
