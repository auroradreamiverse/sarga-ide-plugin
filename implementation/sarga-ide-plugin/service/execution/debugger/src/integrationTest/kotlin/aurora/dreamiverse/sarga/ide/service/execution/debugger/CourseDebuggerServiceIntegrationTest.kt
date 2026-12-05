package aurora.dreamiverse.sarga.ide.service.execution.debugger

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugCommand
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugLaunchRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugSessionAdoption
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.LaunchRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import aurora.dreamiverse.sarga.ide.integration.sarga.sdk.SargaSdkAdapter
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat
import java.util.concurrent.TimeUnit

@EnabledOnOs(OS.MAC, architectures = ["aarch64"])
@EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
@EnabledIfEnvironmentVariable(named = "SARGA_UNREAL_PACKAGED_COURSE_PROJECT", matches = ".+")
@Timeout(COURSE_DEBUG_TIMEOUT_SECONDS)
class CourseDebuggerServiceIntegrationTest {
    @Test
    fun launchesTheReviewedCourseAtItsConfigurationStopAndAdoptsItInAnotherSession() {
        val target = target()
        SargaSdkAdapter().use { owner ->
            val debugger = DebuggerService(owner)
            val reviewed = review(owner, target)
            rejectsChangedLaunches(debugger, reviewed)
            val stopped = value(terminal(debugger.launch(reviewed)))
            val process = ProcessHandle.of(stopped.run.processId.toLong()).orElseThrow()
            try {
                assertTrue(process.isAlive)
                assertEquals("paused", stopped.mode)
                assertEquals(reviewed.launch.build, stopped.run.build)
                assertEquals(":course-play", stopped.run.entryId)
                assertEquals("desktop-packaged", stopped.run.destinationId)
                assertTrue(stopped.threads.any { it.id == stopped.stoppedThreadId })

                SargaSdkAdapter().use { observer ->
                    val adopted = DebuggerService(observer)
                    val request = DebugSessionAdoption(stopped, reviewed.grant)
                    rejectsChangedAdoptions(adopted, request)
                    val snapshot = value(terminal(adopted.adopt(request)))
                    assertEquals(stopped.run, snapshot.run)
                    assertEquals(stopped.sessionId, snapshot.sessionId)
                    assertEquals(stopped.stoppedThreadId, snapshot.stoppedThreadId)
                    assertEquals("debug.already-attached", failure(terminal(adopted.adopt(request))))
                    val configure =
                        DebugCommand(
                            snapshot.run,
                            "configuration-done",
                            null,
                            null,
                            null,
                            snapshot.revision,
                            snapshot.sessionId,
                        )
                    assertEquals("running", value(adopted.command(configure)).mode)
                    value(adopted.detach(snapshot.run))
                }

                assertTrue(process.isAlive)
            } finally {
                value(owner.stop(stopped.run))
                try {
                    process.onExit().get(COURSE_STOP_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                } finally {
                    if (process.isAlive) process.destroyForcibly()
                }
            }
        }
    }

    private fun rejectsChangedLaunches(
        debugger: DebuggerService,
        request: DebugLaunchRequest,
    ) {
        val launch = request.launch
        val grant = request.grant
        val changes =
            listOf(
                request.copy(launch = launch.copy(grant = launch.grant.copy(action = "debug.launch"))),
                request.copy(grant = grant.copy(trusted = false)),
                request.copy(grant = grant.copy(workspace = grant.workspace.copy(revision = 2))),
                request.copy(grant = grant.copy(action = "debug.attach")),
                request.copy(grant = grant.copy(confirmation = "")),
                request.copy(grant = grant.copy(selectionFingerprint = "previous-graph")),
                request.copy(launch = launch.copy(build = null)),
                request.copy(launch = launch.copy(destinationId = "")),
                request.copy(launch = launch.copy(debug = false)),
                request.copy(launch = launch.copy(roles = listOf("client", "dedicatedServer"))),
            )
        for (invalid in changes) {
            assertEquals("debug.unapproved", failure(terminal(debugger.launch(invalid))))
        }
    }

    private fun rejectsChangedAdoptions(
        debugger: DebuggerService,
        request: DebugSessionAdoption,
    ) {
        val snapshot = request.snapshot
        val grant = request.grant
        val changes =
            listOf(
                request.copy(grant = grant.copy(trusted = false)),
                request.copy(grant = grant.copy(workspace = grant.workspace.copy(revision = 2))),
                request.copy(grant = grant.copy(action = "debug.attach")),
                request.copy(grant = grant.copy(confirmation = "")),
                request.copy(grant = grant.copy(selectionFingerprint = "previous-graph")),
                request.copy(snapshot = snapshot.copy(mode = "running")),
                request.copy(snapshot = snapshot.copy(stoppedThreadId = null)),
            )
        for (invalid in changes) {
            assertEquals("debug.unapproved", failure(terminal(debugger.adopt(invalid))))
        }
    }

    private fun review(
        sdk: SargaSdkAdapter,
        target: TargetRef,
    ): DebugLaunchRequest {
        val action = value(sdk.actions(target)).single { it.id == "plan-archive" }
        val build =
            BuildRequest(
                target,
                action.variant,
                action.roles.single(),
                action.platform,
                action.architecture,
                action.profile,
                action.id,
                grant(target, action.id).copy(selectionFingerprint = action.selectionFingerprint),
                action,
            )
        val archive = checkNotNull(value(terminal(sdk.build(build))).primary)
        val launch =
            LaunchRequest(
                target,
                archive,
                "desktop-packaged",
                action.variant,
                ":course-play",
                null,
                emptyList(),
                listOf("main"),
                true,
                grant(target, "run"),
            )
        return DebugLaunchRequest(launch, grant(target, "debug.launch"))
    }

    private fun target(): TargetRef {
        val root = Path.of(checkNotNull(System.getenv("SARGA_UNREAL_PACKAGED_COURSE_PROJECT"))).toRealPath()
        val graph = MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(root.resolve("sarga.project.json")))
        return TargetRef(
            WorkspaceRef("course-debug", root.toUri(), 1),
            ":",
            "course",
            checkNotNull(System.getenv("SARGA_SDK_EXECUTABLE")),
            HexFormat.of().formatHex(graph),
            SourceDialect.KOTLIN,
        )
    }

    private fun grant(
        target: TargetRef,
        action: String,
    ): ActionGrant = ActionGrant(target.workspace, action, true, target.graphFingerprint, "approved")

    private fun <T> terminal(operation: Operation<T>): Result<T> =
        checkNotNull(operation.events().use { it.toList().last().terminal })

    private fun <T> value(result: Result<T>): T =
        when (result) {
            is Result.Success -> result.value
            is Result.Failure -> error(result.diagnostics.joinToString { it.message })
        }

    private fun failure(result: Result<*>): String =
        assertInstanceOf(Result.Failure::class.java, result).diagnostics.single().code
}

private const val COURSE_DEBUG_TIMEOUT_SECONDS = 180L
private const val COURSE_STOP_TIMEOUT_SECONDS = 30L
