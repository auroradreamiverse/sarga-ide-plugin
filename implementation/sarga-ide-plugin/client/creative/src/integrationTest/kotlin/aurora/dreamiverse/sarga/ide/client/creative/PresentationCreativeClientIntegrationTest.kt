package aurora.dreamiverse.sarga.ide.client.creative

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationPlaybackState
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import aurora.dreamiverse.sarga.ide.integration.sarga.sdk.SargaSdkAdapter
import aurora.dreamiverse.sarga.ide.service.creative.artefacts.ArtefactService
import aurora.dreamiverse.sarga.ide.service.creative.media.MediaService
import aurora.dreamiverse.sarga.ide.service.creative.storyboards.StoryboardService
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

class PresentationCreativeClientIntegrationTest {
    @TempDir
    lateinit var temp: Path

    @Test
    fun opensTheSelectedEntryAtItsAuthoredTickThroughTheWorkspaceClient() {
        val workspace = reviewWorkspace()
        SargaSdkAdapter().use { adapter ->
            val boards = checkNotNull(StoryboardService(provider = adapter.presentationStoryboards).presentation)
            val artefacts = ArtefactService(presentationReceipts = adapter.presentationStoryboards, sdkReceipts = adapter)
            val media = MediaService(presentation = boards, artefacts = artefacts)
            val client = PresentationCreativeClient(boards, media, artefacts)
            val catalogue = client.boards(workspace, null)
            assumeTrue(catalogue !is Result.Failure || catalogue.diagnostics.none { it.code == "PRESENTATION_PIN_NOT_INSTALLED" },
                "The local standalone Presentation application is required.")
            val ref = checkNotNull(success(catalogue).items.single().presentationBoard)
            val view = success(client.openView(ref, id = "turntable", playback = true))
            val snapshot = checkNotNull(view.playback)
            assertEquals(240L, snapshot.tick)
            assertEquals(PresentationPlaybackState.PAUSED, snapshot.state)
            assertEquals("127.0.0.1", view.viewUri.host)
            val missing = assertInstanceOf(Result.Failure::class.java, client.openView(ref, "missing", playback = true))
            assertEquals("creative.storyboard-entry-time", missing.diagnostics.single().code)
        }
    }

    private fun reviewWorkspace(): WorkspaceRef {
        val root = temp.toRealPath()
        val path = Files.createDirectories(root.resolve("src/main/storyboards/atelier"))
        Files.writeString(path.parent.resolve("library.yaml"), """
            schemaVersion: 2
            library: {id: atelier, title: Atelier}
            modules:
              - {id: visualization, title: Visualization}
            boards:
              - moduleId: visualization
                id: ring-review
                version: "1.0"
                title: Ring lighting review
                subject: {namespace: atelier, id: ring-review, version: "1.0"}
                type: technical-design
                aspect: design
                document: atelier/storyboard.yaml
        """.trimIndent())
        Files.writeString(path.resolve("storyboard.yaml"), """
            schemaVersion: 3
            metadata: {id: ring-review}
            panels:
              - {id: hero, caption: Establish the hero key light}
              - {id: turntable, caption: Check the highlight across the shoulders}
            timing:
              mode: timed
              ticksPerSecond: 240
              holds:
                - {panel: hero, seconds: "1/1"}
                - {panel: turntable, seconds: "1/2"}
        """.trimIndent())
        return WorkspaceRef("atelier-review", root.toUri(), 1)
    }

    private fun <T> success(result: Result<T>): T = when (result) {
        is Result.Success -> result.value
        is Result.Failure -> error(result.diagnostics.joinToString { "${it.code}: ${it.message}" })
    }
}
