package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import com.fasterxml.jackson.databind.node.ObjectNode
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertInstanceOf
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.nio.file.Path

/** Exercises SDK terminal replies that cannot be induced reliably from a real editor process. */
@EnabledOnOs(OS.LINUX, OS.MAC)
class SdkRunStopTest {
    @TempDir
    lateinit var root: Path

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun keepsAcknowledgementForTheOrdinaryRun(withLaunchReference: Boolean) {
        SdkRequestReplay(root, ":course-package").use { replay ->
            val reply = runResult()
            if (withLaunchReference) {
                reply.putObject("operation").put("operationId", LAUNCH)
            } else {
                reply.remove("operation")
            }
            replay.respond("run.control", reply)

            assertInstanceOf<Result.Success<Unit>>(stop(replay))
            assertEquals(1L, replay.requestCount())
        }
    }

    @Test
    fun observesTheExactEditorStopUntilExitIsConfirmed() {
        SdkRequestReplay(root, ":course-package").use { replay ->
            val stopping = runResult()
            val progress =
                sdkIdeJson
                    .createObjectNode()
                    .put("type", "event")
                    .put("operationId", STOP)
                    .put("sequence", 1)
            progress.set<ObjectNode>("result", stopping)
            replay.respond("run.control", stopping)
            replay.records("operation.observe", listOf(progress, terminal("ok", runResult("stopped"))), 0)

            assertInstanceOf<Result.Success<Unit>>(stop(replay))
            val control = replay.payload(0)
            assertEquals(stopping.path("runId"), control.path("runId"))
            assertEquals(stopping.path("roleId"), control.path("roleId"))
            assertEquals("stop", control.path("action").textValue())
            assertEquals(stopping.path("operation"), replay.payload(1).path("operation"))
            assertEquals(2L, replay.requestCount())
        }
    }

    @Test
    fun acceptsTheRetainedExitWithoutRepeatingObservation() {
        SdkRequestReplay(root, ":course-package").use { replay ->
            replay.respond("run.control", runResult("stopped"))

            assertInstanceOf<Result.Success<Unit>>(stop(replay))
            assertEquals(1L, replay.requestCount())
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun preservesTheSdkDiagnosticForAnUnconfirmedExit(retained: Boolean) {
        SdkRequestReplay(root, ":course-package").use { replay ->
            val failed = runResult("failed")
            addExitDiagnostic(failed)
            if (retained) {
                replay.respond("run.control", failed)
            } else {
                val completion = terminal("failed", failed)
                addExitDiagnostic(completion)
                replay.respond("run.control", runResult())
                replay.records("operation.observe", listOf(completion), 1)
            }

            val diagnostic = assertInstanceOf<Result.Failure>(stop(replay)).diagnostics.single()
            assertEquals("UNREAL_EDITOR_EXIT_UNCONFIRMED", diagnostic.code)
            assertEquals("The owned editor remained alive.", diagnostic.message)
            assertEquals(if (retained) 1L else 2L, replay.requestCount())
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["failed", "cancelled"])
    fun failsWhenObservationEndsWithoutAConfirmation(status: String) {
        SdkRequestReplay(root, ":course-package").use { replay ->
            replay.respond("run.control", runResult())
            replay.records("operation.observe", listOf(terminal(status, null)), sdkIdeFailureExit(status))

            val diagnostic = assertInstanceOf<Result.Failure>(stop(replay)).diagnostics.single()
            assertEquals(if (status == "cancelled") SDK_CANCELLED_CODE else "sdk.run-stop", diagnostic.code)
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["runId", "roleId", "processRef", "hostGeneration", "state"])
    fun refusesShutdownAcknowledgementForAnUnrelatedSelection(field: String) {
        SdkRequestReplay(root, ":course-package").use { replay ->
            val reply = runResult()
            if (field == "hostGeneration") {
                (reply.path("operation") as ObjectNode).put(field, "different")
            } else {
                reply.put(field, "different")
            }
            replay.respond("run.control", reply)

            assertThrows(IllegalArgumentException::class.java) { stop(replay) }
            assertEquals(1L, replay.requestCount())
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["runId", "roleId", "processRef", "operation", "state", "result"])
    fun refusesSuccessWithoutAnExactStoppedEditorResult(field: String) {
        SdkRequestReplay(root, ":course-package").use { replay ->
            val stopped = runResult("stopped").put(field, "different")
            val completion = terminal("ok", stopped)
            if (field == "result") completion.remove("result")
            replay.respond("run.control", runResult())
            replay.records("operation.observe", listOf(completion), 0)

            assertThrows(IllegalArgumentException::class.java) { stop(replay) }
            assertEquals(2L, replay.requestCount())
        }
    }

    @Test
    fun preservesAnSdkRejectionWithoutStartingAnotherShutdown() {
        SdkRequestReplay(root, ":course-package").use { replay ->
            replay.fail("run.control", "RUN_CONTROL_STALE")

            val diagnostic = assertInstanceOf<Result.Failure>(stop(replay)).diagnostics.single()

            assertEquals("RUN_CONTROL_STALE", diagnostic.code)
            assertEquals(1L, replay.requestCount())
        }
    }

    @Test
    fun retainsTheNativeReasonWhenAnAcceptedEditorStopIsCancelled() {
        SdkRequestReplay(root, ":course-package").use { replay ->
            val cancelled = terminal("cancelled", null)
            addExitDiagnostic(cancelled)
            replay.respond("run.control", runResult())
            replay.records("operation.observe", listOf(cancelled), 130)

            val diagnostic = assertInstanceOf<Result.Failure>(stop(replay)).diagnostics.single()

            assertEquals("UNREAL_EDITOR_EXIT_UNCONFIRMED", diagnostic.code)
            assertEquals("The owned editor remained alive.", diagnostic.message)
            assertEquals(2L, replay.requestCount())
        }
    }

    private fun stop(replay: SdkRequestReplay): Result<Unit> = replay.requests.stopRun(runId, "main", LAUNCH, "141")

    private fun runResult(state: String = "stopping"): ObjectNode =
        checkNotNull(javaClass.getResourceAsStream("/sdk-runtime-replies/course-debug-launch.json")).use { stream ->
            val record = sdkIdeJson.readTree(stream).required("stop").deepCopy<ObjectNode>()
            record.put("destinationId", "desktop-editor-play").put("state", state)
            record
                .putObject("operation")
                .put("operationId", STOP)
                .put("hostGeneration", "recorded-sdk-host")
                .put("admittedRevision", "reviewed-stop")
            record
        }

    private fun terminal(
        status: String,
        result: ObjectNode?,
    ): ObjectNode =
        sdkIdeJson.createObjectNode().put("type", "terminal").put("operationId", STOP).put("status", status).apply {
            if (result != null) set<ObjectNode>("result", result)
        }

    private fun addExitDiagnostic(record: ObjectNode) {
        record
            .putArray("diagnostics")
            .addObject()
            .put("code", "UNREAL_EDITOR_EXIT_UNCONFIRMED")
            .put("message", "The owned editor remained alive.")
    }

    private val runId: String get() = runResult().required("runId").textValue()

    private companion object {
        const val LAUNCH = "reviewed-launch"
        const val STOP = "reviewed-editor-shutdown"
    }
}
