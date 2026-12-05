package aurora.dreamiverse.sarga.ide.client.execution

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildRunRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugCommand
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.InspectionQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.LaunchRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunSession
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
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat
import java.util.concurrent.TimeUnit

@EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
@EnabledIfEnvironmentVariable(named = "SARGA_UNREAL_COURSE_PROJECT", matches = ".+")
@Timeout(COURSE_RUN_TIMEOUT_SECONDS)
class NativeExecutionClientIntegrationTest {
    @Test
    fun buildsAndRunsThenReopensTheExactCourseReceipt() =
        withCourse { client, request ->
            val first =
                withRun(client, client.buildAndRun(request.copy(debugGrant = null))) { role ->
                    val launch = checkNotNull(role.build.launch)
                    val native = checkNotNull(role.nativeBinding)
                    assertEquals(request.launch.variant, launch.variant)
                    assertEquals(request.launch.destinationId, role.destinationId)
                    assertEquals(request.launch.roles.single(), role.role)
                    assertEquals(request.launch.entry, role.entryId)
                    assertNotNull(role.sdkReview)
                    val inspection =
                        success(client.inspect(InspectionQuery(role, native.worldId, null, setOf("boundary"), null)))
                    assertEquals(role, inspection.run)
                    assertEquals("/Game/Course", inspection.world)
                    role
                }
            val replay = request.launch.copy(build = first.build, entry = first.entryId)
            withRun(client, client.runExisting(replay)) { role ->
                assertEquals(first.build, role.build)
                assertEquals(first.role, role.role)
                assertEquals(first.destinationId, role.destinationId)
                assertNotEquals(first.nativeRunId, role.nativeRunId)
            }
        }

    @Test
    fun attachesToTheManagedCourseRoleAndKeepsItRunningAfterDetach() =
        withCourse { client, request ->
            val admission = client.debugGame(request, request.launch.roles.single())
            val result = admission.events().use { success(checkNotNull(it.toList().last().terminal)) }
            val role = result.run
            try {
                val native = checkNotNull(role.nativeBinding)
                assertEquals(request.launch.roles.single(), role.role)
                assertEquals(request.launch.entry, role.entryId)
                assertEquals("/Game/Course", native.worldId)
                assertNotNull(role.sdkReview)
                success(client.detach(role))
                val inspection =
                    success(client.inspect(InspectionQuery(role, native.worldId, null, setOf("process"), null)))
                assertEquals(role, inspection.run)
            } finally {
                success(client.stop(role))
            }
        }

    @Test
    fun keepsTheHostedCourseRunAfterAnIndependentAttachment() =
        withCourse { client, request ->
            val grant = checkNotNull(request.debugGrant)
            val denied = client.buildAndRun(request.copy(debugGrant = grant.copy(trusted = false)))
            val rejection = denied.events().use { it.toList().last().terminal }
            check(rejection is Result.Failure)
            assertEquals("execution.unapproved", rejection.diagnostics.single().code)
            withRun(client, client.buildAndRun(request)) { role ->
                val world = checkNotNull(role.nativeBinding).worldId
                val attach = client.attach(DebugRequest(role, world, role.build.identity, grant))
                val snapshot = attach.events().use { success(checkNotNull(it.toList().last().terminal)) }
                assertEquals(role, snapshot.run)
                success(client.detach(role))
                val after = success(client.inspect(InspectionQuery(role, world, null, setOf("process"), null)))
                assertEquals(role, after.run)
            }
        }

    @Test
    fun restartsTheExactNativeCourseRoleWithFreshApproval() =
        withCourse { client, request ->
            val built = client.build(request.build).events().use { success(checkNotNull(it.toList().last().terminal)) }
            val standalone =
                request.launch.copy(
                    build = checkNotNull(built.primary),
                    destinationId = "desktop-standalone",
                )
            val running = client.runExisting(standalone)
            var original: RunRef? = null
            var replacement: Operation<RunSession>? = null
            var active: RunRef? = null
            try {
                val role = ready(running)
                original = role
                val unapproved = client.rerun(role, standalone.grant.copy(trusted = false))
                val rejection = unapproved.events().use { it.toList().last().terminal }
                check(rejection is Result.Failure)
                assertEquals("execution.unapproved", rejection.diagnostics.single().code)

                val restart = client.rerun(role, standalone.grant.copy(confirmation = "approved restart"))
                replacement = restart
                val restarted = ready(restart)
                active = restarted
                assertNotEquals(role.nativeRunId, restarted.nativeRunId)
                assertEquals(role.build, restarted.build)
                assertEquals(role.role, restarted.role)
                assertEquals(role.entryId, restarted.entryId)
                assertEquals(role.destinationId, restarted.destinationId)
            } finally {
                (active ?: original)?.let { success(client.stop(it)) }
                replacement?.cancel()
                running.cancel()
            }
        }

