package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTimeoutPreemptively
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.CompletableFuture

class SdkOperationTest {
    @TempDir
    lateinit var root: Path

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun cancelsTheNativeProcessBeforeOrAfterAttachment(cancelBeforeAttachment: Boolean) {
        val file =
            Files.writeString(
                root.resolve("Hold.java"),
                """
                class Hold {
                    public static void main(String[] args) throws InterruptedException {
                        Thread.sleep(60_000);
                    }
                }
                """.trimIndent(),
            )
        val windows = System.getProperty("os.name").startsWith("Windows", ignoreCase = true)
        val java = Path.of(System.getProperty("java.home"), "bin", if (windows) "java.exe" else "java")
        val child = CompletableFuture<Process>()
        val allowAttachment = CompletableFuture<Unit>()
        val run =
            SdkOperation<Long>("run") {
                val process = ProcessBuilder(java.toString(), file.toString()).directory(root.toFile()).start()
                child.complete(process)
                if (cancelBeforeAttachment) allowAttachment.join()
                attach(process)
                publish("process-started", OperationPhase.RUNNING, snapshot = process.pid())
                process.waitFor()
                Result.success(process.pid())
            }
        try {
            assertTimeoutPreemptively(Duration.ofSeconds(10)) {
                val process = child.join()
                if (!cancelBeforeAttachment) {
                    val started =
                        run.events().use { events ->
                            events.filter { it.stage == "process-started" }.findFirst().orElseThrow()
                        }
                    assertEquals(process.pid(), started.snapshot)
                }
                assertTrue(process.isAlive)
                assertEquals(Result.Success(Unit), run.cancel())
                allowAttachment.complete(Unit)
                val events = run.events().use { it.toList() }
                assertEquals(OperationPhase.CANCELLED, events.last().phase)
                assertEquals(listOf(0L, 1L, 2L, 3L), events.map { it.sequence })
                assertFalse(process.isAlive)
            }
        } finally {
            run.cancel()
            allowAttachment.complete(Unit)
        }
    }
}
