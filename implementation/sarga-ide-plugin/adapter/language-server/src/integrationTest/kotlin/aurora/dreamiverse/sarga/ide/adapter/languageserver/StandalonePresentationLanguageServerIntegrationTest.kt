package aurora.dreamiverse.sarga.ide.adapter.languageserver

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationPlaybackState
import org.eclipse.lsp4j.InitializedParams
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

class StandalonePresentationLanguageServerIntegrationTest {
    @TempDir
    lateinit var temp: Path

    @Test
    fun keepsTheWorkspaceAndTheMissingPresentationPinVisibleWithoutASargaTarget() {
        val project = review()
        val lock = Files.createDirectories(project.resolve("gradle")).resolve("presentation.lock.json")
        val digest = "f".repeat(64)
        Files.writeString(lock, """{"schemaVersion":1,"pluginId":"aurora.dreamiverse.sarga.presentation",
            "version":"99.2.0","manifestSha256":"$digest"}""")
        session { server, _ ->
            server.initialize(initialize(project)).get(20, TimeUnit.SECONDS)
            server.initialized(InitializedParams())
            val opened = value(server.openPresentationProject(OpenProject(project.toUri())))
            assertEquals(project.toUri(), opened.workspace.root)
            assertFalse(checkNotNull(opened.installation).available)
            val gallery = server.projectStoryboards(ProjectViewQuery(opened.workspace)).get(20, TimeUnit.SECONDS)
            assertEquals("PRESENTATION_PIN_NOT_INSTALLED", gallery.diagnostics.single().code)
            val menu = value(server.actionContext(ActionContextSelection(ActionContextSubject(resource = project.toUri()), opened.workspace)))
            assertNull(menu.scope.preferredTarget)
            val action = menu.actions.single { it.id == "storyboard.gallery" }
            assertEquals(opened.workspace, action.candidates.single().workflow?.presentationWorkspace)
            assertEquals("PRESENTATION_PIN_NOT_INSTALLED", action.diagnostic?.code)
        }
    }

    @Test
    fun opensOneWorkspaceGalleryAndAHeadlessPlaybackViewThroughTheEditorWire() {
        val project = review()
        session { server, _ ->
            server.initialize(initialize(project)).get(20, TimeUnit.SECONDS)
            server.initialized(InitializedParams())
            val opened = value(server.openPresentationProject(OpenProject(project.toUri())))
            assumeTrue(opened.installation?.available == true, "The local standalone Presentation application is required.")
            val query = ProjectViewQuery(opened.workspace)
            val page = value(server.projectStoryboards(query))
            val ref = checkNotNull(page.items.single().presentationBoard)
            assertEquals("atelier/lights/ring/1.0", ref.boardId)
            assertNull(page.items.single().board.target)
            val board = value(server.presentationBoard(ref))
            assertEquals(listOf("hero", "turntable"), board.shots.map { it.id })
            val playback = value(server.presentationView(PresentationBoardViewQuery(ref, "turntable", playback = true)))
            val snapshot = checkNotNull(playback.playback)
            assertEquals(120L, snapshot.tick)
            assertEquals(PresentationPlaybackState.PAUSED, snapshot.state)
            val moved = value(server.presentationPlayback(PresentationPlaybackWire(snapshot.ref, "seek", snapshot.stateRevision, 160)))
            assertEquals(160L, moved.tick)
            val stale = server.presentationPlayback(PresentationPlaybackWire(snapshot.ref, "pause", snapshot.stateRevision))
                .get(20, TimeUnit.SECONDS)
            assertEquals("PLAYBACK_STATE_STALE", stale.diagnostics.single().code)
            value(server.presentationPlayback(PresentationPlaybackWire(snapshot.ref, "close", moved.stateRevision)))

            val catalogue = checkNotNull(opened.catalogue)
            val file = Path.of(catalogue)
            Files.writeString(file, Files.readString(file).replace("Ring lighting review", "Ring review"))
            val current = value(server.openPresentationProject(OpenProject(project.toUri())))
            assertNotEquals(opened.workspace.revision, current.workspace.revision)
            val oldPage = server.projectStoryboards(query).get(20, TimeUnit.SECONDS)
            assertEquals("workspace.revision", oldPage.diagnostics.single().code)
        }
    }

    private fun review(): Path {
        val workspace = temp.toRealPath()
        val path = Files.createDirectories(workspace.resolve("src/main/storyboards/lighting"))
        Files.writeString(path.parent.resolve("library.yaml"), """
            schemaVersion: 2
            library: {id: atelier, title: Atelier}
            modules:
              - {id: lights, title: Lighting}
            boards:
              - moduleId: lights
                id: ring
                version: "1.0"
                title: Ring lighting review
                subject: {namespace: atelier, id: ring, version: "1.0"}
                type: technical-design
                aspect: design
                document: lighting/board.yaml
        """.trimIndent())
        Files.writeString(path.resolve("board.yaml"), """
            schemaVersion: 3
            metadata: {id: ring}
            panels: [{id: hero}, {id: turntable}]
            timing:
              mode: timed
              ticksPerSecond: 240
              holds:
                - {panel: hero, seconds: "1/2"}
                - {panel: turntable, seconds: "1/2"}
        """.trimIndent())
        return workspace
    }

    private fun <T> value(future: CompletableFuture<WorkflowReply<T>>): T =
        future.get(20, TimeUnit.SECONDS).let { reply ->
            checkNotNull(reply.value) { reply.diagnostics.joinToString { "${it.code}: ${it.message}" } }
        }
}
