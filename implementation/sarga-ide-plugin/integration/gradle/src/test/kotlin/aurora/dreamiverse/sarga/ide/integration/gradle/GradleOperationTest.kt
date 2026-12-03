package aurora.dreamiverse.sarga.ide.integration.gradle

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.util.concurrent.CountDownLatch

class GradleOperationTest {
    @Test
    @Timeout(TIMEOUT_SECONDS)
    fun replaysOrderedEventsAndIgnoresUpdatesAfterTheTerminalEvent() {
        val resume = CountDownLatch(1)
        val operation =
            GradleOperation("gradle.import") {
                resume.await()
                publish("gradle.target", OperationPhase.COMPLETED)
                Result.success("gallery")
            }
        val prefix =
            try {
                operation.events().use { it.limit(2).toList() }
            } finally {
                resume.countDown()
            }
        assertEquals(listOf(OperationPhase.QUEUED, OperationPhase.RUNNING), prefix.map { it.phase })

        val history = operation.events().use { it.toList() }
        assertEquals(prefix, history.take(prefix.size))
        assertEquals(
            listOf("gradle.import", "gradle.import", "gradle.target", "gradle.import"),
            history.map { it.stage },
        )
        assertEquals(history.indices.map(Int::toLong), history.map { it.sequence })
        assertEquals(Result.Success("gallery"), history.last().terminal)

        operation.publish("late", OperationPhase.RUNNING)
        assertEquals(history, operation.events().use { it.toList() })
    }

    private companion object {
        const val TIMEOUT_SECONDS = 10L
    }
}
