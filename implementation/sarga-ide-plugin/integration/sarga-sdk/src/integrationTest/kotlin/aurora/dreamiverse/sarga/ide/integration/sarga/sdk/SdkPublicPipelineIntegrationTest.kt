package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

@EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
class SdkPublicPipelineIntegrationTest {
    @TempDir
    lateinit var root: Path

    @Test
    @Timeout(PUBLIC_PIPELINE_TIMEOUT_SECONDS)
    @EnabledIfEnvironmentVariable(named = "SARGA_PIPELINE_SCOPE_FIXTURE", matches = ".+")
    fun launchesThePublicLotusRingCommandFromADeclaredProjectWithoutAReviewedGraph() {
        val fixture = Path.of(checkNotNull(System.getenv("SARGA_PIPELINE_SCOPE_FIXTURE")))
        val project = root.resolve("Lotus Ring")
        check(fixture.resolve("kotlin").toFile().copyRecursively(project.toFile()))
        val yaml = project.resolve("src/main/pipelines/lotus-m1-ring.yaml")
        val invalid = Files.readString(yaml).replaceFirst("component: band", "component: [band")
        Files.writeString(yaml, invalid)
        val workspace = WorkspaceRef("lotus-ring", project.toRealPath().toUri(), 1)
        val sdk = checkNotNull(System.getenv("SARGA_SDK_EXECUTABLE"))
        val target = TargetRef(workspace, ":", "studio-library", sdk, "lotus-ring-review", SourceDialect.KOTLIN)

        SargaSdkAdapter().use { adapter ->
            val pipelines = courseValue(adapter.bind(target)).pipelines
            val entry = courseValue(pipelines.list(target, null)).items.single { it.id == ":lotus-m1-ring" }
            val source = checkNotNull(entry.ref)
            val request = PipelineRequest(target, source, null, emptyList(), null, grant(target, "pipeline.run"), entry)
            val first = pipelines.run(request)
            val second = pipelines.run(request)
            assertNotEquals(first.id, second.id)
            val logs =
                listOf(first, second).map { invocation ->
                    val events = invocation.events().use { it.toList() }
                    assertEquals(OperationPhase.FAILED, events.last().phase)
                    val launch = events.mapNotNull { it.snapshot?.launch }.distinct().single()
                    assertEquals(workspace.root, launch.workspaceRoot)
                    assertEquals(Path.of(sdk).toRealPath().toString(), launch.sdkHandle)
                    assertEquals(entry.id, launch.selector)
                    assertNull(launch.observation)
                    val failure = checkNotNull(events.last().terminal) as Result.Failure
                    assertEquals("sdk.command", failure.diagnostics.single().code)
                    val log = events.flatMap { it.outputs }.single()
                    val outcome = events.mapNotNull { it.snapshot?.outcome }.single()
                    assertEquals(1, outcome.exitCode)
                    assertEquals(log, outcome.log)
                    assertTrue(outcome.outputPaths.isEmpty())
                    assertEquals(invocation.id, log.producer)
                    assertEquals(log, failure.diagnostics.single().log)
                    val nativeOutput = Files.readString(Path.of(log.uri))
                    assertEquals(1, nativeOutput.lineSequence().count { "Pipeline :lotus-m1-ring  exit 1" in it })
                    assertTrue("while parsing a flow sequence" in nativeOutput)
                    log.uri
                }
            assertNotEquals(logs[0], logs[1])
            assertFalse(Files.exists(project.resolve("build/results/assets/lotus-ring.blend")))

            val reviewed = request.copy(stageId = "cup", grant = grant(target, "pipeline.stage"))
            val denied = sdkTerminal(pipelines.run(reviewed)) as Result.Failure
            assertEquals("pipeline.graph-required", denied.diagnostics.single().code)
        }
    }

    private fun grant(
        target: TargetRef,
        action: String,
    ) = ActionGrant(target.workspace, action, true, target.graphFingerprint, "approved")
}

private const val PUBLIC_PIPELINE_TIMEOUT_SECONDS = 60L
