package aurora.dreamiverse.sarga.ide.adapter.languageserver

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectClientApi
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import org.eclipse.lsp4j.CallHierarchyCapabilities
import org.eclipse.lsp4j.DiagnosticSeverity
import org.eclipse.lsp4j.DidChangeConfigurationParams
import org.eclipse.lsp4j.DidChangeTextDocumentParams
import org.eclipse.lsp4j.DidChangeWatchedFilesParams
import org.eclipse.lsp4j.DidChangeWorkspaceFoldersParams
import org.eclipse.lsp4j.DidCloseTextDocumentParams
import org.eclipse.lsp4j.DidOpenTextDocumentParams
import org.eclipse.lsp4j.DidSaveTextDocumentParams
import org.eclipse.lsp4j.FileChangeType
import org.eclipse.lsp4j.FileEvent
import org.eclipse.lsp4j.InitializedParams
import org.eclipse.lsp4j.SymbolCapabilities
import org.eclipse.lsp4j.TextDocumentClientCapabilities
import org.eclipse.lsp4j.TextDocumentContentChangeEvent
import org.eclipse.lsp4j.TextDocumentIdentifier
import org.eclipse.lsp4j.TextDocumentItem
import org.eclipse.lsp4j.TypeHierarchyCapabilities
import org.eclipse.lsp4j.VersionedTextDocumentIdentifier
import org.eclipse.lsp4j.WorkspaceFolder
import org.eclipse.lsp4j.WorkspaceFoldersChangeEvent
import org.eclipse.lsp4j.WorkspaceSymbolParams
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.APPEND
import java.util.ArrayDeque
import java.util.concurrent.TimeUnit

@EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
class WorkspaceDiscoveryLanguageServerIntegrationTest {
    @TempDir
    lateinit var sandbox: Path