    @Test
    @EnabledIfEnvironmentVariable(named = "SARGA_UNREAL_PACKAGED_COURSE_PROJECT", matches = ".+")
    fun startsTheReviewedCourseAtItsNativeConfigurationStop() {
        withCourse { client, request ->
            val launch = request.launch.copy(debug = true)
            val grant = grant(launch.target, "debug.launch")
            val reviewed = request.copy(launch = launch, debugGrant = grant)
            val declined = client.debugGame(reviewed.copy(debugGrant = grant.copy(trusted = false)), "main")
            assertEquals("execution.unapproved", failureCode(terminal(declined)))
            val refusedRun = reviewed.copy(launch = launch.copy(grant = launch.grant.copy(trusted = false)))
            assertEquals("execution.unapproved", failureCode(terminal(client.debugGame(refusedRun, "main"))))
            val unavailable = client.debugGame(reviewed, "main")
            assertEquals("LIVE_DEBUG_UNAVAILABLE", failureCode(terminal(unavailable)))
        }

        withCourse("SARGA_UNREAL_PACKAGED_COURSE_PROJECT") { client, request ->
            val launch = request.launch.copy(destinationId = "desktop-packaged", debug = true)
            val reviewed = request.copy(launch = launch, debugGrant = grant(launch.target, "debug.launch"))
            val missing = client.debugGame(reviewed, "main")
            assertEquals("sdk.unsupported", failureCode(terminal(missing)))

            val build = checkNotNull(success(terminal(client.build(request.build))).primary)
            val retained = launch.copy(build = build)
            val changed = reviewed.copy(launch = retained.copy(variant = "different-configuration"))
            assertEquals("execution.build-selection", failureCode(terminal(client.debugGame(changed, "main"))))
            verifyConfigurationStop(client, reviewed.copy(launch = retained))
        }
    }

    private fun ready(operation: Operation<RunSession>): RunRef {
        val event =
            operation.events().use { stream ->
                stream.filter { it.terminal != null || it.snapshot?.readiness == "ready" }.findFirst().orElseThrow()
            }
        val session = event.terminal?.let(::success) ?: checkNotNull(event.snapshot)
        return session.roles.single()
    }

    private fun <T> withRun(
        client: ExecutionClient,
        operation: Operation<RunSession>,
        verify: (RunRef) -> T,
    ): T {
        try {
            val role = ready(operation)
            return try {
                verify(role)
            } finally {
                success(client.stop(role))
            }
        } finally {
            operation.cancel()
            operation.events().use { it.toList() }
        }
    }

    private fun withCourse(
        environment: String = "SARGA_UNREAL_COURSE_PROJECT",
        run: (ExecutionClient, BuildRunRequest) -> Unit,
    ) {
        val root = Path.of(checkNotNull(System.getenv(environment))).toRealPath()
        val sdk = checkNotNull(System.getenv("SARGA_SDK_EXECUTABLE"))
        val graph = MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(root.resolve("sarga.project.json")))
        val target =
            TargetRef(
                WorkspaceRef("course-launch", root.toUri(), 1),
                ":",
                "course",
                sdk,
                HexFormat.of().formatHex(graph),
                SourceDialect.KOTLIN,
            )
        SargaSdkAdapter().use { adapter ->
            GradleAdapter().use { gradle ->
                val artefacts = ArtefactService(success(adapter.bind(target)).artefacts)
                val build = BuildService(gradle, adapter)
                val runs = RunService(adapter)
                val launch = GameLaunchFlow(artefacts, build, runs)
                val debug = DebugAttachFlow(launch, DebuggerService(adapter))
                val client = ExecutionClient(build, runs, launch, debug, RuntimeInspectionService(adapter))
                run(client, courseRequest(client, target))
            }
        }
    }

    private fun courseRequest(
        client: ExecutionClient,
        target: TargetRef,
    ): BuildRunRequest {
        val action = success(client.buildCatalogue.actions(target)).single { it.id == "plan-archive" }
        val build =
            BuildRequest(
                target,
                action.variant,
                action.roles.single(),
                action.platform,
                action.architecture,
                action.profile,
                action.id,
                grant(target, action.id, action.selectionFingerprint),
                action,
            )
        val launch =
            LaunchRequest(
                target,
                null,
                "local-desktop",
                action.variant,
                ":course-play",
                null,
                emptyList(),
                listOf("main"),
                false,
                grant(target, "run"),
            )
        return BuildRunRequest(build, launch, grant(target, "debug.attach"))
    }

    private fun grant(
        target: TargetRef,
        action: String,
        pin: String = target.graphFingerprint,
    ): ActionGrant = ActionGrant(target.workspace, action, true, pin, "reviewed Unreal Course execution")
}

private const val COURSE_RUN_TIMEOUT_SECONDS = 300L

private fun verifyConfigurationStop(
    client: ExecutionClient,
    reviewed: BuildRunRequest,
) {
    val stopped = success(terminal(client.debugGame(reviewed, "main")))
    val run = stopped.run
    val process = ProcessHandle.of(run.processId.toLong()).orElseThrow()
    try {
        assertEquals("paused", stopped.mode)
        assertEquals(reviewed.launch.destinationId, run.destinationId)
        assertEquals(reviewed.launch.entry, run.entryId)
        assertNotNull(stopped.stoppedThreadId)
        assertTrue(process.isAlive)
        val configure = DebugCommand(run, "configuration-done", null, null, null, stopped.revision, stopped.sessionId)
        assertEquals("running", success(client.debug(configure)).mode)
        success(client.detach(run))
    } finally {
        try {
            success(client.stop(run))
            process.onExit().get(COURSE_STOP_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        } finally {
            if (process.isAlive) process.destroyForcibly()
        }
    }
}

private fun <T> terminal(operation: Operation<T>): Result<T> =
    checkNotNull(operation.events().use { it.toList().last().terminal })

private fun <T> success(result: Result<T>): T =
    when (result) {
        is Result.Success -> result.value
        is Result.Failure -> error(result.diagnostics.joinToString { "${it.code}: ${it.message}" })
    }

private fun failureCode(result: Result<*>): String = (result as Result.Failure).diagnostics.single().code

private const val COURSE_STOP_TIMEOUT_SECONDS = 30L
