package aurora.dreamiverse.sarga.ide.integration.gradle

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildOutput
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.GradleBuildModel
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.GradleTaskRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetModel
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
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
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

internal class ToolingGradleConnection(
    private val connection: ProjectConnection,
    private val root: Path,
    private val mapper: GradleResultMapper,
) : GradleConnection {
    private val imported = AtomicReference<GradleBuildModel?>()

    override fun model(workspace: WorkspaceRef): Operation<GradleBuildModel> =
        GradleOperation("gradle.import") { cancellation ->
            val model = connection.model(GradleProject::class.java).withCancellationToken(cancellation).get()
            val inspection = GradleTargetInspection(connection, cancellation)
            val resolved = mapper.model(workspace, root, model, inspection)
            imported.updateAndGet { previous ->
                if (previous != null && previous.project.workspace.revision > workspace.revision) previous else resolved
            }
            Result.success(resolved)
        }

    override fun taskPaths(target: TargetRef): Result<List<String>> {
        val model = imported.get()
        return if (model != null && model.project.targets.any { it.ref == target }) {
            Result.success(model.taskPaths.filter { module(it) == target.module })
        } else {
            Result.failure(listOf(gradleDiagnostic("gradle.stale-task", "Select a target from the current Gradle model.")))
        }
    }

    override fun validate(request: GradleTaskRequest): Result<Unit> =
        when (val checked = select(request, imported.get())) {
            is Result.Success -> Result.success(Unit)
            is Result.Failure -> checked
        }

    override fun invoke(request: GradleTaskRequest): Operation<BuildOutput> =
        GradleOperation(request.taskPath) { cancellation ->
            val model = imported.get()
            val checked = select(request, model)
            if (checked is Result.Failure) return@GradleOperation checked
            checkNotNull(model)
            val errors = ByteArrayOutputStream()
            val reused = AtomicBoolean(false)
            val captured = ConcurrentHashMap<String, List<ArtefactRef>>()
            val launcher = connection.newBuild()
                .forTasks(request.taskPath)
                .withArguments(request.arguments)
                .withCancellationToken(cancellation)
                .setStandardError(errors)
            launcher.addProgressListener({ event ->
                when (event) {
                    is TaskStartEvent -> publish(event.descriptor.taskPath, OperationPhase.RUNNING)
                    is TaskFinishEvent -> {
                        val task = event.descriptor.taskPath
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
                        val diagnostics = (result as? TaskFailureResult)?.failures.orEmpty().map { failure ->
                            gradleDiagnostic("gradle.stage-failed", failure.message ?: failure.description.orEmpty())
                        }.toMutableList()
                        if (task == request.taskPath) reused.set(phase == OperationPhase.REUSED)
                        val outputs = if (result is TaskSuccessResult && belongs(task, request)) {
                            try {
                                mapper.artefacts(model.outputsByTask[task].orEmpty(), request, id)
                            } catch (failure: Exception) {
                                diagnostics += gradleDiagnostic("gradle.output-read", failure.message.orEmpty())
                                emptyList()
                            }
                        } else {
                            emptyList()
                        }
                        if (outputs.isNotEmpty()) captured[task] = outputs
                        val elapsed = (result.endTime - result.startTime).takeIf { it >= 0 }?.let(Duration::ofMillis)
                        publish(task, phase, outputs = outputs, diagnostics = diagnostics, elapsed = elapsed)
                    }
                }
            }, OperationType.TASK)
            val testLogs = if (request.taskPath.substringAfterLast(':').startsWith("sargaTest__")) {
                GradleTestLogs(root, id)
            } else null
            try {
                testLogs?.capture(launcher) ?: launcher.run()
                val primary = captured[request.taskPath].orEmpty()
                val expected = model.outputsByTask[request.taskPath]?.firstOrNull()
                if (expected != null && primary.none { it.uri == expected }) {
                    Result.failure(listOf(gradleDiagnostic("gradle.output-missing", "The selected task did not publish its declared output.")))
                } else {
                    val artefacts = (primary + captured.toSortedMap().entries.flatMap { it.value }).distinctBy(ArtefactRef::uri)
                    Result.success(mapper.build(request, primary, artefacts, reused.get()))
                }
            } catch (failure: BuildException) {
                val message = (testLogs?.errorTail() ?: errors.toString(Charsets.UTF_8)).trim()
                    .ifEmpty { failure.message.orEmpty() }
                Result.failure(listOf(gradleDiagnostic("gradle.task-failed", message)))
            } finally {
                if (testLogs != null) {
                    try {
                        val logs = mapper.artefacts(testLogs.files.map(Path::toUri), request, id)
                        publish("gradle.test-log", OperationPhase.RUNNING, outputs = logs)
                    } catch (failure: Exception) {
                        publish("gradle.test-log", OperationPhase.RUNNING,
                            diagnostics = listOf(gradleDiagnostic("gradle.log-read", failure.message.orEmpty())))
                    }
                }
            }
        }

    private fun select(request: GradleTaskRequest, model: GradleBuildModel?): Result<TargetModel> {
        val target = model?.project?.targets?.singleOrNull { it.ref == request.target }
        if (target == null || request.taskPath !in model.taskPaths || module(request.taskPath) != request.target.module ||
            request.grant.selectionFingerprint != request.target.graphFingerprint) {
            return Result.failure(listOf(gradleDiagnostic("gradle.stale-task", "Select an exact task from the current Gradle model.")))
        }
        val actionName = request.taskPath.substringAfterLast(':')
        val stage = actionName.substringBefore("__")
        if (stage in targetStages && !belongs(request.taskPath, request)) {
            return Result.failure(listOf(gradleDiagnostic("gradle.target-task", "Select a task declared for this Sarga target.")))
        }
        val build = request.build
        if (build != null && (build.target != request.target || build.action != request.taskPath || build.grant != request.grant ||
                build.profile != null && build.profile !in target.profileIds)) {
            return Result.failure(listOf(gradleDiagnostic("gradle.build-selection", "The selected build or profile differs from the declared task.")))
        }
        return Result.success(target)
    }

    private fun belongs(task: String, request: GradleTaskRequest): Boolean =
        module(task) == request.target.module && task.substringAfterLast(':').substringAfter("__", "") == request.target.target

    private fun module(task: String): String = task.substringBeforeLast(':').ifEmpty { ":" }

    private companion object {
        val targetStages = setOf("sargaCompile", "sargaValidate", "sargaStageInputs", "sargaPackage", "sargaTest")
    }

    override fun close() = connection.close()
}