    @Test
    fun usesTheNearestPublishedProjectAndRefreshesItsDependencyInputs() {
        val outer = publishedProject(sandbox, SourceDialect.KOTLIN)
        val inner = publishedProject(Files.createDirectories(outer.resolve("src/main/sarga/tools")), SourceDialect.JAVA)
        val board = presentationCatalogue(outer.resolve("characters/lead"))
        writePresentationCatalogue(board)
        val outerSource = outer.resolve("src/main/sarga/example/Main.sarga").toUri()
        val innerSource = inner.resolve("src/main/sarga/example/Main.sarga").toUri()
        val changes = mutableListOf<ProjectChange>()

        SargaClientComposition().use { clients ->
            SargaWorkspaceService(clients.project, changes::add).use { workspace ->
                workspace.discover(sandbox.toUri())
                assertEquals(setOf(outer.toUri(), inner.toUri()), changes.map { it.root }.toSet())
                assertEquals(outer.toUri(), workspace.projectFor(board.toUri())?.workspace?.root)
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
    fun refusesToPublishATargetSelectionAfterItsProviderWorkspaceCloses() {
        val project = publishedProject(sandbox, SourceDialect.KOTLIN)
        val events = mutableListOf<ProjectChange>()
        SargaClientComposition().use { clients ->
            val provider = clients.project
            val closesBeforeDelivery =
                object : ProjectClientApi by provider {
                    override fun select(target: TargetRef) =
                        provider.select(target).also { selected ->
                            // Deterministically close after the real selection and before the editor receives it.
                            if (selected is Result.Success) provider.close(target.workspace)
                        }
                }
            SargaWorkspaceService(closesBeforeDelivery, events::add).use { workspaces ->
                val old = (workspaces.open(project.toUri()) as Result.Success).value
                val selected = old.targets.single().ref
                val refused = workspaces.select(selected) as Result.Failure
                val providerClosed = provider.current(old.workspace) as Result.Failure
                assertEquals(providerClosed.diagnostics, refused.diagnostics)
                assertEquals(listOf(old), events.mapNotNull { it.project })
                val reopened = (workspaces.open(project.toUri()) as Result.Success).value
                assertTrue(old.workspace.id != reopened.workspace.id)
                assertTrue(workspaces.current(reopened.workspace) is Result.Success)
                assertTrue(workspaces.current(old.workspace) is Result.Failure)
            }
        }
    }

    @Test
    fun discoversIndependentNestedGradleProjectsAndIgnoresBuildOutputs() {
        val workspaceFolder = sandbox.toRealPath()
        val studio = Files.createDirectory(workspaceFolder.resolve("studio"))
        Files.writeString(studio.resolve("gradle.properties"), "sarga.dialect=kotlin\n")
        val module = Files.createDirectory(studio.resolve("lighting"))
        Files.writeString(module.resolve("gradle.properties"), "sarga.dialect=kotlin\n")
        val separate = Files.createDirectory(studio.resolve("storyboard-tools"))
        Files.writeString(separate.resolve("gradle.properties"), "sarga.dialect=java\n")
        Files.writeString(separate.resolve("settings.gradle"), "rootProject.name = 'storyboard-tools'\n")
        for (generated in listOf("build", ".gradle", "node_modules")) {
            val scratch = Files.createDirectories(studio.resolve("$generated/preview"))
            Files.writeString(scratch.resolve("gradle.properties"), "sarga.dialect=kotlin\n")
            Files.writeString(scratch.resolve("settings.gradle.kts"), "rootProject.name = \"preview\"\n")
        }
        val unrelated = Files.createDirectory(workspaceFolder.resolve("other-tools"))
        Files.writeString(unrelated.resolve("gradle.properties"), "org.gradle.parallel=true\n")
        Files.writeString(unrelated.resolve("build.gradle.kts"), "// id(\"aurora.dreamiverse.sarga\")\n")
        val malformed = Files.createDirectory(workspaceFolder.resolve("unreadable-dialect"))
        Files.writeString(malformed.resolve("gradle.properties"), "sarga.dialect=\\uXYZW\n")

        SargaClientComposition().use { clients ->
            val changes = mutableListOf<ProjectChange>()
            SargaWorkspaceService(clients.project, changes::add).use { workspace ->
                workspace.discover(URI.create("vscode-remote://studio/workspace"))
                workspace.discover(workspaceFolder.resolve("missing").toUri())
                workspace.discover(workspaceFolder.toUri())
                workspace.discover(studio.toUri())
                assertEquals(listOf(studio.toUri(), separate.toUri()), changes.map { it.root })
                assertEquals(
                    listOf(SourceDialect.KOTLIN, SourceDialect.JAVA),
                    changes.map { checkNotNull(it.project).dialect },
                )
                assertEquals(
                    studio.toUri(),
                    workspace.projectFor(module.resolve("Lighting.sarga").toUri())?.workspace?.root,
                )
                assertNull(workspace.projectFor(malformed.resolve("Main.sarga").toUri()))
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
    fun discoversANewPresentationCatalogueAfterAnUnsuccessfulOpen() {
        val folder = Files.createDirectory(sandbox.resolve("atelier")).toRealPath()
        val catalogue = presentationCatalogue(folder)
        val changes = mutableListOf<ProjectChange>()
        SargaClientComposition().use { clients ->
            SargaWorkspaceService(clients.project, changes::add).use { workspace ->
                workspace.discover(folder.toUri())
                val absent = workspace.openPresentation(folder.toUri()) as Result.Failure
                assertEquals("PRESENTATION_PROJECT_UNAVAILABLE", absent.diagnostics.single().code)
                assertNull(workspace.presentationFor(folder.toUri()))

                writePresentationCatalogue(catalogue)
                workspace.didChangeWatchedFiles(watched(catalogue, FileChangeType.Created))
                val discovered = checkNotNull(workspace.presentationFor(catalogue.toUri()))
                assertEquals(folder.toUri(), discovered.workspace.root)
                assertEquals(catalogue.toUri(), discovered.catalogue)
                assertEquals(listOf(discovered), changes.mapNotNull { it.presentation })
                assertEquals(Result.Success(discovered), workspace.currentPresentation(discovered.workspace))
            }
        }
    }

    @ParameterizedTest(name = "gallery recheck before file notification: {0}")
    @ValueSource(booleans = [false, true])
    fun retiresADeletedPresentationCatalogueAndDiscoversItsReplacement(recheckFirst: Boolean) {
        val folder = Files.createDirectory(sandbox.resolve("atelier")).toRealPath()
        val catalogue = presentationCatalogue(folder)
        writePresentationCatalogue(catalogue)
        val changes = mutableListOf<ProjectChange>()
        SargaClientComposition().use { clients ->
            SargaWorkspaceService(clients.project, changes::add).use { workspace ->
                workspace.discover(folder.toUri())
                val original = checkNotNull(workspace.presentationFor(catalogue.toUri()))
                Files.delete(catalogue)
                if (recheckFirst) {
                    val removed = workspace.currentPresentation(original.workspace) as Result.Failure
                    assertEquals("PRESENTATION_PROJECT_UNAVAILABLE", removed.diagnostics.single().code)
                }
                workspace.didChangeWatchedFiles(watched(catalogue, FileChangeType.Deleted))
                assertNull(workspace.presentationFor(folder.toUri()))
                val closed = changes.filter { it.project == null && it.presentation == null }
                assertEquals(listOf(folder.toUri()), closed.map { it.root })

                writePresentationCatalogue(catalogue)
                workspace.didChangeWatchedFiles(watched(catalogue, FileChangeType.Created))
                val reopened = checkNotNull(workspace.presentationFor(catalogue.toUri()))
                assertNotEquals(original.workspace.id, reopened.workspace.id)
                assertEquals(catalogue.toUri(), reopened.catalogue)
                assertEquals(Result.Success(reopened), workspace.currentPresentation(reopened.workspace))
                val stale = workspace.currentPresentation(original.workspace) as Result.Failure
                assertEquals("workspace.revision", stale.diagnostics.single().code)
            }
        }
    }

    @Test
    fun removingTheCatalogueFromAHybridWorkspaceKeepsItsSdkTargets() {
        val folder = publishedProject(sandbox, SourceDialect.KOTLIN)
        val catalogue = presentationCatalogue(folder)
        writePresentationCatalogue(catalogue)
        val source = folder.resolve("src/main/sarga/example/Main.sarga").toUri()
        val changes = mutableListOf<ProjectChange>()
        SargaClientComposition().use { clients ->
            SargaWorkspaceService(clients.project, changes::add).use { workspace ->
                workspace.discover(folder.toUri())
                val presentation = checkNotNull(workspace.presentationFor(catalogue.toUri()))
                val original = checkNotNull(workspace.targetFor(source)).ref

                Files.delete(catalogue)
                workspace.didChangeWatchedFiles(watched(catalogue, FileChangeType.Deleted))
                val current = checkNotNull(workspace.targetFor(source)).ref
                assertEquals(original.workspace.id, current.workspace.id)
                assertEquals(original.target, current.target)
                assertTrue(workspace.requireTarget(current) is Result.Success)
                assertNull(workspace.presentationFor(source))
                val stale = workspace.currentPresentation(presentation.workspace) as Result.Failure
                assertEquals("workspace.revision", stale.diagnostics.single().code)
                assertTrue(changes.none { it.project == null && it.presentation == null })
            }
        }
    }

    @Test
    fun rejectsNonlocalAndNonDirectoryWorkspaceRootsBeforeOpeningACatalogue() {
        val folder = Files.createDirectory(sandbox.resolve("atelier")).toRealPath()
        val catalogue = presentationCatalogue(folder)
        writePresentationCatalogue(catalogue)
        val changes = mutableListOf<ProjectChange>()
        SargaClientComposition().use { clients ->
            SargaWorkspaceService(clients.project, changes::add).use { workspace ->
                val invalid = listOf(URI.create("vscode-remote://studio/atelier"), catalogue.toUri())
                for (root in invalid) {
                    workspace.discover(root)
                    val failed = workspace.openPresentation(root) as Result.Failure
                    assertEquals("workspace.root", failed.diagnostics.single().code)
                }
                assertTrue(changes.isEmpty())
                assertNull(workspace.presentationFor(catalogue.toUri()))

                val opened = (workspace.openPresentation(folder.toUri()) as Result.Success).value
                assertEquals(catalogue.toUri(), opened.catalogue)
                assertEquals(listOf(opened), changes.mapNotNull { it.presentation })
            }
        }
    }

    @Test
    fun rejectsPresentationReadsAndDiscoveryAfterDisposingTheWorkspace() {
        val folder = Files.createDirectory(sandbox.resolve("atelier")).toRealPath()
        val catalogue = presentationCatalogue(folder)
        writePresentationCatalogue(catalogue)
        val changes = mutableListOf<ProjectChange>()
        SargaClientComposition().use { clients ->
            SargaWorkspaceService(clients.project, changes::add).use { workspace ->
                val opened = (workspace.openPresentation(folder.toUri()) as Result.Success).value
                assertEquals(catalogue.toUri(), opened.catalogue)
                workspace.close()

                workspace.discover(folder.toUri())
                workspace.didChangeWatchedFiles(watched(catalogue))
                val open = workspace.openPresentation(folder.toUri()) as Result.Failure
                val current = workspace.currentPresentation(opened.workspace) as Result.Failure
                assertEquals("workspace.closed", open.diagnostics.single().code)
                assertEquals("workspace.closed", current.diagnostics.single().code)
                assertNull(workspace.presentationFor(catalogue.toUri()))
                assertEquals(listOf(opened), changes.mapNotNull { it.presentation })
            }
        }
    }

    @Test
    fun resolvesAnExplicitPresentationFolderAliasWithoutDuplicatingTheGallery() {
        val folder = Files.createDirectory(sandbox.resolve("atelier")).toRealPath()
        val alias = Files.createSymbolicLink(sandbox.toRealPath().resolve("studio-alias"), folder)
        val catalogue = presentationCatalogue(folder)
        writePresentationCatalogue(catalogue)
        val changes = mutableListOf<ProjectChange>()
        SargaClientComposition().use { clients ->
            SargaWorkspaceService(clients.project, changes::add).use { workspace ->
                val opened = workspace.openPresentation(alias.toUri()) as Result.Success
                assertEquals(folder.toUri(), opened.value.workspace.root)
                assertEquals(catalogue.toUri(), opened.value.catalogue)
                assertEquals(
                    opened.value,
                    workspace.presentationFor(alias.resolve(folder.relativize(catalogue)).toUri()),
                )
                assertEquals(opened, workspace.openPresentation(folder.toUri()))
                assertEquals(listOf(opened.value), changes.mapNotNull { it.presentation })
            }
        }
    }

    @Test
    fun rejectsAnExplicitPresentationReadAfterTheCatalogueRevisionChanges() {
        val folder = Files.createDirectory(sandbox.resolve("atelier")).toRealPath()
        val catalogue = presentationCatalogue(folder)
        writePresentationCatalogue(catalogue)
        val changes = mutableListOf<ProjectChange>()
        SargaClientComposition().use { clients ->
            SargaWorkspaceService(clients.project, changes::add).use { workspace ->
                val original = (workspace.openPresentation(folder.toUri()) as Result.Success).value
                Files.writeString(catalogue, Files.readString(catalogue).replace("Atelier", "Lighting Review"))
                val stale = workspace.currentPresentation(original.workspace) as Result.Failure
                assertEquals("workspace.revision", stale.diagnostics.single().code)
                val updated = checkNotNull(workspace.presentationFor(catalogue.toUri()))
                assertNotEquals(original.workspace.revision, updated.workspace.revision)
                assertEquals(original.workspace.id, updated.workspace.id)
                assertEquals(Result.Success(updated), workspace.currentPresentation(updated.workspace))
                assertEquals(listOf(original, updated), changes.mapNotNull { it.presentation })
            }
        }
    }

    @Test
    fun keepsSdkTargetsWhenAnExplicitGalleryRefreshFindsItsCatalogueRemoved() {
        val folder = publishedProject(sandbox, SourceDialect.KOTLIN)
        val catalogue = presentationCatalogue(folder)
        writePresentationCatalogue(catalogue)
        val source = folder.resolve("src/main/sarga/example/Main.sarga").toUri()
        val changes = mutableListOf<ProjectChange>()
        SargaClientComposition().use { clients ->
            SargaWorkspaceService(clients.project, changes::add).use { workspace ->
                val project = (workspace.open(folder.toUri()) as Result.Success).value
                val gallery = checkNotNull(workspace.presentationFor(catalogue.toUri()))
                val target = checkNotNull(workspace.targetFor(source))
                Files.delete(catalogue)

                val failed = workspace.currentPresentation(gallery.workspace) as Result.Failure
                assertEquals("PRESENTATION_PROJECT_UNAVAILABLE", failed.diagnostics.single().code)
                assertNull(workspace.presentationFor(source))
                assertEquals(target, workspace.targetFor(source))
                assertEquals(Result.Success(project.copy(presentation = null)), workspace.current(project.workspace))
                assertTrue(changes.none { it.project == null && it.presentation == null })
            }
        }
    }

    @Test
    fun keepsTheHybridGallerySeparateFromTheSelectedTargetAndBuildFile() {
        val folder = publishedProject(sandbox, SourceDialect.KOTLIN)
        val catalogue = presentationCatalogue(folder)
        writePresentationCatalogue(catalogue)
        val lock = Files.createDirectories(folder.resolve("gradle")).resolve("presentation.lock.json")
        val digest = "f".repeat(64)
        Files.writeString(
            lock,
            """{"schemaVersion":1,"pluginId":"aurora.dreamiverse.sarga.presentation",
            "version":"99.2.0","manifestSha256":"$digest"}""",
        )
        session { server, _ ->
            server.initialize(initialize(folder)).get(20, TimeUnit.SECONDS)
            server.initialized(InitializedParams())
            val project = checkNotNull(server.openProject(OpenProject(folder.toUri())).get(20, TimeUnit.SECONDS).value)
            val owner = checkNotNull(project.presentation).workspace
            val target = project.targets.single().ref
            val file = folder.resolve("build.gradle.kts")
            assertTrue(Files.isRegularFile(file))
            val folderSubject = ActionContextSubject(resource = folder.toUri())
            val fileSubject = ActionContextSubject(resource = file.toUri())
            val targetSubject = ActionContextSubject(target = target)

            for (subject in listOf(folderSubject, fileSubject, targetSubject)) {
                val context = ActionContextSelection(subject, project.workspace)
                val reply = server.actionContext(context).get(20, TimeUnit.SECONDS)
                val menu = checkNotNull(reply.value) { reply.diagnostics.joinToString { it.message } }
                assertEquals(project.workspace, menu.scope.workspace)
                val gallery = menu.actions.single { it.id == "storyboard.gallery" }
                val view = gallery.candidates.single()
                assertEquals(owner, view.workflow?.presentationWorkspace)
                assertNull(view.target)
                assertEquals("PRESENTATION_PIN_NOT_INSTALLED", gallery.diagnostic?.code)
                val build = menu.actions.single { it.id == "build.target" }
                assertEquals(listOf(target), build.candidates.map { it.target })
                assertEquals(subject == folderSubject, menu.actions.any { it.id == "project.new" })
            }

            val oldWorkspace = project.workspace.copy(revision = project.workspace.revision - 1)
            val stale =
                server
                    .actionContext(
                        ActionContextSelection(targetSubject, oldWorkspace),
                    ).get(20, TimeUnit.SECONDS)
            assertNull(stale.value)
            assertEquals("actions.workspace-stale", stale.diagnostics.single().code)
            val wrongFilter = server.projectStoryboards(ProjectViewQuery(owner, target)).get(20, TimeUnit.SECONDS)
            assertNull(wrongFilter.value)
            assertEquals("project.view-filter", wrongFilter.diagnostics.single().code)
            assertEquals(digest, checkNotNull(project.presentation?.installation).manifestDigest)
        }
    }

    @Test
    fun keepsAnOpenProjectWhenTheEditorRemovesUnregisteredFolders() {
        val project = publishedProject(sandbox, SourceDialect.KOTLIN)
        val notes = Files.createDirectory(sandbox.resolve("unregistered"))
        val changes = mutableListOf<ProjectChange>()
        SargaClientComposition().use { clients ->
            SargaWorkspaceService(clients.project, changes::add).use { workspace ->
                workspace.discover(project.toUri())
                val current = checkNotNull(changes.single().project)
                val target = current.targets.single().ref
                assertTrue(workspace.supports(target, "editor.navigate"))
                val remote = WorkspaceFolder("vscode-remote://library/Unopened", "Remote")
                val unknown = WorkspaceFolder(notes.toUri().toString(), "Notes")
                val editorRemoval =
                    DidChangeWorkspaceFoldersParams(WorkspaceFoldersChangeEvent(emptyList(), listOf(remote, unknown)))
                workspace.didChangeWorkspaceFolders(editorRemoval)
                assertEquals(listOf(current), changes.mapNotNull { it.project })
                assertEquals(Result.success(current), workspace.current(current.workspace))

                workspace.didChangeWorkspaceFolders(removed(project))
                assertNull(changes.last().project)
                assertFalse(workspace.supports(target, "editor.navigate"))
                assertTrue(workspace.current(current.workspace) is Result.Failure)
            }
        }
    }

    @Test
    fun returnsAnEmptySymbolPageWhenTheWorkspaceHasNoNavigationHandler() {
        SargaClientComposition().use { clients ->
            SargaWorkspaceService(clients.project) {}.use { standalone ->
                val page = standalone.symbol(WorkspaceSymbolParams("StudioShot")).get(20, TimeUnit.SECONDS)
                assertTrue(page.isLeft)
                assertTrue(page.left.isEmpty())
            }
        }
    }

    @Test
    fun updatesThePublishedDialectOnConfigurationChangeAndDropsRefreshesAfterClose() {
        val project = publishedProject(sandbox, SourceDialect.KOTLIN)
        val source = project.resolve("src/main/sarga/example/Main.sarga")
        val properties = project.resolve("gradle.properties")
        val originalSettings = Files.readString(properties)
        val notifications = ArrayDeque<Runnable>()
        val changes = mutableListOf<ProjectChange>()
        SargaClientComposition().use { clients ->
            val workspace = SargaWorkspaceService(clients.project, notifications::add, changes::add)
            workspace.use {
                workspace.discover(source.toUri())
                assertTrue(changes.isEmpty())
                val badRoot = workspace.open(source.toUri()) as Result.Failure
                assertEquals("workspace.root", badRoot.diagnostics.single().code)
                workspace.discover(project.toUri())
                val opened = checkNotNull(changes.single().project)
                assertEquals(SourceDialect.KOTLIN, workspace.targetFor(source.toUri())?.ref?.dialect)
                val javaSettings = originalSettings.replace("sarga.dialect=kotlin", "sarga.dialect=java")
                Files.writeString(properties, javaSettings)
                workspace.didChangeConfiguration(DidChangeConfigurationParams(emptyMap<String, Any>()))
                assertEquals(opened.workspace, workspace.targetFor(source.toUri())?.ref?.workspace)
                notifications.removeFirst().run()
                val refreshed = checkNotNull(changes.last().project)
                assertEquals(SourceDialect.JAVA, refreshed.dialect)
                assertEquals(refreshed.workspace, workspace.targetFor(source.toUri())?.ref?.workspace)
                assertEquals(opened.workspace.revision + 1, refreshed.workspace.revision)
                assertTrue(workspace.current(opened.workspace) is Result.Failure)

                Files.writeString(properties, originalSettings)
                workspace.didChangeWatchedFiles(watched(properties))
                workspace.close()
                val beforeShutdown = changes.toList()
                notifications.removeFirst().run()
                workspace.discover(project.toUri())
                workspace.didChangeConfiguration(DidChangeConfigurationParams(emptyMap<String, Any>()))
                assertTrue(notifications.isEmpty())
                assertEquals(beforeShutdown, changes)
                assertTrue(workspace.current(refreshed.workspace) is Result.Failure)
                val closed = workspace.open(project.toUri()) as Result.Failure
                assertEquals("workspace.closed", closed.diagnostics.single().code)
            }
        }
    }

    @Test
    fun publishesOnlyTheCurrentDocumentWhenEditorChangesQueueAheadOfAnalysis() {
        val project = publishedProject(sandbox, SourceDialect.KOTLIN)
        val authored = project.resolve("src/main/sarga/example/Main.sarga")
        val saved = Files.readString(authored)
        val requested = ArrayDeque<Runnable>()
        val editor = Editor()
        val id = TextDocumentIdentifier(authored.toUri().toString())
        SargaClientComposition().use { clients ->
            SargaWorkspaceService(clients.project) {}.use { workspace ->
                workspace.discover(project.toUri())
                SargaTextDocumentService(clients.authoring, workspace, requested::add) { editor }.use { documents ->
                    val old = "package example\nfun shotExposure() = priorShotExposure\n"
                    val latest = "package example\nfun shotExposure() = missingStageExposure\n"
                    documents.didOpen(DidOpenTextDocumentParams(TextDocumentItem(id.uri, "sarga-kotlin", 1, old)))
                    val current = VersionedTextDocumentIdentifier(id.uri, 2)
                    documents.didChange(
                        DidChangeTextDocumentParams(current, listOf(TextDocumentContentChangeEvent(latest))),
                    )
                    assertEquals(2, requested.size)
                    requested.removeFirst().run()
                    assertTrue(editor.diagnostics.isEmpty())
                    requested.removeFirst().run()
                    val delivered = editor.diagnostics.next()
                    assertEquals(2, delivered.version)
                    assertEquals(id.uri, delivered.uri)
                    assertTrue(delivered.diagnostics.any { "missingStageExposure" in it.message.toString() })
                    assertFalse(delivered.diagnostics.any { "priorShotExposure" in it.message.toString() })

                    documents.projectChanged(project.toUri())
                    documents.didClose(DidCloseTextDocumentParams(id))
                    val closed = editor.diagnostics.next()
                    assertEquals(delivered.version, closed.version)
                    assertTrue(closed.diagnostics.isEmpty())
                    requested.removeFirst().run()
                    assertTrue(editor.diagnostics.isEmpty())
                    assertTrue(requested.isEmpty())
                    assertEquals(saved, Files.readString(authored))
                }
            }
        }
    }

    @Test
    fun refreshesOnlyTheDocumentsAffectedByANestedWorkspaceChange() {
        val outer = publishedProject(sandbox, SourceDialect.KOTLIN)
        val nestedFolder = Files.createDirectories(outer.resolve("src/main/sarga/independent"))
        val inner = publishedProject(nestedFolder, SourceDialect.KOTLIN)
        val outerFile = outer.resolve("src/main/sarga/example/Main.sarga")
        val innerFile = inner.resolve("src/main/sarga/example/Main.sarga")
        val first = TextDocumentItem(outerFile.toUri().toString(), "sarga-kotlin", 1, "fun shot() = outerMissingLight")
        val second = TextDocumentItem(innerFile.toUri().toString(), "sarga-kotlin", 2, "fun shot() = innerMissingLight")
        val editor = Editor()

        SargaClientComposition().use { clients ->
            lateinit var documents: SargaTextDocumentService
            val workspace = SargaWorkspaceService(clients.project) { change -> documents.projectChanged(change.root) }
            workspace.use { workspaces ->
                SargaTextDocumentService(clients.authoring, workspaces, Runnable::run) { editor }.use { service ->
                    documents = service
                    workspaces.open(outer.toUri())
                    service.didOpen(DidOpenTextDocumentParams(first))
                    service.didOpen(DidOpenTextDocumentParams(second))
                    assertEquals(setOf(first.uri, second.uri), List(2) { editor.diagnostics.remove().uri }.toSet())
                    workspaces.discover(inner.toUri())
                    val innerRead = editor.diagnostics.remove()
                    assertEquals(second.uri, innerRead.uri)
                    assertEquals(2, innerRead.version)
                    assertTrue(innerRead.diagnostics.any { "innerMissingLight" in it.message.toString() })
                    assertTrue(editor.diagnostics.isEmpty())

                    workspaces.remove(inner.toUri())
                    val reassigned = editor.diagnostics.remove()
                    assertEquals(second.uri, reassigned.uri)
                    assertEquals(second.version, reassigned.version)
                    assertTrue(editor.diagnostics.isEmpty())

                    workspaces.remove(outer.toUri())
                    val cleared = List(2) { editor.diagnostics.remove() }
                    assertEquals(setOf(first.uri, second.uri), cleared.map { it.uri }.toSet())
                    assertTrue(cleared.all { it.diagnostics.isEmpty() })
                }
            }
        }
    }

    @Test
    fun ignoresInvalidOrUnopenedDocumentNotificationsUntilAValidBufferOpens() {
        val project = publishedProject(sandbox, SourceDialect.KOTLIN)
        val authored = project.resolve("src/main/sarga/example/Main.sarga")
        val uri = authored.toUri().toString()
        val saved = Files.readString(authored)
        val editor = Editor()

        SargaClientComposition().use { clients ->
            SargaWorkspaceService(clients.project) {}.use { workspaces ->
                workspaces.open(project.toUri())
                SargaTextDocumentService(clients.authoring, workspaces, Runnable::run) { editor }.use { documents ->
                    val unrelated =
                        listOf(
                            TextDocumentItem("file:%", "sarga-kotlin", 1, saved),
                            TextDocumentItem("untitled:/Main.sarga", "sarga-kotlin", 1, saved),
                            TextDocumentItem(project.resolve("notes.txt").toUri().toString(), "sarga-kotlin", 1, saved),
                            TextDocumentItem(uri, "sarga-kotlin", -1, saved),
                        )
                    for (item in unrelated) documents.didOpen(DidOpenTextDocumentParams(item))
                    for (identifier in listOf(TextDocumentIdentifier("file:%"), TextDocumentIdentifier(uri))) {
                        documents.didSave(DidSaveTextDocumentParams(identifier))
                        documents.didClose(DidCloseTextDocumentParams(identifier))
                    }
                    val invalid = VersionedTextDocumentIdentifier("file:%", 2)
                    val unopened = VersionedTextDocumentIdentifier(uri, 2)
                    for (identifier in listOf(invalid, unopened)) {
                        documents.didChange(
                            DidChangeTextDocumentParams(identifier, listOf(TextDocumentContentChangeEvent(saved))),
                        )
                    }
                    assertTrue(editor.diagnostics.isEmpty())

                    documents.didOpen(DidOpenTextDocumentParams(TextDocumentItem(uri, "sarga-kotlin", 1, saved)))
                    val opened = editor.diagnostics.remove()
                    assertEquals(uri, opened.uri)
                    assertEquals(1, opened.version)
                    documents.didSave(DidSaveTextDocumentParams(TextDocumentIdentifier(uri)))
                    assertEquals(opened, editor.diagnostics.remove())
                    documents.didClose(DidCloseTextDocumentParams(TextDocumentIdentifier(uri)))
                    assertTrue(
                        editor.diagnostics
                            .remove()
                            .diagnostics
                            .isEmpty(),
                    )
                    documents.didSave(DidSaveTextDocumentParams(TextDocumentIdentifier(uri)))
                    assertTrue(editor.diagnostics.isEmpty())
                    assertEquals(saved, Files.readString(authored))
                }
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
            val openedSource = editor.diagnostics.next(COLD_ANALYSIS_TIMEOUT_SECONDS)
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

    private fun presentationCatalogue(root: Path): Path =
        Files.createDirectories(root.resolve("src/main/storyboards")).resolve("library.yaml")

    private fun writePresentationCatalogue(catalogue: Path) {
        Files.writeString(catalogue, "schemaVersion: 2\nlibrary: {id: atelier, title: Atelier}\nboards: []\n")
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
