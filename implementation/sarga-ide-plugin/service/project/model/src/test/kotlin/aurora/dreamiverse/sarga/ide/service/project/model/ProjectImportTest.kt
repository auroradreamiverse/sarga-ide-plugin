package aurora.dreamiverse.sarga.ide.service.project.model

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.GradleBuildModel
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationEvent
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.stream.Stream

class ProjectImportTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun reportsImportFailureWhenTheTransportEndsWithoutATerminalRecord() {
        val source = RecordedGradleImport { Stream.empty() }
        val final = runImport(source)
        assertEquals(0L, final.sequence)
        val failure = final.terminal as Result.Failure
        assertEquals("project.import-failed", failure.diagnostics.single().code)
        assertEquals("Gradle ended the import without a terminal result.", failure.diagnostics.single().message)
    }

    @Test
    fun reportsAnIoFailureWhileReadingTheImportStream() {
        val missing = root.resolve("model-result.json")
        val source =
            RecordedGradleImport {
                Stream.of(missing).map { file ->
                    Files.readString(file)
                    completedRecord()
                }
            }
        val failure = runImport(source).terminal as Result.Failure
        assertEquals(missing.toString(), failure.diagnostics.single().message)
    }

    @Test
    fun rejectsCompletedGradleResultsThatBelongToAnotherWorkspace() {
        val source =
            RecordedGradleImport {
                Stream.of(completedRecord()).onClose { error("Cleanup raced with the rejected result.") }
            }
        val final = runImport(source)
        val failure = final.terminal as Result.Failure
        assertEquals("project.import-mismatch", failure.diagnostics.single().code)
        assertEquals(failure.diagnostics, final.diagnostics)
    }

    @Test
    fun delegatesCancellationAndLeavesAnAlreadyRejectedOperationTerminal() {
        val source = RecordedGradleImport { Stream.empty() }
        val operation = ProjectImport(source, { error("No model was imported.") }, {})
        assertEquals(Result.success(Unit), operation.cancel())
        assertTrue(source.cancelled.get())

        val denial = projectFailure("project.unapproved", "Gradle import requires approval.")
        val rejected = ProjectImport.rejected(denial)
        assertEquals(Result.success(Unit), rejected.cancel())
        assertEquals(denial, rejected.events().use { it.toList().single().terminal })
    }

    private fun completedRecord(): OperationEvent<GradleBuildModel> {
        val other = WorkspaceModels().open(root.resolve("another-gallery").toUri(), SourceDialect.KOTLIN)
        val model = GradleBuildModel(other, emptyList(), emptyList())
        return OperationEvent(
            "gradle-refresh",
            0L,
            "gradle.import",
            OperationPhase.COMPLETED,
            null,
            emptyList(),
            emptyList(),
            Result.success(model),
        )
    }

    private fun runImport(source: Operation<GradleBuildModel>): OperationEvent<ProjectSnapshot> {
        val models = WorkspaceModels()
        val active = models.open(root.toUri(), SourceDialect.KOTLIN)
        val finished = AtomicReference<Result<ProjectSnapshot>>()
        val operation = ProjectImport(source, { models.publish(active.workspace, it) }, finished::set)
        operation.start()
        val terminal = operation.events().use { it.toList().single() }
        assertEquals(OperationPhase.FAILED, terminal.phase)
        assertEquals(terminal.terminal, finished.get())
        assertEquals(Result.success(active), models.read(active.workspace))
        return terminal
    }

    private class RecordedGradleImport(
        private val records: () -> Stream<OperationEvent<GradleBuildModel>>,
    ) : Operation<GradleBuildModel> {
        override val id: String = "gradle-refresh"
        val cancelled = AtomicBoolean()

        override fun events(): Stream<OperationEvent<GradleBuildModel>> = records()

        override fun cancel(): Result<Unit> {
            cancelled.set(true)
            return Result.success(Unit)
        }
    }
}
