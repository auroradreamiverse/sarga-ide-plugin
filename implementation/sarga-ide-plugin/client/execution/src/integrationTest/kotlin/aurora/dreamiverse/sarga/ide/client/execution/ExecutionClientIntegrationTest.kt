package aurora.dreamiverse.sarga.ide.client.execution

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildRunRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CaptureRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugCommand
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.InspectionQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.LaunchRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import aurora.dreamiverse.sarga.ide.integration.gradle.GradleAdapter
import aurora.dreamiverse.sarga.ide.integration.sarga.sdk.SargaSdkAdapter
import aurora.dreamiverse.sarga.ide.service.creative.artefacts.ArtefactService
import aurora.dreamiverse.sarga.ide.service.execution.build.BuildService
import aurora.dreamiverse.sarga.ide.service.execution.debugger.DebuggerService
import aurora.dreamiverse.sarga.ide.service.execution.run.RunService
import aurora.dreamiverse.sarga.ide.service.execution.runtime.inspection.RuntimeInspectionService
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

@EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
class ExecutionClientIntegrationTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun `forwards the exact SDK build and runtime process receipts and refuses a changed saved build`() = withClient { client, request ->
        val operation = client.buildAndRun(request)
        val firstPass = events(operation)
        val output = firstPass.single { it.stage == "build-output" }.outputs.single()
        val process = checkNotNull(firstPass.single { it.stage == "process-started" }.snapshot).roles.single()
        val failure = failed(checkNotNull(firstPass.last().terminal))
        assertEquals(output, process.build)
        assertEquals("local", process.destinationId)
        assertTrue(failure.message.contains("plan index", ignoreCase = true))
        assertTrue(firstPass.flatMap { it.outputs }.any { it.format == "log" && it.producer == process.id })
        assertTrue(firstPass.all { it.operationId == operation.id })
        assertEquals(firstPass.indices.map(Int::toLong), firstPass.map { it.sequence })
        assertEquals(firstPass, events(operation))

        assertEquals("execution.unapproved", failed(terminal(client.rerun(process, request.launch.grant.copy(trusted = false)))).code)
        val retry = events(client.rerun(process, request.launch.grant))
        val retried = checkNotNull(retry.single { it.stage == "process-started" }.snapshot).roles.single()
        assertEquals(output, retried.build)
        assertTrue(retried.id != process.id)
        assertEquals("run.inactive", failed(client.stop(process)).code)

        Files.writeString(Path.of(output.uri), "modified after build")
        val existing = events(client.runExisting(request.launch.copy(build = output)))
        assertEquals("artefact.modified", failed(checkNotNull(existing.last().terminal)).code)
        assertTrue(existing.none { it.stage == "process-started" })

