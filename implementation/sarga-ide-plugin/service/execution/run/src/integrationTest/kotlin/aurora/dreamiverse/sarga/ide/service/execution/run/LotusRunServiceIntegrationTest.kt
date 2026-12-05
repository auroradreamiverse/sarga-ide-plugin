package aurora.dreamiverse.sarga.ide.service.execution.run

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.LaunchRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunDestinationQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import aurora.dreamiverse.sarga.ide.integration.sarga.sdk.SargaSdkAdapter
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat

@EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
@EnabledIfEnvironmentVariable(named = "SARGA_LOTUSRING_PROJECT", matches = ".+")
@EnabledOnOs(OS.MAC, architectures = ["aarch64"])
@Timeout(LOTUS_LAUNCH_TIMEOUT_SECONDS)
class LotusRunServiceIntegrationTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun launchesTheReviewedBandArchiveThenStopsOnlyTheNewlyApprovedRole() {
        SargaSdkAdapter().use { sdk ->
            val service = RunService(sdk)
            val request = launchRequest(sdk, service)
            val plan = value(service.resolve(request))
            val operation = service.launch(plan, request.grant)
            val session = completed(operation)
            val original = session.roles.single()
            val output = session.outputs.single { it.format == "sarga-run-output" }
            val delivered = Path.of(output.uri)
            assertEquals("final.blend", delivered.fileName.toString())
            assertEquals(output.identity, digest(delivered))
            assertEquals(request.build, original.build)
            val inputs = value(service.resumeInputs(original))
            assertEquals(request.build, inputs.build)
            assertFalse(inputs.grant.trusted)
            assertTrue(inputs.grant.confirmation.isEmpty())

            val restart = value(service.resolve(inputs.copy(grant = request.grant, restartOf = original)))
            val restarted = service.launch(restart, request.grant)
            try {
                val role =
                    restarted.events().use { stream ->
                        val active =
                            stream
                                .filter { it.stage == "started" && it.snapshot != null }
                                .findFirst()
                                .orElseThrow()
                        checkNotNull(active.snapshot).roles.single()
                    }
                assertNotEquals(original.nativeOperationId, role.nativeOperationId)
                assertNotEquals(original.processId, role.processId)
                val foreignRole = service.stop(role.copy(role = "unavailable-role"))
                val refused = assertInstanceOf(Result.Failure::class.java, foreignRole).diagnostics.single()
                assertEquals("sdk.run-review", refused.code)
                assertEquals("Select the exact recorded SDK run and role.", refused.message)

                val reopened = value(RunService(sdk).resumeInputs(role))
                assertEquals(role.build, reopened.build)
                assertEquals(listOf(role.role), reopened.roles)
                assertFalse(reopened.grant.trusted)
                assertEquals(Result.Success(Unit), service.stop(role))
                val terminal = restarted.events().use { it.toList().last() }
                assertEquals(OperationPhase.CANCELLED, terminal.phase)
                assertInstanceOf(Result.Failure::class.java, terminal.terminal)
                assertEquals("run.inactive", failure(service.stop(role)))
            } finally {
                restarted.cancel()
            }
        }
    }

    private fun launchRequest(
        sdk: SargaSdkAdapter,
        service: RunService,
    ): LaunchRequest {
        val target = lotusTarget()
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
        val archive = checkNotNull(completed(sdk.build(build)).primary)
        val launch = checkNotNull(archive.launch)
        val entry = launch.entries.single()
        val query = RunDestinationQuery(target, archive, entry = entry, role = launch.roles.single())
        val destination = value(service.destinationOptions(query)).single()
        assertTrue(value(service.destinationOptions(query.copy(role = "unavailable-role"))).isEmpty())
        assertTrue(value(service.destinationOptions(query.copy(entry = ":missing"))).isEmpty())
        return LaunchRequest(
            target,
            archive,
            destination.id,
            launch.variant,
            entry,
            null,
            emptyList(),
            launch.roles,
            false,
            grant(target, "run"),
        )
    }

    private fun lotusTarget(): TargetRef {
        val source = Path.of(checkNotNull(System.getenv("SARGA_LOTUSRING_PROJECT"))).resolve("lotus-ring")
        val project = Files.createDirectory(root.resolve("lotus-native-run")).toRealPath()
        val files =
            listOf("sarga.build.json", "sarga.run.json", "sarga.project.json", "blender-package.local.properties")
        files.forEach { file -> Files.copy(source.resolve(file), project.resolve(file)) }
        Files.walk(source.resolve("src")).use { paths ->
            paths.forEach { path -> Files.copy(path, project.resolve(source.relativize(path))) }
        }
        val workspace = WorkspaceRef("lotus-native", project.toUri(), 1)
        val sdk = checkNotNull(System.getenv("SARGA_SDK_EXECUTABLE"))
        return TargetRef(
            workspace,
            ":",
            "component-band",
            sdk,
            digest(project.resolve("sarga.project.json")),
            SourceDialect.KOTLIN,
        )
    }

    private fun grant(
        target: TargetRef,
        action: String,
    ): ActionGrant = ActionGrant(target.workspace, action, true, target.graphFingerprint, "approved")

    private fun digest(file: Path): String =
        HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file)))

    private fun <T> completed(operation: Operation<T>): T =
        value(checkNotNull(operation.events().use { it.toList().last() }.terminal))

    private fun <T> value(result: Result<T>): T =
        when (result) {
            is Result.Success -> result.value
            is Result.Failure -> error(result.diagnostics.joinToString { it.message })
        }

    private fun failure(result: Result<*>): String =
        assertInstanceOf(Result.Failure::class.java, result).diagnostics.single().code
}

private const val LOTUS_LAUNCH_TIMEOUT_SECONDS = 180L
