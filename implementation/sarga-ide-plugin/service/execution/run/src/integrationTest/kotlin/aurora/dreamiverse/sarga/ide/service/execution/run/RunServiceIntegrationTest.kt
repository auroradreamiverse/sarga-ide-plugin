package aurora.dreamiverse.sarga.ide.service.execution.run

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.LaunchRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import aurora.dreamiverse.sarga.ide.integration.sarga.sdk.SargaSdkAdapter
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat

@EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
class RunServiceIntegrationTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun `selects a native destination before the build and blocks an unapproved or altered run`() {
        SargaSdkAdapter().use { sdk ->
            val service = RunService(sdk)
            val request = request()
            assertEquals(listOf("local"), success(service.destinations(request.target)).map { it.id })
            val plan = success(service.resolve(request))
            assertEquals("sdk.run-build-required", plan.prerequisites.single().code)
            assertEquals("run.build-required", failure(terminal(service.launch(plan, request.grant))))
            assertEquals("run.unapproved", failure(terminal(service.launch(plan, request.grant.copy(confirmation = "")))))
            assertEquals("sdk.unsupported", failure(service.resolve(request.copy(destinationId = "android"))))

            val file = Files.writeString(root.resolve("review.splan"), "authored bytes")
            val reviewed = request.copy(build = artefact(file, request.target))
            val selected = success(service.resolve(reviewed))
            Files.writeString(file, "changed after review")
            val events = service.launch(selected, reviewed.grant).events().use { it.toList() }
            assertEquals("sdk.stale-artefact", failure(checkNotNull(events.last().terminal)))
            assertTrue(events.none { it.stage == "process-started" })
        }
    }

    @Test
    fun `preserves the installed SDK child identity and full logs when the SDK rejects a corrupt plan`() {
        val request = request()
        val rejected = Files.writeString(root.resolve("truncated.splan"), "invalid compiled plan")
        val launch = request.copy(build = artefact(rejected, request.target))
        SargaSdkAdapter().use { sdk ->
            val service = RunService(sdk)
            val operation = service.launch(success(service.resolve(launch)), launch.grant)
            val events = operation.events().use { it.toList() }
            val started = checkNotNull(events.single { it.stage == "process-started" }.snapshot)
            val run = started.roles.single()
            assertEquals(operation.id, run.id)
            assertTrue(run.processId.toLong() > 0)
            assertEquals(2, started.liveLogs.size)
            val ended = events.single { it.stage == "process-exited" }
            assertEquals(2, ended.outputs.size)
            assertTrue(ended.outputs.all { it.producer == operation.id && Files.isRegularFile(Path.of(it.uri)) })
            val diagnostic = assertInstanceOf(Result.Failure::class.java, events.last().terminal).diagnostics.single()
            assertTrue(diagnostic.message.contains("compiled plan", ignoreCase = true))
            assertEquals(ended.outputs.last(), diagnostic.log)
            val rerun = success(service.resumeInputs(run))
            assertEquals(launch.build, rerun.build)
            assertFalse(rerun.grant.trusted)
            assertEquals("run.inactive", failure(service.stop(run)))
            assertEquals("run.unknown", failure(service.stop(run.copy(processId = "1"))))
            assertEquals("run.unknown", failure(service.resumeInputs(run.copy(processId = "1"))))
        }
    }

    @Test
    fun refusesIncompleteChoicesAndLaunchGrantsThatNoLongerMatchThePlan() {
        SargaSdkAdapter().use { sdk ->
            val service = RunService(sdk)
            val request = request()
            val file = Files.writeString(root.resolve("review.splan"), "retained plan")
            val build = artefact(file, request.target)
            val invalid =
                listOf(
                    request.copy(destinationId = ""),
                    request.copy(variant = ""),
                    request.copy(roles = listOf("")),
                    request.copy(roles = listOf("main", "main")),
                    request.copy(build = build.copy(target = request.target.copy(target = "preview"))),
                )
            for (selection in invalid) {
                assertEquals("run.selection", failure(service.resolve(selection)))
            }
            val selected = request.copy(build = build)
            val plan = success(service.resolve(selected))
            val grant = selected.grant
            val rejectedGrants =
                listOf(
                    grant.copy(trusted = false),
                    grant.copy(action = "build"),
                    grant.copy(confirmation = ""),
                    grant.copy(workspace = grant.workspace.copy(revision = grant.workspace.revision + 1)),
                    grant.copy(selectionFingerprint = ""),
                    grant.copy(selectionFingerprint = "old-graph"),
                )
            for (rejectedGrant in rejectedGrants) {
                val forgedPlan = plan.copy(request = selected.copy(grant = rejectedGrant))
                val rejected = service.launch(forgedPlan, rejectedGrant)
                assertEquals("run.unapproved", failure(terminal(rejected)))
                assertEquals(Result.Success(Unit), rejected.cancel())
            }
            val stale = plan.copy(request = selected.copy(destinationId = "unavailable"))
            assertEquals("sdk.run-review", failure(terminal(service.launch(stale, grant))))
            val changedPlan = plan.copy(destination = plan.destination.copy(id = "changed"))
            assertEquals("run.plan-mismatch", failure(terminal(service.launch(changedPlan, grant))))
        }
    }

    private fun request(): LaunchRequest {
        val workspace = WorkspaceRef("review", root.toUri(), 1)
        val target = TargetRef(workspace, ":", "main", System.getenv("SARGA_SDK_EXECUTABLE"), "graph", SourceDialect.KOTLIN)
        val grant = ActionGrant(workspace, "run", true, target.graphFingerprint, "approved")
        return LaunchRequest(target, null, "local", "main", null, null, emptyList(), emptyList(), false, grant)
    }

    private fun artefact(path: Path, target: TargetRef): ArtefactRef {
        val digest = MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(path))
        return ArtefactRef(path.toUri(), "splan", HexFormat.of().formatHex(digest), target, "build", null)
    }

    private fun <T> terminal(operation: Operation<T>): Result<T> =
        operation.events().use { checkNotNull(it.toList().last().terminal) }

    private fun <T> success(result: Result<T>): T = when (result) {
        is Result.Success -> result.value
        is Result.Failure -> error(result.diagnostics.joinToString { it.message })
    }

    private fun failure(result: Result<*>): String =
        assertInstanceOf(Result.Failure::class.java, result).diagnostics.single().code
}
