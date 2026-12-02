import org.gradle.api.DefaultTask
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import java.io.File
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.HexFormat

/** Records the exact owned bytecode and the expected test suites independently of their execution data. */
abstract class CoverageInputs : DefaultTask() {
    @get:Input
    abstract val moduleDirectory: Property<String>

    @get:Input
    abstract val unitExpected: Property<Boolean>

    @get:Input
    abstract val integrationExpected: Property<Boolean>

    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val classes: ConfigurableFileCollection

    @get:OutputFile
    abstract val manifest: RegularFileProperty

    @TaskAction
    fun write() {
        val records = classes.files.asSequence().filter(File::isDirectory).flatMap { root ->
            root.walkTopDown().filter { it.isFile && it.extension == "class" }.map { file ->
                "${file.relativeTo(root).invariantSeparatorsPath}\t${sha256(file)}"
            }
        }.sorted().toList()
        val destination = manifest.get().asFile
        destination.parentFile.mkdirs()
        destination.writeText((listOf(
            "module\t${moduleDirectory.get()}",
            "test\t${unitExpected.get()}",
            "integrationTest\t${integrationExpected.get()}",
        ) + records).joinToString("\n", postfix = "\n"))
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        DigestInputStream(file.inputStream().buffered(), digest).use { it.transferTo(java.io.OutputStream.nullOutputStream()) }
        return HexFormat.of().formatHex(digest.digest())
    }
}
