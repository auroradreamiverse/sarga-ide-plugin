package aurora.dreamiverse.sarga.ide.adapter.languageserver

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Page
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import org.eclipse.lsp4j.InitializedParams
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

@EnabledIfEnvironmentVariable(named = "SARGA_LSP_LOTUS_PROJECT", matches = ".+")
@EnabledIfEnvironmentVariable(named = "SARGA_HOME", matches = ".+")
@Timeout(PROJECT_STORYBOARD_TIMEOUT_SECONDS)
class ProjectStoryboardLanguageServerIntegrationTest {
    @TempDir
    lateinit var sandbox: Path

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

    @Test
    fun keepsTheHealthyTargetPageAndReportsTheInvalidCatalogueAtItsOwnTarget() {
        val retained = Path.of(checkNotNull(System.getenv("SARGA_LSP_LOTUS_PROJECT"))).toRealPath()
        val project = sandbox.toRealPath()
        for (file in listOf("sarga.build.json", "sarga.project.json", "gradle.properties", "settings.gradle.kts")) {
            Files.copy(retained.resolve(file), project.resolve(file))
        }
        Files.createDirectory(project.resolve("lotus-ring"))
        for (module in listOf("art-a01-lotus-ring-design", "lotus-ring-production")) {
            val root = retained.resolve("storyboards").resolve(module).resolve("src")
            Files.walk(root).use { paths ->
                paths.forEach { path ->
                    val destination = project.resolve(retained.relativize(path))
                    if (Files.isDirectory(path)) {
                        Files.createDirectories(destination)
                    } else {
                        Files.copy(path, destination)
                    }
                }
            }
        }
        val invalidCatalogue =
            project.resolve("storyboards/art-a01-lotus-ring-design/src/main/storyboards/library.yaml")
        SargaClientComposition().use { clients ->
            SargaWorkspaceService(clients.project, {}).use { workspaces ->
                workspaces.discover(project.toUri())
                val graph = (workspaces.open(project.toUri()) as Result.Success).value
                val design = graph.selected(":art-a01-lotus-ring-design", "storyboards")
                val production = graph.selected(":lotus-ring-production", "storyboards")
                val healthy =
                    clients.useClients(production) { it.creative.boards(production, null) } as Result.Success
                Files.writeString(invalidCatalogue, "storyboards: [invalid")
                val invalid = clients.useClients(design) { it.creative.boards(design, null) } as Result.Failure
                val verified: Map<TargetRef, Result<Page<StoryboardView>>> =
                    mapOf(
                        design to invalid,
                        production to healthy,
                    )
                val sources = LspActionSources(LspDocuments(), workspaces)
                val pages = ProjectViewPages(workspaces, SourceLineageReader(workspaces, sources, clients))

                val result =
                    pages.read(ProjectViewQuery(graph.workspace), ProjectViewKind.STORYBOARDS, {}) { target, cursor ->
                        assertNull(cursor)
                        verified.getValue(target)
                    } as Result.Success

                val gallery = result.value
                assertEquals(healthy.value.items, gallery.items)
                val diagnostic = gallery.targetDiagnostics.single()
                assertEquals(design, diagnostic.target)
                assertEquals(invalid.diagnostics, diagnostic.diagnostics)
                assertNull(gallery.next)
                assertFalse(Files.exists(project.resolve(".gradle")))
            }
        }
    }

    @Test
    fun scopesProjectAndModuleMenusToThePublishedStoryboardOwners() {
        val lotus = Path.of(checkNotNull(System.getenv("SARGA_LSP_LOTUS_PROJECT"))).toRealPath()
        val designFolder = lotus.resolve("storyboards/art-a01-lotus-ring-design")
        val productionFolder = lotus.resolve("storyboards/lotus-ring-production")
        session { server, _ ->
            server.initialize(initialize(lotus)).get(PROJECT_STORYBOARD_INIT_SECONDS, TimeUnit.SECONDS)
            server.initialized(InitializedParams())
            val graph = value(server.openProject(OpenProject(lotus.toUri())))
            val design = graph.selected(":art-a01-lotus-ring-design", "storyboards")
            val production = graph.selected(":lotus-ring-production", "storyboards")
            assertEquals(production, value(server.selectTarget(production)).ref)

            fun menu(path: Path): ActionContextResult {
                val subject = ActionContextSubject(resource = path.toUri())
                return value(server.actionContext(ActionContextSelection(subject, graph.workspace)))
            }

            val root = menu(lotus)
            assertEquals(graph.workspace, root.scope.workspace)
            assertEquals(":", root.scope.module)
            assertEquals(production, root.scope.preferredTarget)
            assertEquals(setOf(design, production), storyboardTargets(root))
            assertFalse(root.actions.any { it.id == "project.new" })
            assertFalse(root.actions.any { it.id == "project.add-module" })

            val declared = menu(lotus.resolve("sarga.project.json"))
            assertEquals(setOf(design, production), storyboardTargets(declared))
            assertFalse(declared.actions.any { it.id == "project.new" })

            val productionMenu = menu(productionFolder)
            assertEquals(production.module, productionMenu.scope.module)
            assertEquals(production, productionMenu.scope.preferredTarget)
            assertEquals(setOf(production), storyboardTargets(productionMenu))
            assertFalse(productionMenu.actions.any { it.id == "project.add-submodule" })

            val designMenu = menu(designFolder)
            assertEquals(design.module, designMenu.scope.module)
            assertNull(designMenu.scope.preferredTarget)
            assertEquals(setOf(design), storyboardTargets(designMenu))
            val inspect =
                designMenu.actions
                    .single { it.id == "project.inspect" }
                    .candidates
                    .single()
            assertEquals(design, inspect.target)
        }
    }

    private fun storyboardTargets(menu: ActionContextResult): Set<TargetRef> =
        menu.actions
            .single { it.id == "storyboard.gallery" }
            .candidates
            .mapNotNull { it.target }
            .toSet()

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
