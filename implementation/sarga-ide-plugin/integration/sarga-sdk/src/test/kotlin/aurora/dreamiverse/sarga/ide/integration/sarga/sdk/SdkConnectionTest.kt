package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean

@EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
class SdkConnectionTest {
    @TempDir
    lateinit var root: Path

    @Test
    @Timeout(SDK_TIMEOUT_SECONDS)
    fun refusesNewCommandsAfterTheBoundSdkConnectionCloses() {
        SdkBindings().use { bindings ->
            val channel = open(bindings)
            val selected = Path.of(checkNotNull(System.getenv("SARGA_SDK_EXECUTABLE"))).toRealPath()
            assertEquals(selected.toString(), channel.handle)
            val version = channel.execute(listOf("--version"))
            assertEquals(0, version.exitCode)
            assertTrue(version.output.startsWith("Sarga "), version.errors)
            channel.close()
            channel.close()

            val failure =
                assertThrows(IllegalStateException::class.java) {
                    channel.execute(listOf("--version"))
                }
            assertEquals("The Sarga SDK workspace connection is closed.", failure.message)
        }
    }

    @Test
    @Timeout(SDK_TIMEOUT_SECONDS)
    fun cancelsBeforeProcessAdmissionAndReplaysTheExactTerminalHistory() {
        SdkBindings().use { bindings ->
            val channel = open(bindings)
            val permission = CountDownLatch(1)
            val startedProcess = AtomicBoolean()
            val operation =
                SdkOperation("sdk.version") {
                    permission.await()
                    val reply = execute(channel, listOf("--version")) { startedProcess.set(true) }
                    Result.success(reply.output)
                }
            val prefix =
                try {
                    val events = operation.events().use { it.limit(2).toList() }
                    assertEquals(Result.Success(Unit), operation.cancel())
                    events
                } finally {
                    permission.countDown()
                }
            val history = operation.events().use { it.toList() }
            assertFalse(startedProcess.get())
            assertEquals(prefix, history.take(prefix.size))
            assertEquals(
                listOf(OperationPhase.QUEUED, OperationPhase.RUNNING, OperationPhase.CANCELLED),
                history.map { it.phase },
            )
            assertEquals(history.indices.map(Int::toLong), history.map { it.sequence })
            assertEquals("sdk.cancelled", (history.last().terminal as Result.Failure).diagnostics.single().code)
            operation.publish("late", OperationPhase.RUNNING)
            assertEquals(history, operation.events().use { it.toList() })
        }
    }

    private fun open(bindings: SdkBindings): SdkConnection {
        val workspace = WorkspaceRef("review", root.toRealPath().toUri(), 1L)
        val sdk = checkNotNull(System.getenv("SARGA_SDK_EXECUTABLE"))
        val target = TargetRef(workspace, ":", "main", sdk, "review-graph", SourceDialect.KOTLIN)
        return when (val result = bindings.open(target)) {
            is Result.Success -> result.value
            is Result.Failure -> error(result.diagnostics.joinToString { it.message })
        }
    }

    private companion object {
        const val SDK_TIMEOUT_SECONDS = 30L
    }
}
