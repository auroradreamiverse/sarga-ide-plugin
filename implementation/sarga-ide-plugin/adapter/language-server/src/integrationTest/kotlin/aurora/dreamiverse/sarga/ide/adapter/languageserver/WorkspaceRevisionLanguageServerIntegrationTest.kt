package aurora.dreamiverse.sarga.ide.adapter.languageserver

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import org.eclipse.lsp4j.DidChangeWatchedFilesParams
import org.eclipse.lsp4j.FileChangeType
import org.eclipse.lsp4j.FileEvent
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path

@EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
@EnabledIfEnvironmentVariable(named = "SARGA_HOME", matches = ".+")
@Timeout(REVISION_TEST_SECONDS)
class WorkspaceRevisionLanguageServerIntegrationTest {
    @TempDir
    lateinit var sandbox: Path

    @Test
    fun keepsTheNewerGradleGraphWhenEarlierResultsArriveAfterIt() {
        val studio = scaffoldAuthoringProject(sandbox).toRealPath()
        SargaClientComposition().use { clients ->
            val changes = mutableListOf<ProjectChange>()
            SargaWorkspaceService(clients.project, changes::add).use { workspace ->
                val opened = value(workspace.open(studio.toUri()))
                val first = import(clients, opened.workspace)
                workspace.accept(first)
                val selected = first.targets.single { it.ref.target == "main" }.ref
                val second = import(clients, first.workspace)
                assertEquals("project.stale", code(workspace.requireTarget(selected)))
                workspace.accept(second)
                val notifications = changes.size
                workspace.accept(first)
                assertEquals(notifications, changes.size)
                assertEquals(second, value(workspace.current(second.workspace)))
                assertEquals("workspace.revision", code(workspace.requireTarget(selected)))

                workspace.remove(studio.toUri())
                workspace.accept(second)
                assertNull(changes.last().project)
                assertEquals("workspace.revision", code(workspace.current(second.workspace)))
                val reopened = value(workspace.open(studio.toUri()))
                assertNotEquals(second.workspace.id, reopened.workspace.id)
                workspace.accept(second)
                assertEquals(reopened, value(workspace.current(reopened.workspace)))
            }
        }
    }

    @Test
    fun rejectsNonlocalRootsAndOnlyInvalidatesTheWorkspaceOwningTheChangedFile() {
        val studio = scaffoldAuthoringProject(sandbox).toRealPath()
        val elsewhere = Files.createDirectory(sandbox.resolve("outside-studio"))
        val remote = URI.create("vscode-remote://workspace/studio/Main.sarga")
        SargaClientComposition().use { clients ->
            val changes = mutableListOf<ProjectChange>()
            SargaWorkspaceService(clients.project, changes::add).use { workspace ->
                assertEquals("workspace.root", code(workspace.open(remote)))
                val original = value(workspace.open(studio.toUri()))
                val graph = import(clients, original.workspace)
                workspace.accept(graph)
                val exact = graph.targets.single { it.ref.target == "main" }.ref
                val other = exact.copy(target = "missing")
                assertEquals("workspace.target", code(workspace.select(other)))
                assertNull(workspace.targetFor(remote))
                assertNull(workspace.targetFor(elsewhere.resolve("Main.sarga").toUri()))
                assertEquals(remote, workspace.sourceUri(remote))
                workspace.remove(remote)
                val notifications = changes.size
                val ignored =
                    listOf(
                        event(remote.toString()),
                        event("file:%"),
                        event(elsewhere.resolve("build.gradle.kts").toUri().toString()),
                        event(studio.resolve("notes.md").toUri().toString()),
                    )
                workspace.didChangeWatchedFiles(DidChangeWatchedFilesParams(ignored))
                assertEquals(notifications, changes.size)
                assertEquals(exact, value(workspace.requireTarget(exact)).ref)
                val settings = studio.resolve("settings.gradle.kts")
                Files.delete(settings)
                workspace.didChangeWatchedFiles(DidChangeWatchedFilesParams(listOf(event(settings.toUri().toString()))))
                assertTrue(changes.last().needsImport)
                assertEquals("workspace.graph-changed", code(workspace.requireTarget(exact)))
                assertNull(workspace.targetFor(studio.resolve("src/main/sarga/example/Main.sarga").toUri()))
            }
        }
    }

    private fun import(
        clients: SargaClientComposition,
        workspace: WorkspaceRef,
    ): ProjectSnapshot {
        val grant = ActionGrant(workspace, "gradle.import", true, "", "Review the updated studio graph")
        val operation = clients.project.refresh(workspace, grant)
        return operation.events().use { value(checkNotNull(it.toList().last().terminal)) }
    }

    private fun event(uri: String): FileEvent = FileEvent(uri, FileChangeType.Changed)

    private fun code(result: Result<*>): String =
        assertInstanceOf(Result.Failure::class.java, result).diagnostics.single().code

    private fun <T> value(result: Result<T>): T =
        when (result) {
            is Result.Success -> result.value
            is Result.Failure -> error(result.diagnostics.joinToString { "${it.code}: ${it.message}" })
        }
}

private const val REVISION_TEST_SECONDS = 120L
