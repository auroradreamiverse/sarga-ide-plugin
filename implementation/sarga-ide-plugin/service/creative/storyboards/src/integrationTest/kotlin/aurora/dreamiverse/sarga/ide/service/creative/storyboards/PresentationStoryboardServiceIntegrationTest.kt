package aurora.dreamiverse.sarga.ide.service.creative.storyboards

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationTimelineQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import aurora.dreamiverse.sarga.ide.integration.sarga.sdk.SargaSdkAdapter
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration

class PresentationStoryboardServiceIntegrationTest {
    @TempDir
    lateinit var temp: Path

    @Test
    fun reportsTheExactMissingInstallationWithoutSelectingAnotherStoryboardOwner() {
        val workspace = authoredReview()
        val lock = Files.createDirectories(temp.resolve("gradle")).resolve("presentation.lock.json")
        val unavailable = "a".repeat(64)
        Files.writeString(
            lock,
            """{"schemaVersion":1,"pluginId":"aurora.dreamiverse.sarga.presentation",
                "version":"99.2.0-missing","manifestSha256":"$unavailable"}""",
        )
        SargaSdkAdapter().use { adapter ->
            val service = checkNotNull(StoryboardService(provider = adapter.presentationStoryboards).presentation)
            val failure = assertInstanceOf(Result.Failure::class.java, service.boards(workspace, null))
            val problem = failure.diagnostics.single()
            assertEquals("PRESENTATION_PIN_NOT_INSTALLED", problem.code)
            assertEquals(true, problem.message.contains("99.2.0-missing"))
        }
    }

    @Test
    fun selectsTheExactEntryAtTheStandaloneHostsHalfOpenTimelineBoundary() {
        val workspace = authoredReview()
        SargaSdkAdapter().use { adapter ->
            val service = checkNotNull(StoryboardService(provider = adapter.presentationStoryboards).presentation)
            val catalogue = service.boards(workspace, null)
            assumeTrue(catalogue !is Result.Failure || catalogue.diagnostics.none { it.code == "PRESENTATION_PIN_NOT_INSTALLED" },
                "The local standalone Presentation application is required.")
            val selection = checkNotNull(value(catalogue).items.single().presentationBoard)
            val view = value(service.open(selection))
            val board = checkNotNull(view.presentationBoard)
            val timing = checkNotNull(view.presentationTiming)
            assertEquals(240L, value(service.timeline(PresentationTimelineQuery(timing))).clock.ticksPerSecond)
            assertEquals("opening", value(service.shotAt(board, Duration.ofMillis(499))).id)
            assertEquals("handoff", value(service.shotAt(board, Duration.ofMillis(500))).id)
            assertEquals("handoff", value(service.shot(board, "handoff")).id)
            val end = assertInstanceOf(Result.Failure::class.java, service.shotAt(board, Duration.ofSeconds(1)))
            assertEquals("storyboard.time", end.diagnostics.single().code)
            val unknown = assertInstanceOf(Result.Failure::class.java, service.shot(board, "unpublished"))
            assertEquals("STORYBOARD_ENTRY_NOT_FOUND", unknown.diagnostics.single().code)
        }
    }

    private fun authoredReview(): WorkspaceRef {
        val workspace = temp.toRealPath()
        val path = Files.createDirectories(workspace.resolve("src/main/storyboards/observatory"))
        Files.writeString(path.parent.resolve("library.yaml"), """
            schemaVersion: 2
            library: {id: observatory, title: Observatory}
            modules:
              - {id: cinematics, title: Cinematics}
            boards:
              - moduleId: cinematics
                id: handoff
                version: "1.0"
                title: Observatory handoff
                subject: {namespace: observatory, id: handoff, version: "1.0"}
                type: technical-design
                aspect: design
                document: observatory/board.yaml
        """.trimIndent())
        Files.writeString(path.resolve("board.yaml"), """
            schemaVersion: 3
            metadata: {id: handoff}
            panels:
              - {id: opening, caption: Lock the view on the observatory}
              - {id: handoff, caption: Hand off to the reference camera}
            timing:
              mode: timed
              ticksPerSecond: 240
              holds:
                - {panel: opening, seconds: "1/2"}
                - {panel: handoff, seconds: "1/2"}
        """.trimIndent())
        return WorkspaceRef("observatory-handoff", workspace.toUri(), 1)
    }

    private fun <T> value(result: Result<T>): T = when (result) {
        is Result.Success -> result.value
        is Result.Failure -> error(result.diagnostics.joinToString { "${it.code}: ${it.message}" })
    }
}
