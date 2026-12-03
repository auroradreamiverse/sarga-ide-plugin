package aurora.dreamiverse.sarga.ide.contract.shared.contracts

import aurora.dreamiverse.sarga.ide.adapter.languageserver.SargaClientComposition
import aurora.dreamiverse.sarga.ide.integration.sarga.sdk.SargaSdkAdapter
import aurora.dreamiverse.sarga.ide.integration.sarga.sdk.SdkBindings
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

@EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
class BoundClientsIntegrationTest {
    @TempDir
    lateinit var sandbox: Path

    @Test
    @EnabledIfEnvironmentVariable(named = "SARGA_LOTUSRING_PROJECT", matches = ".+")
    fun keepsEditorClientCallsScopedToTheSelectedLotusRingTarget() {
        val root = Path.of(System.getenv("SARGA_LOTUSRING_PROJECT")).toRealPath()
        val target = target(root, ":lotus-ring-production", "storyboards")
        val source = SourceSnapshot(target, root.resolve("Review.sarga").toUri(), 1L, "val review = true\n")
        SargaClientComposition().use { composition ->
            val clients = value(composition.bindClients(target))
            assertEquals("project.stale", failure(clients.project.current(target.workspace)))
            assertEquals("sdk.unsupported", failure(clients.authoring.update(source)))
            assertEquals("local", value(clients.execution.destinations(target)).single().id)

            val boards = value(clients.creative.boards(target, null)).items
            val board = boards.first { view -> view.shots.any { it.media.isNotEmpty() } }
            val shot = board.shots.first { it.media.isNotEmpty() }
            val preview = value(clients.creative.shotPreview(board.board, shot.id, Duration.ZERO))
            assertEquals(shot.media.first(), preview.source)
            assertEquals(target, preview.source.target)

            val grant = ActionGrant(target.workspace, "testing.run", true, target.graphFingerprint, "check-preview")
            clients.verification.run(TestRunRequest(emptyList(), null, emptyList(), grant)).events().use { events ->
                assertEquals("testing.selection", failure(checkNotNull(events.toList().last().terminal)))
            }
            val local = value(clients.delivery.channels(target)).single { it.id == "local-package-review" }
            assertEquals(target, local.target)
        }
    }

    @Test
    fun retainsTheSdkConnectionUntilTheOwningWorkspaceIsClosed() {
        val sessions = SdkBindings()
        val target = target(sandbox, ":", "main")
        SargaSdkAdapter(sessions).use { adapter ->
            val bound = value(adapter.bind(target)).project
            val capabilities = value(bound.capabilities(target))

            bound.close(target.workspace)

            assertEquals(capabilities, value(bound.capabilities(target)))
            assertEquals(setOf(target.workspace to target.sdk), sessions.pinnedSdk.keys)
            adapter.close(target.workspace)
            assertTrue(sessions.pinnedSdk.isEmpty())
        }
    }

    private fun target(
        root: Path,
        module: String,
        name: String,
    ): TargetRef =
        TargetRef(
            WorkspaceRef("shared-client-review", root.toUri(), 1L),
            module,
            name,
            System.getenv("SARGA_SDK_EXECUTABLE"),
            "review-1",
            SourceDialect.KOTLIN,
        )

    private fun <T> value(result: Result<T>): T =
        when (result) {
            is Result.Success -> result.value
            is Result.Failure -> error(result.diagnostics.joinToString { it.message })
        }

    private fun failure(result: Result<*>): String = (result as Result.Failure).diagnostics.single().code
}
