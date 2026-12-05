package aurora.dreamiverse.sarga.ide.adapter.languageserver

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import org.eclipse.lsp4j.InitializedParams
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

@EnabledIfEnvironmentVariable(named = "SARGA_LSP_LOTUS_PROJECT", matches = ".+")
@EnabledIfEnvironmentVariable(named = "SARGA_HOME", matches = ".+")
@Timeout(PROJECT_STORYBOARD_TIMEOUT_SECONDS)
class ProjectStoryboardLanguageServerIntegrationTest {
    @Test
    fun pagesBothLotusRingStoryboardModulesAndReopensTheExactProductionShot() {
        val lotus = Path.of(checkNotNull(System.getenv("SARGA_LSP_LOTUS_PROJECT"))).toRealPath()
        session { server, _ ->
            server.initialize(initialize(lotus)).get(PROJECT_STORYBOARD_INIT_SECONDS, TimeUnit.SECONDS)
            server.initialized(InitializedParams())
            val graph = value(server.openProject(OpenProject(lotus.toUri())))
            val design = graph.selected(":art-a01-lotus-ring-design", "storyboards")
            val production = graph.selected(":lotus-ring-production", "storyboards")
            val designBoard = value(server.storyboards(BoardList(design))).items.single()
            val productionBoard = value(server.storyboards(BoardList(production))).items.single()
            val query = ProjectViewQuery(graph.workspace)

            val first = value(server.projectStoryboards(query))
            assertEquals(listOf(designBoard), first.items)
            val continued = query.copy(cursor = checkNotNull(first.next))
            val invalidFilter = continued.copy(target = production)
            assertEquals("project.view-cursor", failure(server.projectResults(continued)))
            assertEquals("project.view-cursor", failure(server.projectStoryboards(invalidFilter)))
            val second = value(server.projectStoryboards(continued))
            assertEquals(first.revision, second.revision)
            assertEquals(listOf(productionBoard), second.items)
            assertEquals("project.view-cursor", failure(server.projectStoryboards(continued)))

            val productionOnly = value(server.projectStoryboards(query.copy(target = production)))
            assertEquals(listOf(productionBoard), productionOnly.items)
            assertNull(productionOnly.next)
            val view = value(server.storyboard(second.items.single().board))
            assertEquals(production, view.board.target)
            val group = view.groups.single { it.id == "product-010-hero" }
            assertEquals(listOf("entry-c9a05"), group.entries)
            val shot = value(server.shot(ShotSelection(view.board, group.entries.single())))
            val preview = value(server.shotPreview(ShotPreview(view.board, shot.id, Duration.ZERO)))
            assertEquals(shot.media.single(), preview.source)
            assertEquals(view.board.identity, preview.metadata["boardRevision"])

            val previous = query.copy(workspace = graph.workspace.copy(revision = graph.workspace.revision - 1))
            assertEquals("workspace.revision", failure(server.projectStoryboards(previous)))
        }
    }

    private fun ProjectSnapshot.selected(
        module: String,
        target: String,
    ): TargetRef = targets.single { it.ref.module == module && it.ref.target == target }.ref

    private fun <T> value(response: CompletableFuture<WorkflowReply<T>>): T {
        val reply = response.get(PROJECT_STORYBOARD_REQUEST_SECONDS, TimeUnit.SECONDS)
        return checkNotNull(reply.value) { reply.diagnostics.joinToString { "${it.code}: ${it.message}" } }
    }

    private fun failure(response: CompletableFuture<out WorkflowReply<*>>): String {
        val reply = response.get(PROJECT_STORYBOARD_REQUEST_SECONDS, TimeUnit.SECONDS)
        assertNull(reply.value)
        return reply.diagnostics.single().code
    }
}

private const val PROJECT_STORYBOARD_TIMEOUT_SECONDS = 180L
private const val PROJECT_STORYBOARD_INIT_SECONDS = 60L
private const val PROJECT_STORYBOARD_REQUEST_SECONDS = 45L
