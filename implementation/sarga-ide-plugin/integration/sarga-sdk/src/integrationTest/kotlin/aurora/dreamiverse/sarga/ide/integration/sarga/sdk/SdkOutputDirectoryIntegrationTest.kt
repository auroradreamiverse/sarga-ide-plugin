package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.LaunchRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkPipelineAccess
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat

@EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
@EnabledIfEnvironmentVariable(named = "SARGA_REFERENCE_CHECKOUT", matches = ".+")
class SdkOutputDirectoryIntegrationTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun refusesToWriteBuildRunAndPipelineOutputsThroughAnExternalBuildLink() {
        val project = InstalledSdkProject(root)
        val target = project.initialize()
        val external = Files.createDirectory(root.resolve("external"))
        val linkedBuild = Files.createSymbolicLink(project.root.resolve("build"), external)

        SargaSdkAdapter().use { adapter ->
            val providers = value(adapter.bind(target))
            val request = archiveLaunchRequest(project.root, target)
            val launch = value(adapter.resolve(request))
            val pipeline = registeredPreview(providers.pipelines, project.root, target)
            val build =
                BuildRequest(target, target.target, "model", "jvm", "any", null, "compile", grant(target, "compile"))

            assertOutputRejected(adapter.build(build))
            assertOutputRejected(adapter.launch(launch, request.grant))
            assertOutputRejected(providers.pipelines.run(pipeline))
            assertTrue(Files.isSymbolicLink(linkedBuild))
            assertEquals(0L, Files.list(external).use { it.count() })
        }
    }

    @Test
    fun reportsAnExistingFileThatBlocksTheSdkOutputDirectory() {
        val project = InstalledSdkProject(root)
        val target = project.initialize()
        val buildDirectory = Files.createDirectory(project.root.resolve("build"))
        val blocker = Files.writeString(buildDirectory.resolve("sarga"), "Retained project output")
        val build =
            BuildRequest(target, target.target, "model", "jvm", "any", null, "compile", grant(target, "compile"))

        SargaSdkAdapter().use { adapter ->
            val request = archiveLaunchRequest(project.root, target)
            val launch = value(adapter.resolve(request))
            val pipeline = value(adapter.bind(target)).pipelines
            val selected = registeredPreview(pipeline, project.root, target)
            val message = "The SDK output path is not a directory: ${blocker.toRealPath()}"

            assertOutputRejected(adapter.build(build), message)
            assertOutputRejected(adapter.launch(launch, request.grant), message)
            assertOutputRejected(pipeline.run(selected), message)
        }
        assertEquals("Retained project output", Files.readString(blocker))
    }

    private fun archiveLaunchRequest(
        project: Path,
        target: TargetRef,
    ): LaunchRequest {
        val jar = project.resolve("gradle/wrapper/gradle-wrapper.jar")
        val digest = MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(jar))
        val archive = ArtefactRef(jar.toUri(), "jar", HexFormat.of().formatHex(digest), target, null, null)
        return LaunchRequest(
            target,
            archive,
            "local",
            target.target,
            null,
            null,
            emptyList(),
            emptyList(),
            false,
            grant(target, "run"),
        )
    }

    private fun registeredPreview(
        pipelines: SdkPipelineAccess,
        project: Path,
        target: TargetRef,
    ): PipelineRequest {
        val reference = Path.of(checkNotNull(System.getenv("SARGA_REFERENCE_CHECKOUT")))
        Files.copy(reference.resolve("examples/blender/acting/pipelines/preview.yaml"), project.resolve("preview.yaml"))
        val id = ":acting-preview"
        Files.writeString(project.resolve("sarga.run.json"), """{"pipelines":[{"id":"$id","source":"preview.yaml"}]}""")
        val entry =
            value(
                pipelines.discover(PipelineQuery(target, id, null, grant(target, "pipeline.discover"))),
            ).items.single()
        return PipelineRequest(
            target,
            checkNotNull(entry.ref),
            null,
            emptyList(),
            null,
            grant(target, "pipeline.run"),
            entry,
        )
    }

    private fun assertOutputRejected(
        operation: Operation<*>,
        message: String = "The SDK output directory must be inside the workspace",
    ) {
        val events = operation.events().use { it.toList() }
        val last = events.last()
        assertEquals(OperationPhase.FAILED, last.phase)
        val diagnostic = (last.terminal as Result.Failure).diagnostics.single()
        assertEquals("sdk.operation", diagnostic.code)
        assertTrue(diagnostic.message.contains(message), diagnostic.message)
        assertTrue(events.all { it.outputs.isEmpty() && it.stage != "process-started" })
    }

    private fun grant(
        target: TargetRef,
        action: String,
    ) = ActionGrant(target.workspace, action, true, target.graphFingerprint, "approved")

    private fun <T> value(result: Result<T>): T =
        when (result) {
            is Result.Success -> result.value
            is Result.Failure -> error(result.diagnostics.joinToString { it.message })
        }
}
