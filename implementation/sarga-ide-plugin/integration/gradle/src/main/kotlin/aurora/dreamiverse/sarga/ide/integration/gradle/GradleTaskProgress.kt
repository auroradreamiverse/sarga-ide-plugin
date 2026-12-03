package aurora.dreamiverse.sarga.ide.integration.gradle

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import org.gradle.tooling.events.OperationResult
import org.gradle.tooling.events.ProgressEvent
import org.gradle.tooling.events.task.TaskFailureResult
import org.gradle.tooling.events.task.TaskFinishEvent
import org.gradle.tooling.events.task.TaskSkippedResult
import org.gradle.tooling.events.task.TaskStartEvent
import org.gradle.tooling.events.task.TaskSuccessResult
import java.time.Duration
import java.time.Instant

/** Carries task identity and status without depending on the active build model. */
internal data class GradleTaskProgress(
    val taskPath: String,
    val phase: OperationPhase,
    val outputsReady: Boolean = false,
    val elapsed: Duration? = null,
    val diagnostics: List<Diagnostic> = emptyList(),
) {
    companion object {
        fun dispatch(
            event: ProgressEvent,
            publish: (GradleTaskProgress) -> Unit,
        ) {
            when (event) {
                is TaskStartEvent -> publish(GradleTaskProgress(event.descriptor.taskPath, OperationPhase.RUNNING))
                is TaskFinishEvent -> publish(finished(event.descriptor.taskPath, event.result))
            }
        }

        fun finished(
            taskPath: String,
            result: OperationResult,
        ): GradleTaskProgress {
            val phase =
                when (result) {
                    is TaskSkippedResult -> {
                        OperationPhase.SKIPPED
                    }

                    is TaskFailureResult -> {
                        OperationPhase.FAILED
                    }

                    is TaskSuccessResult -> {
                        if (result.isFromCache || result.isUpToDate) OperationPhase.REUSED else OperationPhase.COMPLETED
                    }

                    else -> {
                        OperationPhase.COMPLETED
                    }
                }
            val diagnostics =
                if (result is TaskFailureResult) {
                    result.failures.map { failure ->
                        val detail =
                            failure.message ?: failure.description ?: "Gradle reported a task failure without details."
                        gradleDiagnostic("gradle.stage-failed", detail)
                    }
                } else {
                    emptyList()
                }
            val start = Instant.ofEpochMilli(result.startTime)
            val end = Instant.ofEpochMilli(result.endTime)
            val elapsed = Duration.between(start, end).takeUnless(Duration::isNegative)
            return GradleTaskProgress(taskPath, phase, result is TaskSuccessResult, elapsed, diagnostics)
        }
    }
}
