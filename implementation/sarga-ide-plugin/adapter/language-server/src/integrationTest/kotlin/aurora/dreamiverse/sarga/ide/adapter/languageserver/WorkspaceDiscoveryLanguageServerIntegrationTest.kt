package aurora.dreamiverse.sarga.ide.adapter.languageserver

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import org.eclipse.lsp4j.CallHierarchyCapabilities
import org.eclipse.lsp4j.DiagnosticSeverity
import org.eclipse.lsp4j.DidChangeWatchedFilesParams
import org.eclipse.lsp4j.DidChangeWorkspaceFoldersParams
import org.eclipse.lsp4j.DidOpenTextDocumentParams
import org.eclipse.lsp4j.FileChangeType
import org.eclipse.lsp4j.FileEvent
import org.eclipse.lsp4j.InitializedParams
import org.eclipse.lsp4j.SymbolCapabilities
import org.eclipse.lsp4j.TextDocumentClientCapabilities
import org.eclipse.lsp4j.TextDocumentItem
import org.eclipse.lsp4j.TypeHierarchyCapabilities
import org.eclipse.lsp4j.WorkspaceFolder
import org.eclipse.lsp4j.WorkspaceFoldersChangeEvent
import org.eclipse.lsp4j.WorkspaceSymbolParams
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
import java.util.concurrent.TimeUnit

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

    @Test
    fun onlyRebindsAMovedWorkspaceAliasAfterEditorDiscovery() {
        val first = publishedProject(Files.createDirectory(sandbox.resolve("animation")), SourceDialect.KOTLIN)
        val second = publishedProject(Files.createDirectory(sandbox.resolve("game")), SourceDialect.JAVA)
        val alias = Files.createSymbolicLink(sandbox.resolve("workspace"), first)
        val relativeSource = "src/main/sarga/example/Main.sarga"
        val linked = alias.resolve(relativeSource).toUri()
        val secondSource = second.resolve(relativeSource).toUri()
        val events = mutableListOf<ProjectChange>()

        SargaClientComposition().use { clients ->
            SargaWorkspaceService(clients.project, events::add).use { workspace ->
                workspace.discover(alias.toUri())
                val initial = checkNotNull(events.single().project)
                assertEquals(first.resolve(relativeSource).toUri(), workspace.sourceUri(linked))
                assertEquals(SourceDialect.KOTLIN, workspace.targetFor(linked)?.ref?.dialect)
                Files.delete(alias)
                Files.createSymbolicLink(alias, second)
                assertEquals(linked, workspace.sourceUri(linked))
                assertNull(workspace.targetFor(linked))

                workspace.discover(second.toUri())
                val game = checkNotNull(events.last().project)
                workspace.didChangeWorkspaceFolders(removed(alias))
                assertEquals(initial.workspace.root, events.last().root)
                assertNull(events.last().project)
                assertTrue(workspace.current(initial.workspace) is Result.Failure)
                assertEquals(Result.Success(game), workspace.current(game.workspace))

                workspace.discover(alias.toUri())
                assertEquals(secondSource, workspace.sourceUri(linked))
                assertEquals(SourceDialect.JAVA, workspace.targetFor(linked)?.ref?.dialect)
                workspace.didChangeWorkspaceFolders(removed(alias))
                assertEquals(Result.Success(game), workspace.current(game.workspace))
                assertEquals(linked, workspace.sourceUri(linked))
            }
        }
    }

    @Test
    fun ignoresGeneratedLockfilesButRefreshesTheOwningPublishedProjectForItsRealLockfile() {
        val project = publishedProject(sandbox, SourceDialect.KOTLIN)
        val generated = Files.createDirectories(project.resolve("build/dependency-locks")).resolve("preview.lockfile")
        val declared = Files.createDirectories(project.resolve("gradle/dependency-locks")).resolve("preview.lockfile")
        val entries = mutableListOf<ProjectChange>()

        SargaClientComposition().use { clients ->
            SargaWorkspaceService(clients.project, entries::add).use { workspace ->
                workspace.discover(project.toUri())
                val before = checkNotNull(entries.single().project)
                Files.writeString(generated, "example:preview:0.1=preview\n")
                workspace.didChangeWatchedFiles(watched(generated, FileChangeType.Created))
                assertEquals(1, entries.size)
                assertEquals(Result.Success(before), workspace.current(before.workspace))

                Files.writeString(declared, "example:preview:1.0=preview\n")
                workspace.didChangeWatchedFiles(watched(declared, FileChangeType.Created))
                val refreshed = checkNotNull(entries.last().project)
                assertEquals(before.workspace.revision + 1, refreshed.workspace.revision)
                assertTrue(workspace.current(before.workspace) is Result.Failure)
                assertFalse(Files.exists(project.resolve(".gradle")))
            }
        }
    }

    @Test
    fun usesTheRootUriAndAdvertisesStaticNavigationWhenTheEditorDoesNotRegisterIt() {
        val project = publishedProject(sandbox, SourceDialect.KOTLIN)
        val authored = project.resolve("src/main/sarga/example/Main.sarga")
        Files.writeString(authored, "package example\nfun reviewPoster() = 32\n")
        session { server, editor ->
            val parameters =
                initialize().apply {
                    workspaceFolders = listOf(WorkspaceFolder("file:%", "Unavailable"))
                    rootUri = project.toUri().toString()
                    capabilities.workspace.symbol = SymbolCapabilities().apply { dynamicRegistration = false }
                    capabilities.textDocument =
                        TextDocumentClientCapabilities().apply {
                            typeHierarchy = TypeHierarchyCapabilities(false)
                            callHierarchy = CallHierarchyCapabilities(false)
                        }
                }
            val result = server.initialize(parameters).get(30, TimeUnit.SECONDS)
            assertEquals(true, result.capabilities.workspaceSymbolProvider.left)
            assertEquals(true, result.capabilities.typeHierarchyProvider.left)
            assertEquals(true, result.capabilities.callHierarchyProvider.left)
            server.initialized(InitializedParams())
            val opened = checkNotNull(editor.changes.next().project)
            assertEquals(project.toUri(), opened.workspace.root)
            val registered = editor.registrations.next().registrations
            assertEquals(listOf("workspace/didChangeWatchedFiles"), registered.map { it.method })
            val request = server.workspaceService.symbol(WorkspaceSymbolParams("reviewPoster"))
            val symbols = request.get(30, TimeUnit.SECONDS)
            val names = symbols.map({ entries -> entries.map { it.name } }, { entries -> entries.map { it.name } })
            assertEquals(listOf("reviewPoster"), names)
            assertFalse(Files.exists(project.resolve(".gradle")))
        }
    }

    @Test
    fun workspaceSymbolSearchSkipsTargetsWithOnlyGeneratedOrLinkedSources() {
        val rehearsal = publishedProject(Files.createDirectory(sandbox.resolve("rehearsal")), SourceDialect.KOTLIN)
        val released = publishedProject(Files.createDirectory(sandbox.resolve("released")), SourceDialect.KOTLIN)
        val rehearsalSource = rehearsal.resolve("src/main/sarga/example/Main.sarga")
        val authoredSource = released.resolve("src/main/sarga/example/Main.sarga")
        Files.writeString(authoredSource, "package example\nfun keyLightReleased() = 32\n")
        Files.delete(rehearsalSource)
        val discarded = Files.createDirectories(rehearsalSource.parent.resolve("build"))
        val generated = discarded.resolve("Cached.sarga")
        Files.writeString(generated, "package example\nfun keyLightCached() = 64\n")
        val externalLink = Files.createSymbolicLink(rehearsalSource.resolveSibling("Linked.sarga"), authoredSource)
        Files.writeString(rehearsalSource.resolveSibling("Notes.txt"), "Rehearsal key light settings.\n")

        session { server, editor ->
            server.initialize(initialize(rehearsal, released)).get(30, TimeUnit.SECONDS)
            server.initialized(InitializedParams())
            val opened = List(2) { editor.changes.next().root }.toSet()
            assertEquals(setOf(rehearsal.toUri(), released.toUri()), opened)

            fun names(): Set<String> {
                val request = server.workspaceService.symbol(WorkspaceSymbolParams("keyLight"))
                val symbols = request.get(30, TimeUnit.SECONDS)
                val labels = symbols.map({ entries -> entries.map { it.name } }, { entries -> entries.map { it.name } })
                return labels.toSet()
            }

            assertEquals(setOf("keyLightReleased"), names())

            Files.delete(externalLink)
            Files.delete(generated)
            val text = "package example\nfun keyLightRehearsal() = 16\n"
            Files.writeString(rehearsalSource, text)
            server.workspaceService.didChangeWorkspaceFolders(removed(rehearsal))
            val closed = editor.changes.next()
            assertEquals(rehearsal.toUri(), closed.root)
            assertNull(closed.project)
            val folder = WorkspaceFolder(rehearsal.toUri().toString(), rehearsal.name())
            val added = WorkspaceFoldersChangeEvent(listOf(folder), emptyList())
            server.workspaceService.didChangeWorkspaceFolders(DidChangeWorkspaceFoldersParams(added))
            val reopened = checkNotNull(editor.changes.next().project)
            assertEquals(rehearsal.toUri(), reopened.workspace.root)

            val item = TextDocumentItem(rehearsalSource.toUri().toString(), "sarga-kotlin", 1, text)
            server.textDocumentService.didOpen(DidOpenTextDocumentParams(item))
            val openedSource = editor.diagnostics.next()
            assertEquals(item.uri, openedSource.uri)
            assertEquals(item.version, openedSource.version)
            assertTrue(openedSource.diagnostics.none { it.severity == DiagnosticSeverity.Error }) {
                openedSource.diagnostics.joinToString { it.message.toString() }
            }
            assertEquals(setOf("keyLightReleased", "keyLightRehearsal"), names())
            assertFalse(Files.exists(rehearsal.resolve(".gradle")))
            assertFalse(Files.exists(released.resolve(".gradle")))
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
