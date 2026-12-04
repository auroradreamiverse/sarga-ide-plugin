package aurora.dreamiverse.sarga.ide.service.project.model

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CapabilitySet
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.GradleBuildModel
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetModel
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

class WorkspaceModelsTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun `a settings refresh keeps a surviving selection with the new dialect and invalidates the old ref`() {
        val models = WorkspaceModels()
        val open = models.open(root.toUri(), SourceDialect.KOTLIN)
        val kotlin = model(open.workspace.copy(revision = 1), SourceDialect.KOTLIN)
        val imported = (models.publish(open.workspace, kotlin) as Result.Success).value
        val selected = imported.targets.last()
        assertInstanceOf(Result.Success::class.java, models.select(selected))

        val java = model(imported.workspace.copy(revision = 2), SourceDialect.JAVA)
        val refreshed = (models.publish(imported.workspace, java) as Result.Success).value
        assertEquals(java.project.targets.last().ref, refreshed.active)
        assertEquals(SourceDialect.JAVA, refreshed.targets.last().ref.dialect)
        assertInstanceOf(Result.Failure::class.java, models.select(selected))
        assertInstanceOf(Result.Failure::class.java, models.read(imported.workspace))
    }

    @Test
    fun `failed and cross-workspace refreshes retain the imported revision`() {
        val models = WorkspaceModels()
        val open = models.open(root.toUri(), SourceDialect.KOTLIN)
        val wrong = model(open.workspace.copy(id = "different", revision = 1), SourceDialect.KOTLIN)
        assertInstanceOf(Result.Failure::class.java, models.publish(open.workspace, wrong))

        models.report(open.workspace, projectFailure("gradle.failed", "Bad settings"))
        val retained = (models.read(open.workspace) as Result.Success).value
        assertEquals(open.workspace, retained.workspace)
        assertEquals("Showing project revision 0. Bad settings", retained.problems.single().message)

        models.discard(open.workspace)
        val reopened = models.open(root.toUri(), SourceDialect.JAVA)
        assertNotEquals(open.workspace.id, reopened.workspace.id)
        assertNull(models.discard(open.workspace))
        assertEquals(reopened, models.find(root.toUri()))
    }

    @Test
    fun usesTheRemainingGradleTargetWhenThePreviousSelectionWasRemoved() {
        val models = WorkspaceModels()
        val open = models.open(root.toUri(), SourceDialect.KOTLIN)
        val original = model(open.workspace.copy(revision = 1), SourceDialect.KOTLIN)
        val imported = (models.publish(open.workspace, original) as Result.Success).value
        models.select(imported.targets.last())

        val updated = model(imported.workspace.copy(revision = 2), SourceDialect.KOTLIN)
        val remaining = updated.project.targets.first()
        val selected = updated.project.copy(targets = listOf(remaining), active = remaining.ref)
        val refreshed = (models.publish(imported.workspace, updated.copy(project = selected)) as Result.Success).value
        assertEquals(remaining.ref, refreshed.active)
        assertInstanceOf(Result.Failure::class.java, models.publish(imported.workspace, updated))

        models.report(refreshed.workspace, projectFailure("gradle.failed", "Bad settings"))
        models.report(refreshed.workspace, projectFailure("gradle.failed", "Missing wrapper"))
        val reported = (models.read(refreshed.workspace) as Result.Success).value
        assertEquals("Showing project revision 2. Missing wrapper", reported.problems.single().message)
    }

    private fun model(workspace: WorkspaceRef, dialect: SourceDialect): GradleBuildModel {
        val targets = listOf("art", "game").map { name ->
            val ref = TargetRef(workspace, ":$name", "main", "sarga", "graph-${workspace.revision}", dialect)
            TargetModel(ref, emptyList(), emptyList(), emptyList(), emptyList(), CapabilitySet(setOf("gradle"), emptyMap(), ""))
        }
        return GradleBuildModel(ProjectSnapshot(workspace, dialect, targets, null, emptyList()), emptyList(), emptyList())
    }
}
