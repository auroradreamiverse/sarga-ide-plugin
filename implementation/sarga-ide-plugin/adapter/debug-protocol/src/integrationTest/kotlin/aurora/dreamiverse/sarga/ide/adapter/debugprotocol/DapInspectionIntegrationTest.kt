package aurora.dreamiverse.sarga.ide.adapter.debugprotocol

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugCommand
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugScope
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.InspectionValue
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import org.eclipse.lsp4j.debug.ContinueArguments
import org.eclipse.lsp4j.debug.DisconnectArguments
import org.eclipse.lsp4j.debug.EvaluateArguments
import org.eclipse.lsp4j.debug.NextArguments
import org.eclipse.lsp4j.debug.ScopesArguments
import org.eclipse.lsp4j.debug.StackTraceArguments
import org.eclipse.lsp4j.debug.SteppingGranularity
import org.eclipse.lsp4j.debug.VariablesArguments
import org.eclipse.lsp4j.debug.services.IDebugProtocolServer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.concurrent.TimeUnit

class DapInspectionIntegrationTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun initializesWithDefaultPathFormatWhenNoSdkIsInstalledAtTheSelectedPath() {
        val workspace = WorkspaceRef("course-editor", root.toRealPath().toUri(), 1)
        val sdk = root.resolve("missing-sdk").toString()
        val target = TargetRef(workspace, ":", "main", sdk, "reviewed-graph", SourceDialect.KOTLIN)
        session(target) { server, _ ->
            val options = initialize().apply { pathFormat = null }
            val supported = server.initialize(options).get(DAP_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            assertTrue(supported.supportsConfigurationDoneRequest)
            assertFalse(supported.supportsTerminateRequest)
            assertFalse(supported.supportsEvaluateForHovers)
            server.disconnect(DisconnectArguments()).get(DAP_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
    fun projectsNativeObjectChildrenAndRetiresTheirHandlesOnResume() =
        withCourseObservation(root, additionalControls = ::cameraInspection) { server, editor, provider, _ ->
            provider.report {
                val inspect = setOf("threads", "stack", "scopes", "variables", "evaluate", "evaluate.hover")
                val controls = it.capabilities.available + inspect
                it.copy(revision = it.revision + 1, capabilities = it.capabilities.copy(available = controls))
            }
            val stop = checkNotNull(editor.stops.poll(DAP_TIMEOUT_SECONDS, TimeUnit.SECONDS))
            val stackRequest = StackTraceArguments().apply { threadId = stop.threadId }
            val stack = server.stackTrace(stackRequest).get(DAP_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            val frame = stack.stackFrames.single()
            val selection = ScopesArguments().apply { frameId = frame.id }
            val scopes = server.scopes(selection).get(DAP_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            val members = scopes.scopes.single()
            assertEquals("Camera members", members.name)
            assertNull(members.presentationHint)
            val vector = readVariables(server, members.variablesReference).single()
            assertEquals("position", vector.name)
            assertEquals("Vector3", vector.type)
            assertTrue(vector.variablesReference > 0)
            val coords = readVariables(server, vector.variablesReference)
            assertEquals(listOf("x" to "2.5", "y" to "1.0"), coords.map { it.name to it.value })

            val watch =
                EvaluateArguments().apply {
                    expression = "position"
                    context = "hover"
                }
            val evaluated = server.evaluate(watch).get(DAP_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            assertEquals("Vector3", evaluated.type)
            assertEquals(vector.variablesReference, evaluated.variablesReference)
            watch.expression = "missingMember"
            assertDapFailure("SDK did not return a value", server.evaluate(watch))
            provider.report {
                val unloaded =
                    Diagnostic("fixture.frame-unavailable", "info", "The frame is unavailable.", null, null, null)
                it.copy(frames = emptyList(), diagnostics = listOf(unloaded))
            }
            val unloaded = checkNotNull(editor.outputs.poll(DAP_TIMEOUT_SECONDS, TimeUnit.SECONDS))
            assertTrue(unloaded.output.contains("fixture.frame-unavailable"))
            assertDapFailure("stale", server.evaluate(watch))

            val resume = ContinueArguments().apply { threadId = stop.threadId }
            assertTrue(server.continue_(resume).get(DAP_TIMEOUT_SECONDS, TimeUnit.SECONDS).allThreadsContinued)
            val stale = VariablesArguments().apply { variablesReference = evaluated.variablesReference }
            assertDapFailure("stale", server.variables(stale))
            assertDapFailure("stale", server.evaluate(watch))
        }

    @Test
    @EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
    fun forwardsAdvertisedSteppingGranularityAndKeepsSingleThreadResumeScoped() =
        withCourseObservation(root, additionalControls = ::lineStep) { server, editor, provider, _ ->
            val threadResponse = server.threads().get(DAP_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            val thread = threadResponse.threads.single().id
            val isolated =
                ContinueArguments().apply {
                    threadId = thread
                    singleThread = true
                }
            assertDapFailure("isolated thread control", server.continue_(isolated))
            provider.report {
                val available = it.capabilities.available + setOf("single-thread", "stepping-granularity", "step-over")
                it.copy(revision = it.revision + 1, capabilities = it.capabilities.copy(available = available))
            }
            checkNotNull(editor.stops.poll(DAP_TIMEOUT_SECONDS, TimeUnit.SECONDS))
            val step =
                NextArguments().apply {
                    threadId = thread
                    singleThread = true
                    granularity = SteppingGranularity.LINE
                }
            server.next(step).get(DAP_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            assertEquals("step", editor.stops.poll(DAP_TIMEOUT_SECONDS, TimeUnit.SECONDS)?.reason)
            val continued = server.continue_(isolated).get(DAP_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            assertFalse(continued.allThreadsContinued)
        }
}

private val cameraPosition = InspectionValue("position", "Vector3", "(2.5, 1.0)", null, "course.camera.position")

private fun cameraInspection(
    current: DebugSnapshot,
    command: DebugCommand,
): DebugSnapshot =
    when (command.action) {
        "threads", "stack" -> {
            current
        }

        "scopes" -> {
            val frame = checkNotNull(command.frameId)
            current.copy(scopes = listOf(DebugScope(frame, "Camera members", "members", "course.camera")))
        }

        "variables" -> {
            val values =
                when (command.variablesReference) {
                    "course.camera" -> {
                        listOf(cameraPosition)
                    }

                    "course.camera.position" -> {
                        listOf(
                            InspectionValue("x", "Float", "2.5", null),
                            InspectionValue("y", "Float", "1.0", null),
                        )
                    }

                    else -> {
                        error("Unexpected native variable reference")
                    }
                }
            current.copy(variables = values)
        }

        "evaluate.hover" -> {
            assertEquals(current.frames.single().frameId, command.frameId)
            current.copy(evaluation = cameraPosition.takeIf { command.expression == it.name })
        }

        else -> {
            error("Unexpected native command ${command.action}")
        }
    }

private fun lineStep(
    current: DebugSnapshot,
    command: DebugCommand,
): DebugSnapshot {
    assertEquals("step-over", command.action)
    assertEquals("line", command.steppingGranularity)
    assertEquals(true, command.singleThread)
    assertEquals(current.stoppedThreadId, command.threadId)
    return current.copy(revision = current.revision + 1, stopReason = "step")
}

private fun readVariables(
    server: IDebugProtocolServer,
    reference: Int,
) = server
    .variables(VariablesArguments().apply { variablesReference = reference })
    .get(DAP_TIMEOUT_SECONDS, TimeUnit.SECONDS)
    .variables
