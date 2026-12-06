package aurora.dreamiverse.sarga.ide.service.project.model

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CapabilitySet
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DeclaredProjectTargets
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
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.nio.file.Path

class WorkspaceModelsTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun keepsThePreparedSnapshotWhenPublishedEvidenceIsUnchanged() {
        val models = WorkspaceModels()
        val open = models.open(root.toUri(), SourceDialect.KOTLIN)
        val discovered = model(open.workspace, open.dialect).project.targets.last()
        val modules = mapOf(":game" to root.resolve("game").toUri())
        val initial = DeclaredProjectTargets("published", listOf(discovered), modules)
        val declared = models.publishDeclared(open.workspace, open.dialect, Result.success(initial)) as Result.Success
        assertEquals(listOf(discovered), declared.value.targets)
        models.select(discovered)

        val preparedWorkspace = open.workspace.copy(revision = 1)
        val prepared = (models.publish(open.workspace, model(preparedWorkspace, open.dialect)) as Result.Success).value
        val rebound = discovered.copy(ref = discovered.ref.copy(workspace = preparedWorkspace))
        val sameEvidence = Result.success(initial.copy(targets = listOf(rebound)))
        assertEquals(Result.success(prepared), models.publishDeclared(preparedWorkspace, open.dialect, sameEvidence))
        assertEquals(":game", prepared.active?.module)
        assertEquals(setOf(":art", ":game"), prepared.targets.map { it.ref.module }.toSet())
        assertEquals(modules, prepared.declaredModules)
    }

    @Test
    fun changedPublishedEvidenceRetainsTheSelectionAndRejectsLatePreparation() {
        val models = WorkspaceModels()
        val open = models.open(root.toUri(), SourceDialect.KOTLIN)
        val targets = model(open.workspace, open.dialect).project.targets
        val published = DeclaredProjectTargets("published", targets, emptyMap())
        models.publishDeclared(open.workspace, open.dialect, Result.success(published))
        models.select(targets.last())
        val changed = targets.last().copy(ref = targets.last().ref.copy(graphFingerprint = "course-shots-revised"))
        val revised = Result.success(published.copy(fingerprint = "published-revised", targets = listOf(changed)))
        val refreshed = (models.publishDeclared(open.workspace, open.dialect, revised) as Result.Success).value

        assertEquals(open.workspace.copy(revision = 1), refreshed.workspace)
        assertEquals(changed.ref.copy(workspace = refreshed.workspace), refreshed.active)
        assertInstanceOf(Result.Failure::class.java, models.read(open.workspace))
        val late = models.publish(open.workspace, model(refreshed.workspace, open.dialect))
        assertInstanceOf(Result.Failure::class.java, late)
        assertEquals(Result.success(refreshed), models.read(refreshed.workspace))
    }

    @Test
    fun changesRevisionWhenDeclarationsChangeWithoutTargets() {
        val models = WorkspaceModels()
        val open = models.open(root.toUri(), SourceDialect.KOTLIN)
        val modules = mapOf(":" to root.toUri())
        val original = Result.success(DeclaredProjectTargets("project-declaration", emptyList(), modules))
        val declared = open.copy(declaredModules = modules)
        assertEquals(Result.success(declared), models.publishDeclared(open.workspace, open.dialect, original))
        assertEquals(Result.success(declared), models.publishDeclared(open.workspace, open.dialect, original))

        val changed = Result.success(DeclaredProjectTargets("updated-declaration", emptyList(), modules))
        val refreshed = (models.publishDeclared(open.workspace, open.dialect, changed) as Result.Success).value
        assertEquals(open.workspace.copy(revision = 1), refreshed.workspace)
        assertTrue(refreshed.targets.isEmpty())
        assertEquals(modules, refreshed.declaredModules)
        assertNull(refreshed.active)
        assertInstanceOf(Result.Failure::class.java, models.read(open.workspace))
        assertEquals(Result.success(refreshed), models.publishDeclared(refreshed.workspace, refreshed.dialect, changed))
    }

    @Test
    fun invalidatesOnlyTheOldGradlePreparationWhenGradleInputsChange() {
        val models = WorkspaceModels()
        val initial = models.open(root.toUri(), SourceDialect.KOTLIN)
        val discovered = model(initial.workspace, initial.dialect).project.targets.last()
        val evidence = Result.success(DeclaredProjectTargets("published", listOf(discovered), emptyMap()))
        models.publishDeclared(initial.workspace, initial.dialect, evidence)
        models.select(discovered)

        val republished =
            models.publishDeclared(
                initial.workspace,
                initial.dialect,
                evidence,
                gradleInputsChanged = true,
            )

        val next = (republished as Result.Success).value
        assertEquals(initial.workspace.copy(revision = 1), next.workspace)
        assertEquals(discovered.ref.copy(workspace = next.workspace), next.active)
        val stale = models.publishDeclared(initial.workspace, initial.dialect, evidence) as Result.Failure
        assertEquals("project.stale", stale.diagnostics.single().code)
        assertEquals(Result.success(next), models.read(next.workspace))
    }

    @ParameterizedTest
    @ValueSource(strings = ["workspace", "dialect"])
    fun rejectsPublishedFactsThatCouldSelectATargetFromAnotherContext(dimension: String) {
        val models = WorkspaceModels()
        val initial = models.open(root.toUri(), SourceDialect.KOTLIN)
        val target = model(initial.workspace, initial.dialect).project.targets.last()
        val stale =
            if (dimension == "workspace") {
                target.ref.copy(workspace = initial.workspace.copy(revision = 3))
            } else {
                target.ref.copy(dialect = SourceDialect.JAVA)
            }
        val discovery =
            Result.success(
                DeclaredProjectTargets("published", listOf(target.copy(ref = stale)), emptyMap()),
            )

        val denied = models.publishDeclared(initial.workspace, initial.dialect, discovery) as Result.Failure

        assertEquals("project.declaration-mismatch", denied.diagnostics.single().code)
        assertEquals(Result.success(initial), models.read(initial.workspace))
    }

    @Test
    fun retainsBothThePreparedTargetAndASeparatePublishedTargetInTheSameDialect() {
        val models = WorkspaceModels()
        val initial = models.open(root.toUri(), SourceDialect.KOTLIN)
        val game = model(initial.workspace, initial.dialect).project.targets.last()
        val published = game.copy(ref = game.ref.copy(target = "review"))
        val evidence = Result.success(DeclaredProjectTargets("published", listOf(published), emptyMap()))
        models.publishDeclared(initial.workspace, initial.dialect, evidence)
        models.select(published)
        val prepared = model(initial.workspace.copy(revision = 1), initial.dialect)

        val next = (models.publish(initial.workspace, prepared) as Result.Success).value

        assertEquals(
            prepared.project.targets.map {
                it.ref
            } + published.ref.copy(workspace = next.workspace),
            next.targets.map { it.ref },
        )
        assertEquals(published.ref.copy(workspace = next.workspace), next.active)
    }

    @Test
    fun keepsTheCurrentRevisionWhenAGradleInputChangesWithoutPublishedDeclarations() {
        val models = WorkspaceModels()
        val initial = models.open(root.toUri(), SourceDialect.KOTLIN)
        val missing = projectFailure("PROJECT_DECLARATIONS_REQUIRED", "Publish the project declarations.")
        val opened = models.publishDeclared(initial.workspace, initial.dialect, missing)
        val repeated = models.publishDeclared(initial.workspace, initial.dialect, missing, gradleInputsChanged = true)

        assertEquals(opened, repeated)
        val snapshot = (repeated as Result.Success).value
        assertEquals(initial.workspace, snapshot.workspace)
        assertEquals(missing.diagnostics, snapshot.problems)
    }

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
