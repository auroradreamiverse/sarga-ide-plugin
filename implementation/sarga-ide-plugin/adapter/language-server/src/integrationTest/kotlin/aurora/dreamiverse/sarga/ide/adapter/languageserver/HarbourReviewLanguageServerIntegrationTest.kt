package aurora.dreamiverse.sarga.ide.adapter.languageserver

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardActionQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardProductionRequest
import org.eclipse.lsp4j.InitializedParams
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

@EnabledIfEnvironmentVariable(named = "SARGA_LSP_HARBOUR_PROJECT", matches = ".+")
@EnabledIfEnvironmentVariable(named = "SARGA_HOME", matches = ".+")
@Timeout(HARBOUR_WORKFLOW_TIMEOUT_SECONDS)
class HarbourReviewLanguageServerIntegrationTest {
    @Test
    fun listsTheExactHarbourProductionActionAndRefusesChangedApproval() {
        val root = Path.of(checkNotNull(System.getenv("SARGA_LSP_HARBOUR_PROJECT"))).toRealPath()
        session { server, editor ->
            await(server.initialize(initialize(root)))
            server.initialized(InitializedParams())
            val workspace = checkNotNull(editor.changes.next().project).workspace
            val approval = ActionGrant(workspace, "gradle.import", true, "", "Review the Harbour production model")
            val imported = value(await(server.refresh(WorkflowRequest(approval))))
            val target = imported.targets.single { it.ref.target == "main" }.ref
            val board = value(await(server.storyboards(BoardList(target)))).items.single().board
            val actions = value(await(server.storyboardActions(StoryboardActionQuery(board))))
            val arrival = actions.single { it.id == "harbour-arrival" }
            assertEquals(board.identity, arrival.boardRevision)
            assertEquals("installed", arrival.profile)
            val grant =
                ActionGrant(target.workspace, "storyboard.run", true, target.graphFingerprint, "Review Harbour arrival")
            val selected = StoryboardProductionRequest(board, arrival, grant)

            val untrusted = selected.copy(grant = grant.copy(trusted = false))
            verifyFailure("storyboard.unapproved", await(server.produceStoryboard(WorkflowRequest(untrusted))))
            val changedAction = selected.copy(action = arrival.copy(boardRevision = "previous-board"))
            verifyFailure(
                "storyboard.action-selection",
                await(server.produceStoryboard(WorkflowRequest(changedAction))),
            )
            val implicit = WorkflowRequest(Confirmed(board, grant))
            verifyFailure("storyboard.action-required", await(server.runStoryboard(implicit)))
        }
    }

    private fun <T> await(reply: CompletableFuture<T>): T = reply.get(HARBOUR_RPC_TIMEOUT_SECONDS, TimeUnit.SECONDS)

    private fun <T> value(reply: WorkflowReply<T>): T =
        checkNotNull(reply.value) { reply.diagnostics.joinToString { "${it.code}: ${it.message}" } }

    private fun verifyFailure(
        code: String,
        reply: WorkflowReply<*>,
    ) {
        assertNull(reply.value)
        assertEquals(code, reply.diagnostics.single().code)
    }
}

private const val HARBOUR_WORKFLOW_TIMEOUT_SECONDS = 300L
private const val HARBOUR_RPC_TIMEOUT_SECONDS = 240L
