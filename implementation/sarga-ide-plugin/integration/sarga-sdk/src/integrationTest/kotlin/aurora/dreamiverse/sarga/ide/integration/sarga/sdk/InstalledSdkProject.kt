package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

internal class InstalledSdkProject(
    private val temporary: Path,
) {
    val root: Path = temporary.resolve("gallery")
    private val sdk = Path.of(checkNotNull(System.getenv("SARGA_SDK_EXECUTABLE"))).toRealPath()

    fun initialize(): TargetRef {
        run(temporary, listOf(sdk.toString(), "init", root.toString()))
        val workspace = WorkspaceRef("gallery", root.toRealPath().toUri(), 1L)
        return TargetRef(workspace, ":", "main", sdk.toString(), "gallery-graph", SourceDialect.KOTLIN)
    }

    fun generateDocumentation() {
        val bin = Path.of(System.getProperty("java.home"), "bin")
        val java = listOf("java", "java.exe").map(bin::resolve).first(Files::isExecutable)
        run(
            root,
            listOf(
                java.toString(),
                "-classpath",
                "gradle/wrapper/gradle-wrapper.jar",
                "org.gradle.wrapper.GradleWrapperMain",
                "generateDocsMain",
                "--offline",
                "--console=plain",
            ),
        )
    }

    fun sdkCommand(arguments: List<String>): String = run(root, listOf(sdk.toString()) + arguments)

    private fun run(
        directory: Path,
        arguments: List<String>,
    ): String {
        val transcript = Files.createTempFile(temporary, "sdk-fixture-", ".log")
        val builder =
            ProcessBuilder(arguments)
                .directory(directory.toFile())
                .redirectErrorStream(true)
                .redirectOutput(transcript.toFile())
        builder.environment()["SARGA_HOME"] = sdk.parent.parent.toString()
        val child = builder.start()
        if (!child.waitFor(COMMAND_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
            child.descendants().use { processes -> processes.forEach(ProcessHandle::destroyForcibly) }
            child.destroyForcibly()
            error("Preparing the SDK project timed out. ${Files.readString(transcript)}")
        }
        val output = Files.readString(transcript)
        check(child.exitValue() == 0) { output }
        return output
    }

    private companion object {
        const val COMMAND_TIMEOUT_SECONDS = 120L
    }
}
