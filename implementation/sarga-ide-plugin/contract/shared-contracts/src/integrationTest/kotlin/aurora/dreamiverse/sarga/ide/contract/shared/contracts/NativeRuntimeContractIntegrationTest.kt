package aurora.dreamiverse.sarga.ide.contract.shared.contracts

import aurora.dreamiverse.sarga.ide.adapter.languageserver.SargaClientComposition
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

@EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
@EnabledIfEnvironmentVariable(named = "SARGA_UNREAL_COURSE_PROJECT", matches = ".+")
class NativeRuntimeContractIntegrationTest {
    @TempDir
    lateinit var sandbox: Path

    @Test
    @Timeout(COURSE_TIMEOUT_SECONDS)
    fun usesTheNativeCourseFrameScopesAndPreservesTheOwnershipOfTheRun() {
        val source = Path.of(checkNotNull(System.getenv("SARGA_UNREAL_COURSE_PROJECT"))).toRealPath()
        val inputs = listOf("src", "sarga.run.json", "sarga.build.json", "sarga.project.json")
        val target = projectTarget(copyProjectInputs(sandbox, source, inputs), "course")
        SargaClientComposition().use { runner ->
            SargaClientComposition().use { editor ->
                val owner = requireSuccess(runner.bindClients(target)).execution
                val debugger = requireSuccess(editor.bindClients(target)).execution
                verifyCourseRun(owner, debugger, target)
            }
        }
    }

    private fun verifyCourseRun(
        owner: ExecutionClientApi,
        debugger: ExecutionClientApi,
        target: TargetRef,
    ) {
        val archive = courseArchive(owner, target)
        val launch = checkNotNull(archive.launch)
        val entry = launch.entries.single()
        val selection =
            LaunchRequest(
                target,
                archive,
                "local-desktop",
                launch.variant,
                entry,
                null,
                emptyList(),
                launch.roles,
                false,
                approve(target, "run"),
            )
        val operation = owner.runExisting(selection)
        try {
            val run =
                operation.events().use { events ->
                    val ready =
                        events
                            .map { it.snapshot }
                            .filter { it?.readiness == "ready" }
                            .findFirst()
                            .orElseThrow()
                    checkNotNull(ready).roles.single()
                }
            assertEquals(entry, run.entryId)
            val binding = checkNotNull(run.nativeBinding)
            assertEquals("main", run.role)
            assertEquals("game", binding.roleId)
            assertEquals("desktop-standalone", binding.destinationId)
            assertEquals("/Game/Course", binding.worldId)
            val review = checkNotNull(run.sdkReview)
            assertNotEquals(review.buildFingerprint, binding.buildFingerprint)
            assertTrue(review.hostGeneration.isNotBlank())
            inspectFrame(debugger, run, target, binding.worldId)
            requireSuccess(debugger.detach(run))
            assertTrue(ProcessHandle.of(run.processId.toLong()).orElseThrow().isAlive)
            requireSuccess(owner.stop(run))
        } finally {
            operation.cancel()
            terminalResult(operation)
        }
    }

    private fun inspectFrame(
        debugger: ExecutionClientApi,
        run: RunRef,
        target: TargetRef,
        world: String?,
    ) {
        val request = DebugRequest(run, world, run.build.identity, approve(target, "debug.attach"))
        val snapshot = requireSuccess(terminalResult(debugger.attach(request)))
        val base =
            DebugCommand(
                run,
                "stack",
                null,
                null,
                null,
                snapshot.revision,
                snapshot.sessionId,
                threadId = checkNotNull(snapshot.stoppedThreadId),
            )
        assertConfigurationCheckpoint(debugger, snapshot)
        val frame = requireSuccess(debugger.debug(base)).frames.first()
        assertEquals(run.processId, frame.sourceEvidence?.nativeInputId)
        val scopes = requireSuccess(debugger.debug(base.copy(action = "scopes", frameId = frame.frameId))).scopes
        val registers = scopes.single { it.category == "registers" }
        assertEquals(frame.frameId, registers.frameId)
        val variables =
            requireSuccess(
                debugger.debug(base.copy(action = "variables", variablesReference = registers.reference)),
            ).variables
        val registerGroup = variables.firstNotNullOf { it.childReference }
        val values =
            requireSuccess(
                debugger.debug(base.copy(action = "variables", variablesReference = registerGroup)),
            ).variables
        assertTrue(values.any { it.name == "x0" && it.display.startsWith("0x") })
    }

    private fun assertConfigurationCheckpoint(
        debugger: ExecutionClientApi,
        snapshot: DebugSnapshot,
    ) {
        val observation = debugger.observeDebug(DebugSessionRef(snapshot.run, snapshot.sessionId))
        try {
            val stopped =
                observation.events().use { events ->
                    events
                        .map { it.snapshot }
                        .filter { it?.checkpoint?.kind == "configuration" || it?.checkpoint?.kind == "stopped" }
                        .findFirst()
                        .orElseThrow()
                }
            assertEquals(snapshot.run, checkNotNull(stopped).run)
            assertTrue(checkNotNull(stopped.checkpoint).sequence > 0)
            assertEquals(snapshot.stoppedThreadId, stopped.stoppedThreadId)
        } finally {
            observation.cancel()
            terminalResult(observation)
        }
    }

    private fun courseArchive(
        owner: ExecutionClientApi,
        target: TargetRef,
    ): ArtefactRef {
        val action = requireSuccess(owner.buildCatalogue.actions(target)).single { it.id == "plan-archive" }
        val request =
            BuildRequest(
                target,
                action.variant,
                action.roles.single(),
                action.platform,
                action.architecture,
                action.profile,
                action.id,
                approve(target, action.id, action.selectionFingerprint),
                action,
            )
        return checkNotNull(requireSuccess(terminalResult(owner.build(request))).primary)
    }
}

private const val COURSE_TIMEOUT_SECONDS = 180L
