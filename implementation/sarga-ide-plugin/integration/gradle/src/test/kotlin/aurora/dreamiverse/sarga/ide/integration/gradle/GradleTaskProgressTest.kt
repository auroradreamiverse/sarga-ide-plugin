package aurora.dreamiverse.sarga.ide.integration.gradle

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import org.gradle.tooling.events.internal.DefaultOperationDescriptor
import org.gradle.tooling.events.internal.DefaultOperationSuccessResult
import org.gradle.tooling.events.internal.DefaultStartEvent
import org.gradle.tooling.events.task.internal.DefaultTaskFailureResult
import org.gradle.tooling.events.task.internal.DefaultTaskSuccessResult
import org.gradle.tooling.events.task.internal.TaskExecutionDetails
import org.gradle.tooling.internal.consumer.DefaultFailure
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.Duration

class GradleTaskProgressTest {
    @Test
    fun ignoresProgressForANonTaskOperation() {
        val descriptor = DefaultOperationDescriptor("Resolve", "Resolve build dependencies", null)
        val events = mutableListOf<GradleTaskProgress>()
        GradleTaskProgress.dispatch(DefaultStartEvent(START_TIME, descriptor.displayName, descriptor), events::add)

        assertTrue(events.isEmpty())
    }

    @Test
    fun retainsTimingWithoutReportingOutputsForAGenericCompletion() {
        val progress = GradleTaskProgress.finished(TASK, DefaultOperationSuccessResult(START_TIME, FINISH_TIME))

        assertEquals(TASK, progress.taskPath)
        assertEquals(OperationPhase.COMPLETED, progress.phase)
        assertEquals(Duration.ofMillis(FINISH_TIME - START_TIME), progress.elapsed)
        assertFalse(progress.outputsReady)
    }

    @Test
    fun keepsCachedOutputsWhenGradleReportsAClockAdjustment() {
        val result =
            DefaultTaskSuccessResult(FINISH_TIME, START_TIME, false, true, TaskExecutionDetails.unsupported())
        val progress = GradleTaskProgress.finished(TASK, result)

        assertEquals(OperationPhase.REUSED, progress.phase)
        assertNull(progress.elapsed)
        assertTrue(progress.outputsReady)
    }

    @Test
    fun reportsGradleFailureDetailsEvenWhenTheNativeMessageIsMissing() {
        val description = "Materials provider failed while loading the preview configuration."
        // The API allows absent descriptions. DefaultFailure itself reconstructs a description from the provider.
        val textless =
            object : DefaultFailure(null, "", emptyList()) {
                override fun getDescription(): String? = null
            }
        val details = listOf(DefaultFailure(null, description, emptyList()), textless)
        val result = DefaultTaskFailureResult(START_TIME, FINISH_TIME, details, TaskExecutionDetails.unsupported())
        val progress = GradleTaskProgress.finished(TASK, result)

        assertEquals(OperationPhase.FAILED, progress.phase)
        assertFalse(progress.outputsReady)
        assertEquals(listOf("gradle.stage-failed", "gradle.stage-failed"), progress.diagnostics.map { it.code })
        assertEquals(
            listOf(description, "Gradle reported a task failure without details."),
            progress.diagnostics.map { it.message },
        )
    }

    private companion object {
        const val TASK = ":sargaPackage__main"
        const val START_TIME = 100L
        const val FINISH_TIME = 136L
    }
}
