package aurora.dreamiverse.sarga.ide.adapter.languageserver

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldPlan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldStarterQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import org.eclipse.lsp4j.InitializedParams
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

@EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
@EnabledIfEnvironmentVariable(named = "SARGA_HOME", matches = ".+")
class ProjectScaffoldingLanguageServerIntegrationTest {
    @TempDir
    lateinit var sandbox: Path

    @Test
    fun previewsAndCreatesTheReviewedSdkStarterThroughLanguageServer() {
        val studio = sandbox.toRealPath()
        session { server, _ ->
            await(server.initialize(initialize(studio)))
            server.initialized(InitializedParams())
            val workspace = value(await(server.openProject(OpenProject(studio.toUri())))).workspace
            val plan = previewProject(server, workspace)
            val approved =
                ActionGrant(workspace, "project.create", true, plan.fingerprint, "Create the reviewed studio")
            val destination = Path.of(plan.destination)
            assertTrue(Files.notExists(destination))
            val denied = await(server.createProject(Confirmed(plan, approved.copy(trusted = false))))
            assertNull(denied.value)
            assertEquals("scaffold.create", denied.diagnostics.single().code)
            assertTrue(Files.notExists(destination))

            val created = value(await(server.createProject(Confirmed(plan, approved))))
            assertEquals(plan.destination, created)
            assertTrue(Files.isExecutable(destination.resolve("gradlew")))
            val opened = value(await(server.openProject(OpenProject(created))))
            assertEquals(SourceDialect.KOTLIN, opened.dialect)
            val import = ActionGrant(opened.workspace, "gradle.import", true, "", "Import the new starter")
            val imported = value(await(server.refresh(WorkflowRequest(import))))
            val review = checkNotNull(plan.review)
            assertEquals(
                review.registrations
                    .single()
                    .targetIds
                    .toSet(),
                imported.targets.map { ":${it.ref.target}" }.toSet(),
            )
        }
    }

    private fun previewProject(
        server: TestServer,
        workspace: WorkspaceRef,
    ): ScaffoldPlan {
        val sdk = checkNotNull(System.getenv("SARGA_SDK_EXECUTABLE"))
        val query =
            ScaffoldStarterQuery(workspace, workspace.root, "project", sdk, SourceDialect.KOTLIN, listOf(":main"))
        val starter = value(await(server.projectStarters(query))).single { it.id == "model-test" }
        val request =
            ScaffoldRequest(
                workspace,
                workspace.root,
                "studio",
                "project",
                sdk,
                SourceDialect.KOTLIN,
                null,
                emptyList(),
                emptySet(),
                emptyList(),
                true,
                selectedStarter = starter,
            )
        val plan = value(await(server.previewProject(request)))
        val selected = checkNotNull(plan.review?.selection)
        assertEquals(starter, selected.starter)
        assertEquals(SourceDialect.KOTLIN, selected.dialect)
        return plan
    }

    private fun <T> await(reply: CompletableFuture<T>): T = reply.get(SCAFFOLD_RPC_TIMEOUT_SECONDS, TimeUnit.SECONDS)

    private fun <T> value(reply: WorkflowReply<T>): T =
        checkNotNull(reply.value) { reply.diagnostics.joinToString { "${it.code}: ${it.message}" } }
}

private const val SCAFFOLD_RPC_TIMEOUT_SECONDS = 120L
