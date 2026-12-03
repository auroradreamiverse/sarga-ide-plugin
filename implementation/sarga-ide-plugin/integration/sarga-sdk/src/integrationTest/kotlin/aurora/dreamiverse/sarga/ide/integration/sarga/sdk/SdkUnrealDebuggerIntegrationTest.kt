package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.LaunchRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import java.nio.file.Path

/** Uses a writable Course fixture with its authored launch and generated standalone project. */
@EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
@EnabledIfEnvironmentVariable(named = "SARGA_UNREAL_COURSE_PROJECT", matches = ".+")
@EnabledOnOs(OS.MAC, architectures = ["aarch64"])
@Timeout(COURSE_DEBUG_TIMEOUT)
class SdkUnrealDebuggerIntegrationTest {
    @Test
    fun attachesFromAnotherConnectionToTheExactCourseProcessAndDetachesWithoutStoppingIt() {
        val root = Path.of(checkNotNull(System.getenv("SARGA_UNREAL_COURSE_PROJECT"))).toRealPath()
        val target =
            TargetRef(
                WorkspaceRef("course-debug", root.toUri(), 1),
                ":",
                "course",
                checkNotNull(System.getenv("SARGA_SDK_EXECUTABLE")),
                sdkFixtureDigest(root.resolve("sarga.project.json")),
                SourceDialect.KOTLIN,
            )
        SargaSdkAdapter().use { runner ->
            SargaSdkAdapter().use { debugger ->
                value(debugger.bind(target))
                val request = courseLaunch(runner, target)
                val run = runner.launch(value(runner.resolve(request)), request.grant)
                try {
                    run.events().use { stream ->
                        val ref =
                            stream
                                .map { it.snapshot }
                                .filter { it?.readiness == "ready" }
                                .findFirst()
                                .orElseThrow()!!
                                .roles
                                .single()
                        val native = checkNotNull(ref.nativeBinding)
                        assertEquals("main", ref.role)
                        assertEquals("local-desktop", ref.destinationId)
                        assertEquals("game", native.roleId)
                        assertEquals("desktop-standalone", native.destinationId)
                        assertEquals("/Game/Course", native.worldId)
                        assertNotEquals(ref.sdkReview?.buildFingerprint, native.buildFingerprint)

                        val attach = DebugRequest(ref, null, ref.build.identity, grant(target, "debug.attach"))
                        val wrongWorld = terminal(debugger.attach(attach.copy(world = "/Game/Other")))
                        assertInstanceOf(Result.Failure::class.java, wrongWorld)
                        val otherRole = ref.copy(nativeBinding = native.copy(roleId = "server"))
                        val wrongRole =
                            assertInstanceOf(
                                Result.Failure::class.java,
                                terminal(debugger.attach(attach.copy(run = otherRole))),
                            )
                        assertTrue(wrongRole.diagnostics.any { it.code == "DEBUG_BINDING_STALE" })

                        val attached = value(terminal(debugger.attach(attach)))
                        assertEquals(ref, attached.run)
                        assertEquals("/Game/Course", attached.world)
                        value(debugger.detach(ref))
                        assertTrue(ProcessHandle.of(ref.processId.toLong()).orElseThrow().isAlive)
                        value(runner.stop(ref))
                    }
                } finally {
                    run.cancel()
                    terminal(run)
                }
            }
        }
    }

    private fun courseLaunch(
        sdk: SargaSdkAdapter,
        target: TargetRef,
    ): LaunchRequest {
        val build =
            BuildRequest(
                target,
                "jvm",
                "main",
                "macos",
                "aarch64",
                "local-jvm",
                "plan-archive",
                grant(target, "plan-archive"),
            )
        val archive = checkNotNull(value(terminal(sdk.build(build))).primary)
        val launch = checkNotNull(archive.launch)
        return LaunchRequest(
            target,
            archive,
            "local-desktop",
            launch.variant,
            launch.entries.single(),
            null,
            emptyList(),
            launch.roles,
            false,
            grant(target, "run"),
        )
    }

    private fun grant(
        target: TargetRef,
        action: String,
    ): ActionGrant = ActionGrant(target.workspace, action, true, target.graphFingerprint, "approved")

    private fun <T> terminal(operation: Operation<T>): Result<T> =
        checkNotNull(operation.events().use { it.toList().last() }.terminal)

    private fun <T> value(result: Result<T>): T =
        when (result) {
            is Result.Success -> result.value
            is Result.Failure -> error(result.diagnostics.joinToString { it.message })
        }
}

private const val COURSE_DEBUG_TIMEOUT = 180L