        val query = InspectionQuery(process, null, null, setOf("camera"), null)
        assertEquals("sdk.unsupported", failed(client.inspect(query)).code)
        val capture = CaptureRequest(query, "screenshot", null, grant(request.build.target, "inspection.capture"))
        assertEquals("sdk.unsupported", failed(terminal(client.capture(capture))).code)
        assertEquals("sdk.unsupported", failed(client.openNative(
            process, "frame-debugger", grant(request.build.target, "inspection.open-native"),
        )).code)
        val debug = DebugRequest(process, null, output.identity, grant(request.build.target, "debug.attach"))
        assertEquals("sdk.unsupported", failed(terminal(client.attach(debug))).code)
        assertEquals("debug.not-attached", failed(client.debug(
            DebugCommand(process, "next", null, null, null, null, "unattached"),
        )).code)
        assertEquals("debug.not-attached", failed(client.detach(process)).code)
    }

    @Test
    fun `reviews the destination and debug capability before starting the build`() = withClient { client, request ->
        assertEquals(listOf("local"), success(client.destinations(request.build.target)).map { it.id })
        assertTrue(success(client.validate(request.build)).isEmpty())
        val missing = events(client.buildAndRun(request.copy(launch = request.launch.copy(destinationId = "android"))))
        assertEquals("sdk.unsupported", failed(checkNotNull(missing.last().terminal)).code)
        assertEquals("execution.debug-review-required", failed(terminal(client.debugGame(request, "client"))).code)
        val debug = request.copy(debugGrant = grant(request.build.target, "debug.attach"))
        assertEquals("sdk.unsupported", failed(terminal(client.debugGame(debug, "client") { error("An unsupported target must not reach review.") })).code)
        assertFalse(Files.exists(root.resolve("build/sarga/ide")))
    }

    @Test
    fun `returns native compile failure without starting a launch`() = withClient { client, request ->
        Files.writeString(root.resolve("src/main/sarga/example/Main.sarga"), "this violates Sarga syntax")
        val collected = events(client.buildAndRun(request))
        val failure = failed(checkNotNull(collected.last().terminal))
        assertEquals(OperationPhase.FAILED, collected.last().phase)
        assertTrue(failure.message.isNotBlank())
        assertTrue(collected.any { it.stage == "compile" })
        assertTrue(collected.none { it.stage == "process-started" })
        assertFalse(Files.exists(root.resolve("build/sarga/ide/runs")))
    }

    private fun withClient(run: (ExecutionClient, BuildRunRequest) -> Unit) {
        val target =
            TargetRef(
                WorkspaceRef("launch-review", root.toUri(), 1),
                ":",
                "main",
                System.getenv("SARGA_SDK_EXECUTABLE"),
                "reviewed-graph",
                SourceDialect.KOTLIN,
            )
        GradleAdapter().use { gradle ->
            SargaSdkAdapter().use { sdk ->
                writeModel()
                val build = BuildService(gradle, sdk)
                val runs = RunService(sdk)
                val launch = GameLaunchFlow(ArtefactService(success(sdk.bind(target)).artefacts), build, runs)
                val client =
                    ExecutionClient(
                        build,
                        runs,
                        launch,
                        DebugAttachFlow(launch, DebuggerService(sdk)),
                        RuntimeInspectionService(sdk),
                    )
                val buildRequest =
                    BuildRequest(target, "main", "model", "jvm", "any", null, "compile", grant(target, "compile"))
                val launchRequest =
                    LaunchRequest(
                        target,
                        null,
                        "local",
                        "main",
                        null,
                        null,
                        emptyList(),
                        listOf("client"),
                        false,
                        grant(target, "run"),
                    )
                run(client, BuildRunRequest(buildRequest, launchRequest))
            }
        }
    }

    private fun writeModel() {
        val source = root.resolve("src/main/sarga/example/Main.sarga")
        Files.createDirectories(source.parent)
        Files.writeString(
            source,
            """
            package example

            import aurora.dreamiverse.sarga.libraries.foundation.model.CreativeContext
            import aurora.dreamiverse.sarga.libraries.foundation.model.CreativeModel
            import aurora.dreamiverse.sarga.libraries.foundation.model.CreativeModelProvider

            class MainModel : CreativeModelProvider {
                override fun buildModel(context: CreativeContext): CreativeModel =
                    context.model("launch-review") {}
            }
            """.trimIndent(),
        )
        Files.writeString(
            root.resolve("sarga.project.json"),
            """{"projects":[{"directory":"","projectPath":":"}],"schemaVersion":1,"targets":[""" +
                """{"id":":main","kind":"MODEL","providerClass":"example.MainModel"}]}""",
        )
    }

    private fun grant(target: TargetRef, action: String) =
        ActionGrant(target.workspace, action, true, target.graphFingerprint, "approved")

    private fun <T> events(operation: Operation<T>) = operation.events().use { it.toList() }

    private fun <T> terminal(operation: Operation<T>) = checkNotNull(events(operation).last().terminal)

    private fun failed(result: Result<*>) = (result as Result.Failure).diagnostics.first()

    private fun <T> success(result: Result<T>): T = when (result) {
        is Result.Success -> result.value
        is Result.Failure -> error(result.diagnostics.joinToString { it.message })
    }
}
