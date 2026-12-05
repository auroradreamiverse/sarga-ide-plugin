package aurora.dreamiverse.sarga.ide.adapter.languageserver

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import org.eclipse.lsp4j.DidChangeWatchedFilesParams
import org.eclipse.lsp4j.DidChangeWorkspaceFoldersParams
import org.eclipse.lsp4j.FileChangeType
import org.eclipse.lsp4j.FileEvent
import org.eclipse.lsp4j.WorkspaceFolder
import org.eclipse.lsp4j.WorkspaceFoldersChangeEvent
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.APPEND

@EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
class WorkspaceDiscoveryLanguageServerIntegrationTest {
    @TempDir
    lateinit var sandbox: Path

    @Test
    fun usesTheNearestPublishedProjectAndRefreshesItsDependencyInputs() {
        val outer = publishedProject(sandbox, SourceDialect.KOTLIN)
        val inner = publishedProject(Files.createDirectories(outer.resolve("src/main/sarga/tools")), SourceDialect.JAVA)
        val outerSource = outer.resolve("src/main/sarga/example/Main.sarga").toUri()
        val innerSource = inner.resolve("src/main/sarga/example/Main.sarga").toUri()
        val changes = mutableListOf<ProjectChange>()

        SargaClientComposition().use { clients ->
            SargaWorkspaceService(clients.project, changes::add).use { workspace ->
                workspace.discover(sandbox.toUri())
                assertEquals(setOf(outer.toUri(), inner.toUri()), changes.map { it.root }.toSet())
                val parent = checkNotNull(workspace.targetFor(outerSource)).ref
                val child = checkNotNull(workspace.targetFor(innerSource)).ref
                assertEquals(outer.toUri(), parent.workspace.root)
                assertEquals(inner.toUri(), child.workspace.root)
                assertEquals(SourceDialect.KOTLIN, parent.dialect)
                assertEquals(SourceDialect.JAVA, child.dialect)
                assertFalse(Files.exists(outer.resolve(".gradle")))
                assertFalse(Files.exists(inner.resolve(".gradle")))

                val dependency =
                    Files.writeString(
                        Files.createDirectories(inner.resolve("gradle")).resolve("libs.versions.toml"),
                        "[versions]\nscene = \"1.1.0\"\n",
                    )
                workspace.didChangeWatchedFiles(watched(dependency))
                val refreshed = checkNotNull(workspace.targetFor(innerSource)).ref
                assertEquals(child.workspace.revision + 1, refreshed.workspace.revision)
                assertEquals(inner.toUri(), changes.last().root)
                assertFalse(changes.last().needsImport)
                assertEquals(parent, workspace.targetFor(outerSource)?.ref)
                assertTrue(workspace.requireTarget(child) is Result.Failure)
                assertFalse(Files.exists(inner.resolve(".gradle")))
            }
        }
    }

    @Test
    fun discoversNewPublishedRootsAndReleasesOnlyUncoveredProjects() {
        val first = Files.createDirectory(sandbox.resolve("first"))
        val second = Files.createDirectory(sandbox.resolve("second"))
        val firstProject = publishedProject(first, SourceDialect.KOTLIN)
        val changes = mutableListOf<ProjectChange>()

        SargaClientComposition().use { clients ->
            SargaWorkspaceService(clients.project, changes::add).use { workspace ->
                workspace.discover(first.toUri())
                workspace.discover(second.toUri())
                assertEquals(listOf(firstProject.toUri()), changes.map { it.root })
                val existing = checkNotNull(changes.single().project)
                val added = publishedProject(second, SourceDialect.JAVA)
                val declaration = added.resolve("sarga.project.json")
                workspace.didChangeWatchedFiles(watched(declaration, FileChangeType.Created))
                val discovered = checkNotNull(changes.last().project)
                assertEquals(added.toUri(), discovered.workspace.root)
                assertEquals(SourceDialect.JAVA, discovered.dialect)

                Files.writeString(declaration, "\n", APPEND)
                workspace.didChangeWatchedFiles(watched(declaration))
                val updated = checkNotNull(changes.last().project)
                assertEquals(discovered.workspace.revision + 1, updated.workspace.revision)
                assertEquals(Result.Success(existing), workspace.current(existing.workspace))

                val retainedTarget = checkNotNull(updated.targets.singleOrNull()).ref
                assertTrue(workspace.select(retainedTarget) is Result.Success)
                workspace.didChangeWorkspaceFolders(
                    DidChangeWorkspaceFoldersParams(
                        WorkspaceFoldersChangeEvent(
                            listOf(WorkspaceFolder(added.toUri().toString(), added.name())),
                            listOf(first, second).map { WorkspaceFolder(it.toUri().toString(), it.name()) },
                        ),
                    ),
                )
                assertEquals(firstProject.toUri(), changes.last().root)
                assertNull(changes.last().project)
                assertTrue(workspace.current(existing.workspace) is Result.Failure)
                val retained = workspace.current(updated.workspace) as Result.Success
                assertEquals(retainedTarget, retained.value.active)

                workspace.didChangeWorkspaceFolders(removed(added))
                assertEquals(added.toUri(), changes.last().root)
                assertNull(changes.last().project)
                assertTrue(workspace.current(updated.workspace) is Result.Failure)
            }
        }
    }

    private fun publishedProject(
        parent: Path,
        dialect: SourceDialect,
    ): Path {
        val project = scaffoldAuthoringProject(parent).toRealPath()
        val properties = project.resolve("gradle.properties")
        Files.writeString(properties, "\nsarga.dialect=${dialect.id}\n", APPEND)
        Files.writeString(
            project.resolve("sarga.project.json"),
            """
            {
              "schemaVersion": 1,
              "projects": [{"projectPath":":","directory":""}],
              "targets": [{
                "id": ":main",
                "kind": "MODEL",
                "providerClass": "example.MainModel",
                "sourceRoots": [{"id":"main","sargaRoot":"src/main/sarga","kotlinRoot":"src/main/kotlin"}]
              }]
            }
            """.trimIndent(),
        )
        return project
    }

    private fun watched(
        path: Path,
        type: FileChangeType = FileChangeType.Changed,
    ): DidChangeWatchedFilesParams = DidChangeWatchedFilesParams(listOf(FileEvent(path.toUri().toString(), type)))

    private fun removed(vararg folders: Path): DidChangeWorkspaceFoldersParams =
        DidChangeWorkspaceFoldersParams(
            WorkspaceFoldersChangeEvent(emptyList(), folders.map { WorkspaceFolder(it.toUri().toString(), it.name()) }),
        )

    private fun Path.name(): String = fileName.toString()
}
