package aurora.dreamiverse.sarga.ide.integration.gradle

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildOutput
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.GradleBuildModel
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.GradleTaskRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import org.gradle.tooling.BuildException
import org.gradle.tooling.ProjectConnection
import org.gradle.tooling.events.OperationType
import org.gradle.tooling.events.task.TaskFailureResult
import org.gradle.tooling.events.task.TaskFinishEvent
import org.gradle.tooling.events.task.TaskSkippedResult
import org.gradle.tooling.events.task.TaskStartEvent
import org.gradle.tooling.events.task.TaskSuccessResult
import org.gradle.tooling.model.GradleProject
import java.io.ByteArrayOutputStream
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

internal class ToolingGradleConnection(
    private val connection: ProjectConnection,
    private val root: Path,
    private val mapper: GradleResultMapper,
) : GradleConnection {
    private val imported = AtomicReference<GradleBuildModel?>()

    override fun model(workspace: WorkspaceRef): Operation<GradleBuildModel> =
        GradleOperation("gradle.import") { cancellation, _ ->
            val model = connection.model(GradleProject::class.java).withCancellationToken(cancellation).get()
            val inspection = GradleTargetInspection(connection, cancellation)
            val resolved = mapper.model(workspace, root, model, inspection)
            imported.updateAndGet { previous ->
                if (previous != null && previous.project.workspace.revision > workspace.revision) previous else resolved
            }
            Result.success(resolved)
        }

    override fun invoke(request: GradleTaskRequest): Operation<BuildOutput> =
        GradleOperation(request.taskPath) { cancellation, report ->
            val model = imported.get()
            val target = model?.project?.targets?.singleOrNull { it.ref == request.target }
            if (model == null || target == null || request.taskPath !in model.taskPaths ||
                request.taskPath.substringBeforeLast(':').ifEmpty { ":" } != request.target.module ||
                request.grant.selectionFingerprint != request.target.graphFingerprint) {
                Result.failure(listOf(gradleDiagnostic("gradle.stale-task", "Select an exact task from the current Gradle model.")))
            } else {
                val errors = ByteArrayOutputStream()
                val reused = AtomicBoolean(false)
                val launcher = connection.newBuild()
                    .forTasks(request.taskPath)
                    .withArguments(request.arguments)
                    .withCancellationToken(cancellation)
                    .setStandardError(errors)
                launcher.addProgressListener({ event ->
                    when (event) {
                        is TaskStartEvent -> report(event.descriptor.taskPath, OperationPhase.RUNNING)
                        is TaskFinishEvent -> {
                            val result = event.result
                            val phase = when (result) {
                                is TaskSkippedResult -> OperationPhase.SKIPPED
                                is TaskFailureResult -> OperationPhase.FAILED
                                is TaskSuccessResult -> if (result.isUpToDate || result.isFromCache) {
                                    OperationPhase.REUSED
                                } else {
                                    OperationPhase.COMPLETED
                                }
                                else -> OperationPhase.COMPLETED
                            }
                            if (event.descriptor.taskPath == request.taskPath) reused.set(phase == OperationPhase.REUSED)
                            report(event.descriptor.taskPath, phase)
                        }
                    }
                }, OperationType.TASK)
                try {
                    launcher.run()
                    Result.success(mapper.build(request, target, id, reused.get()))
                } catch (failure: BuildException) {
                    val message = errors.toString(Charsets.UTF_8).trim().ifEmpty { failure.message.orEmpty() }
                    Result.failure(listOf(gradleDiagnostic("gradle.task-failed", message)))
                }
            }
        }

    override fun close() = connection.close()
}
