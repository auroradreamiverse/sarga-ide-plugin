package aurora.dreamiverse.sarga.ide.integration.gradle

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.GradleTaskRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

class GradleTaskSelectionIntegrationTest {
    @TempDir
    lateinit var root: Path

    @BeforeEach
    fun writeMultiTargetBuild() {
        Files.writeString(root.resolve("settings.gradle.kts"), "rootProject.name = \"review\"\ninclude(\":assets\")\n")
        Files.writeString(
            root.resolve("build.gradle.kts"),
            """
            tasks.register("sargaCompile__main")
            tasks.register("sargaCompile__review")
            tasks.register("sargaCompile__")
            tasks.register("sargaTest__review")
            tasks.register("verifyPreview")
            """.trimIndent(),
        )
        val child = Files.createDirectory(root.resolve("assets"))
        Files.writeString(child.resolve("build.gradle.kts"), "tasks.register(\"verifyAssets\")")
    }

    @Test
    fun limitsTaskSelectionToTheImportedTargetAndModule() {
        GradleAdapter().use { adapter ->
            val workspace = workspace()
            val grant = ActionGrant(workspace, "gradle.import", true, "", "reviewed import")
            val model = value(terminal(adapter.readModel(workspace, grant)))
            assertEquals(listOf("main", "review"), model.project.targets.map { it.ref.target })
            val review = model.project.targets.single { it.ref.target == "review" }
            assertEquals(listOf(root.toRealPath().resolve("src/test/sarga").toUri()), review.sources)
            val target =
                model.project.targets
                    .single { it.ref.target == "main" }
                    .ref
            val paths = value(adapter.taskPaths(target))
            val compile = request(target, ":sargaCompile__main")

            assertTrue(":verifyPreview" in paths)
            assertTrue(":assets:verifyAssets" !in paths)
            assertEquals(Result.Success(Unit), adapter.validateTask(compile))
            assertEquals(Result.Success(Unit), adapter.validateTask(request(target, ":verifyPreview")))
            assertRejected("gradle.stale-task", adapter.validateTask(request(target, ":missing")))
            assertRejected("gradle.stale-task", adapter.validateTask(request(target, ":assets:verifyAssets")))
            assertRejected("gradle.target-task", adapter.validateTask(request(target, ":sargaCompile__review")))
            val staleFingerprint = compile.grant.copy(selectionFingerprint = "different-graph")
            assertRejected("gradle.stale-task", adapter.validateTask(compile.copy(grant = staleFingerprint)))
            assertRejected("gradle.stale-task", adapter.taskPaths(target.copy(graphFingerprint = "different-graph")))
        }
    }

    @Test
    fun rejectsApprovalsThatDoNotMatchTheExactWorkspaceAndAction() {
        GradleAdapter().use { adapter ->
            val target = importedTarget(adapter, workspace())
            val plan = request(target, ":verifyPreview")
            val grant = plan.grant
            val changedWorkspace = target.workspace.copy(revision = target.workspace.revision - 1)
            val cancelledApprovals =
                listOf(
                    grant.copy(trusted = false),
                    grant.copy(workspace = changedWorkspace),
                    grant.copy(action = ":verifyAssets"),
                    grant.copy(confirmation = " "),
                )
            for (invalid in cancelledApprovals) {
                val denied = plan.copy(grant = invalid)
                assertRejected("gradle.unapproved", adapter.validateTask(denied))
                assertRejected("gradle.unapproved", terminal(adapter.invoke(denied)))
            }
        }
    }

    @Test
    fun validatesTheBuildTargetActionApprovalAndProfileTogether() {
        GradleAdapter().use { adapter ->
            val target = importedTarget(adapter, workspace())
            val task = request(target, ":sargaCompile__main")
            val build =
                BuildRequest(
                    target,
                    "main",
                    "preview",
                    "jvm",
                    "any",
                    null,
                    task.taskPath,
                    task.grant,
                )
            assertEquals(Result.Success(Unit), adapter.validateTask(task.copy(build = build)))
            val alternatives =
                listOf(
                    build.copy(target = target.copy(target = "review")),
                    build.copy(action = ":verifyPreview"),
                    build.copy(grant = build.grant.copy(confirmation = "different-approval")),
                    build.copy(profile = "undeclared-profile"),
                )
            for (invalid in alternatives) {
                assertRejected("gradle.build-selection", adapter.validateTask(task.copy(build = invalid)))
            }
        }
    }

    @Test
    fun retainsCurrentTargetsAfterAnOlderImportAndReleasesTheWorkspaceConnection() {
        val connections = GradleConnections()
        GradleAdapter(connections).use { adapter ->
            assertTrue(connections.roots.isEmpty())
            val initial = importedTarget(adapter, workspace())
            val updated = importedTarget(adapter, initial.workspace.copy(revision = initial.workspace.revision + 1))
            importedTarget(adapter, initial.workspace)

            assertEquals(setOf(updated.workspace.root), connections.roots)
            assertTrue(":verifyPreview" in value(adapter.taskPaths(updated)))
            assertRejected("gradle.stale-task", adapter.taskPaths(initial))
            val approved = request(updated, ":verifyPreview")
            adapter.close(updated.workspace)
            adapter.close(updated.workspace)
            assertTrue(connections.roots.isEmpty())
            assertRejected("gradle.not-imported", adapter.taskPaths(updated))
            assertRejected("gradle.not-imported", adapter.validateTask(approved))
            assertRejected("gradle.stale-task", terminal(adapter.invoke(approved)))
            assertRejected("gradle.stale-task", adapter.taskPaths(updated))
            val reopened = importedTarget(adapter, updated.workspace)
            assertEquals(updated, reopened)
        }
        assertTrue(connections.roots.isEmpty())
    }

    private fun workspace(): WorkspaceRef = WorkspaceRef("review", root.toRealPath().toUri(), 1L)

    private fun importedTarget(
        adapter: GradleAdapter,
        workspace: WorkspaceRef,
    ): TargetRef {
        val grant = ActionGrant(workspace, "gradle.import", true, "", "reviewed import")
        val model = value(terminal(adapter.readModel(workspace, grant)))
        return model.project.targets
            .single { it.ref.target == "main" }
            .ref
    }

    private fun request(
        target: TargetRef,
        task: String,
    ): GradleTaskRequest =
        GradleTaskRequest(
            target,
            task,
            emptyList(),
            ActionGrant(target.workspace, task, true, target.graphFingerprint, "reviewed task"),
        )

    private fun <T> terminal(operation: Operation<T>): Result<T> =
        operation.events().use { checkNotNull(it.toList().last().terminal) }

    private fun <T> value(result: Result<T>): T =
        when (result) {
            is Result.Success -> result.value
            is Result.Failure -> error(result.diagnostics.joinToString { it.message })
        }

    private fun assertRejected(
        code: String,
        result: Result<*>,
    ) = assertEquals(code, (result as Result.Failure).diagnostics.single().code)
}
