package aurora.dreamiverse.sarga.ide.adapter.languageserver

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import org.eclipse.lsp4j.DidChangeWatchedFilesParams
import org.eclipse.lsp4j.FileChangeType
import org.eclipse.lsp4j.FileEvent
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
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
import java.nio.file.StandardOpenOption
import java.util.concurrent.TimeUnit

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
        val authored = studio.resolve("src/main/sarga/example/Main.sarga").toUri()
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
                assertTrue(workspace.navigationTargets().isEmpty())
                assertTrue(workspace.supports(exact, "gradle"))
                assertFalse(workspace.supports(other, "gradle"))
                assertFalse(workspace.supports(exact, "unreal.game.start"))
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
                assertNull(workspace.targetFor(authored))
                assertEquals(listOf(exact), workspace.targetsFor(authored, includeUnprepared = true).map { it.ref })
                assertFalse(workspace.supports(exact, "gradle"))
                assertTrue(workspace.navigationTargets().isEmpty())
            }
        }
    }

    @Test
    fun preservesTheRealGradleImportProgressAndResultInTheEditorReply() {
        val studio = scaffoldAuthoringProject(sandbox).toRealPath()
        SargaClientComposition().use { clients ->
            SargaWorkspaceService(clients.project) {}.use { workspaces ->
                val opened = value(workspaces.open(studio.toUri()))
                val grant = ActionGrant(opened.workspace, "gradle.import", true, "", "Review project import")
                val operation = clients.project.refresh(opened.workspace, grant)
                val editor = Editor()
                val token = "studio-project-import"
                WorkflowOperations(Runnable::run, { editor }, { true }).use { workflows ->
                    val completed =
                        workflows
                            .run(token, workspaces::accept) { Result.success(operation) }
                            .get(REVISION_TEST_SECONDS, TimeUnit.SECONDS)
                    val expected = operation.events().use { it.toList() }
                    val requests = List(expected.size) { editor.progress.next() }
                    val delivered =
                        requests.map { request ->
                            assertEquals(token, request.token.left)
                            request.value.right as WorkflowProgress<*>
                        }
                    val projected =
                        delivered.map { update ->
                            listOf(
                                update.operationId,
                                update.sequence,
                                update.stage,
                                update.phase,
                                update.progress,
                                update.outputs,
                                update.diagnostics,
                                update.snapshot,
                                update.elapsed,
                            )
                        }
                    val source =
                        expected.map { event ->
                            listOf(
                                event.operationId,
                                event.sequence,
                                event.stage,
                                event.phase,
                                event.progress,
                                event.outputs,
                                event.diagnostics,
                                event.snapshot,
                                event.elapsed,
                            )
                        }
                    assertEquals(source, projected)
                    assertEquals(operation.id, completed.operationId)
                    assertEquals(OperationPhase.COMPLETED, completed.phase)
                    val imported = checkNotNull(completed.value)
                    assertTrue(imported.targets.any { it.ref.target == "main" })
                    assertEquals(imported, value(workspaces.current(imported.workspace)))
                }
            }
        }
    }

    @Test
    fun waitsForAnExactTargetWhenSeveralTargetsOwnTheSameSourceDirectory() {
        val studio = scaffoldAuthoringProject(sandbox).toRealPath()
        Files.writeString(
            studio.resolve("build.gradle.kts"),
            """

            sarga.targets.register("lighting-preview") {
                kind.set(TargetKind.MODEL)
                providerClass.set("example.MainModel")
                sourceRoots.pair("reviewed-source", "src/main/sarga", "src/main/kotlin")
            }
            """.trimIndent().let {
                "\n$it\n"
            },
            StandardOpenOption.APPEND,
        )
        val authored = studio.resolve("src/main/sarga/example/Main.sarga")
        SargaClientComposition().use { clients ->
            val changes = mutableListOf<ProjectChange>()
            SargaWorkspaceService(clients.project, changes::add).use { workspaces ->
                val opened = value(workspaces.open(studio.toUri()))
                val graph = import(clients, opened.workspace)
                workspaces.accept(graph)
                val options = value(clients.project.forSource(graph.workspace, authored.toUri()))
                assertEquals(setOf("main", "lighting-preview"), options.map { it.ref.target }.toSet())
                assertNull(workspaces.targetFor(authored.toUri()))
                val exact = options.single { it.ref.target == "main" }.ref
                assertEquals(exact, value(workspaces.select(exact)).ref)
                assertEquals(exact, workspaces.targetFor(authored.toUri())?.ref)
                val notifications = changes.size
                val reopened = value(workspaces.open(studio.toUri()))
                assertEquals(exact, reopened.active)
                assertEquals(notifications, changes.size)
            }
        }
    }

    @Test
    fun clearsAnInvalidProjectAndRemovesItsDisconnectedWorkspaceAlias() {
        val studio = scaffoldAuthoringProject(sandbox).toRealPath()
        val alias = Files.createSymbolicLink(sandbox.resolve("studio-alias"), studio)
        val file = alias.resolve("src/main/sarga/example/Main.sarga").toUri()
        val remote = URI.create("file://remote-workstation/studio/")
        val settings = studio.resolve("gradle.properties")
        val properties = Files.readString(settings)
        Files.writeString(settings, "sarga.dialect=kotlin,java\n")
        SargaClientComposition().use { clients ->
            val changes = mutableListOf<ProjectChange>()
            SargaWorkspaceService(clients.project, changes::add).use { workspace ->
                assertEquals("workspace.root", code(workspace.open(remote)))
                assertInstanceOf(Result.Failure::class.java, workspace.open(alias.toUri()))
                assertNull(changes.last().project)
                assertTrue(changes.last().diagnostics.isNotEmpty())
                assertNull(workspace.targetFor(file))
                val notifications = changes.size
                val build = studio.resolve("build.gradle.kts")
                workspace.didChangeWatchedFiles(DidChangeWatchedFilesParams(listOf(event(build.toUri().toString()))))
                assertEquals(notifications, changes.size)

                Files.writeString(settings, properties)
                workspace.didChangeWatchedFiles(DidChangeWatchedFilesParams(listOf(event(settings.toUri().toString()))))
                val opened = checkNotNull(changes.last().project)
                assertTrue(opened.targets.isEmpty())
                Files.writeString(settings, "sarga.dialect=kotlin,java\n")
                workspace.didChangeWatchedFiles(DidChangeWatchedFilesParams(listOf(event(settings.toUri().toString()))))
                assertNull(changes.last().project)
                assertTrue(changes.last().diagnostics.isNotEmpty())
                assertEquals("workspace.revision", code(workspace.current(opened.workspace)))
                Files.writeString(settings, properties)
                workspace.didChangeWatchedFiles(DidChangeWatchedFilesParams(listOf(event(settings.toUri().toString()))))
                val reopened = checkNotNull(changes.last().project)
                assertEquals(studio.resolve("src/main/sarga/example/Main.sarga").toUri(), workspace.sourceUri(file))
                val aliasUri = alias.toUri()
                Files.delete(alias)
                assertEquals(file, workspace.sourceUri(file))
                workspace.remove(aliasUri)
                assertEquals(studio.toUri(), changes.last().root)
                assertNull(changes.last().project)
                assertEquals("workspace.revision", code(workspace.current(reopened.workspace)))
                workspace.remove(sandbox.resolve("unopened").toUri())
                assertEquals(sandbox.resolve("unopened").toUri(), changes.last().root)
                assertNull(changes.last().project)
            }
        }
    }

    @Test
    fun returnsNoTargetsFromAClosedProjectClientAndRebindsItsReopenedRoot() {
        val studio = scaffoldAuthoringProject(sandbox).toRealPath()
        val authored = studio.resolve("src/main/sarga/example/Main.sarga").toUri()
        SargaClientComposition().use { clients ->
            val changes = mutableListOf<ProjectChange>()
            SargaWorkspaceService(clients.project, changes::add).use { workspace ->
                val opened = value(workspace.open(studio.toUri()))
                val imported = import(clients, opened.workspace)
                workspace.accept(imported)
                assertTrue(workspace.targetsFor(authored).any { it.ref.target == "main" })
                clients.project.close(imported.workspace)
                assertTrue(workspace.targetsFor(authored).isEmpty())
                assertNull(workspace.targetFor(authored))
                val notifications = changes.size
                workspace.accept(imported)
                assertEquals(notifications, changes.size)
                val reopened = value(workspace.open(studio.toUri()))
                val refreshed = import(clients, reopened.workspace)
                workspace.accept(refreshed)
                assertTrue(workspace.targetsFor(authored).any { it.ref in refreshed.targets.map { row -> row.ref } })
                assertEquals(refreshed, value(workspace.current(refreshed.workspace)))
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
