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

    fun initializePublishedStarter(targetId: String = "main"): TargetRef =
        initialize().copy(target = targetId).also {
            Files.writeString(
                root.resolve("sarga.project.json"),
                """
                {
                  "schemaVersion": 1,
                  "projects": [{"projectPath": ":", "directory": ""}],
                  "targets": [{
                    "id": ":$targetId",
                    "kind": "MODEL",
                    "providerClass": "example.MainModel",
                    "sourceRoots": [{"id": "main", "sargaRoot": "src/main/sarga", "kotlinRoot": "src/main/kotlin"}]
                  }]
                }
                """.trimIndent(),
            )
        }

    fun sdkCommand(arguments: List<String>): String = run(root, listOf(sdk.toString()) + arguments)

    private fun run(
        directory: Path,
        arguments: List<String>,
    ): String {
        val transcript = Files.createTempFile(temporary, "sdk-fixture-", ".log")
        val errors = Files.createTempFile(temporary, "sdk-fixture-", ".err")
        val builder =
            ProcessBuilder(arguments)
                .directory(directory.toFile())
                .redirectOutput(transcript.toFile())
                .redirectError(errors.toFile())
        builder.environment()["SARGA_HOME"] = sdk.parent.parent.toString()
        val child = builder.start()
        if (!child.waitFor(COMMAND_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
            child.descendants().use { processes -> processes.forEach(ProcessHandle::destroyForcibly) }
            child.destroyForcibly()
            error("Preparing the SDK project timed out. ${Files.readString(transcript)}\n${Files.readString(errors)}")
        }
        val output = Files.readString(transcript)
        check(child.exitValue() == 0) { "$output\n${Files.readString(errors)}" }
        return output
    }

    private companion object {
        const val COMMAND_TIMEOUT_SECONDS = 120L
    }
}
