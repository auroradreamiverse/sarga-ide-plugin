package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaRange
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaTimebase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardActionQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardView
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.intellij.openapi.application.EDT
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.ui.components.JBLabel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.awt.Component
import java.awt.Container
import java.awt.GraphicsEnvironment
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import javax.swing.ImageIcon

internal class IntellijStoryboardPlaybackTest : IntellijSdkPlatformTestCase() {
    fun testSavedArrivalAnimaticAndCutsceneEachPlayTheirOwnVerifiedFrame() {
        assertTrue(GraphicsEnvironment.isHeadless())
        val evidence = environmentPath("SARGA_INTELLIJ_PLAYBACK_EVIDENCE")
        val host = wire(evidence.resolve("sdk-host.jsonl"))
        val workspace = URI(host.get("workspaceUri").asString)
        val snapshot = interact { requests.read { it.openProject(OpenProject(workspace)) } }
        val catalogue = interact { requests.projectStoryboards(IntellijProjectViewQuery(snapshot.workspace)) }
        val ref = catalogue.items.single { it.title == "Arrival" }.board
        val board = interact { requests.query<StoryboardView>(ref, SargaWorkflowServer::storyboard) }
        val shot = board.shots.single { it.id == "arrival" }
        val input =
            IntellijActionSubject(
                evidence = IntellijEvidenceSelection(storyboard = StoryboardActionQuery(board.board, shot.id)),
            )
        val context = interact { requests.actionContext(IntellijActionSelection(input, snapshot.workspace)) }
        val choice =
            context.actions
                .single { it.id == "storyboard.saved-media" }
                .candidates
                .single()
        val anchor = IntellijActionAnchor(null, null, snapshot.workspace)
        val results =
            listOf("04-media.frames.open.jsonl", "06-media.frames.open.jsonl").map {
                wire(evidence.resolve(it)).getAsJsonObject("result")
            }
        val attachments = IntellijStoryboardPlayback.attachments(board, shot)
        val identities =
            withWindow { window ->
                results.map { frame ->
                    val receipt = frame.getAsJsonObject("bundle").get("receiptId").asString
                    val selected = attachments.single { it.source.receiptId == receipt }
                    assertEquals(shot.id, selected.evidence.shotId)
                    assertEquals(board.revision, selected.evidence.boardRevision)
                    select("Saved Storyboard Media") { labels -> labels.single { receipt in it } }
                    interact {
                        SargaWorkflowAction.dispatchContextual(
                            project,
                            anchor,
                            "storyboard.saved-media",
                            context.scope,
                            choice,
                        )
                    }
                    val icon =
                        interact(15_000) {
                            withTimeout(12_000) {
                                var current = playerLabel(window, "Saved storyboard frame").icon as? ImageIcon
                                while (current == null) {
                                    delay(25)
                                    current = playerLabel(window, "Saved storyboard frame").icon as? ImageIcon
                                }
                                current
                            }
                        }
                    val expected = frame.getAsJsonObject("content")
                    val png = Path.of(icon.description)
                    assertEquals(Path.of(URI(expected.get("uri").asString)), png)
                    val digest = storyboardFileDigest(png)
                    assertEquals(expected.get("digest").asString, digest)
                    assertTrue(
                        playerLabelOnEdt(window, "Timecode").contains("frames ${frame.get("sourceFrame").asLong}"),
                    )
                    digest
                }
            }
        assertEquals(2, identities.distinct().size)
    }

    fun testPlaybackClockKeepsAnUnavailableFrameBetweenPublishedRanges() {
        val evidence = environmentPath("SARGA_INTELLIJ_PLAYBACK_EVIDENCE")
        val item =
            wire(evidence.resolve("03-media.query.jsonl"))
                .getAsJsonObject("result")
                .getAsJsonArray("items")
                .single()
                .asJsonObject
        val rate = decode<MediaTimebase>(item.get("timebase"))
        val first = decode<MediaRange>(item.getAsJsonArray("availableRanges").single())
        val afterGap = MediaRange("frames", first.endExclusive + 1, first.endExclusive + 2)
        val clock = checkNotNull(IntellijPlaybackClock.create(rate, listOf(first, afterGap)))
        assertTrue(clock.available(first.start))
        assertEquals(listOf(first.endExclusive..first.endExclusive), clock.gaps)
        assertFalse(clock.available(first.endExclusive))
        assertEquals(afterGap.start, clock.atSeconds(2 * clock.secondsPerUnit))
        assertEquals("00:00:00.041", clock.timecode(first.endExclusive))
    }

    private suspend fun playerLabel(
        window: ToolWindow,
        label: String,
    ): JBLabel =
        withContext(Dispatchers.EDT) {
            val component = checkNotNull(window.contentManager.selectedContent).component
            labels(component).single { it.accessibleContext.accessibleName == label }
        }

    private fun playerLabelOnEdt(
        window: ToolWindow,
        label: String,
    ): String = interact { withContext(Dispatchers.EDT) { playerLabel(window, label).text } }

    private fun labels(component: Component): Sequence<JBLabel> =
        sequence {
            if (component is JBLabel) yield(component)
            if (component is Container) for (child in component.components) yieldAll(labels(child))
        }

    private fun <T> withWindow(use: (ToolWindow) -> T): T {
        val windows = ToolWindowManager.getInstance(project)
        val previous = windows.getToolWindow("Sarga")
        val window = previous ?: windows.registerToolWindow("Sarga") { canCloseContent = true }
        try {
            return use(window)
        } finally {
            if (previous == null) windows.unregisterToolWindow("Sarga")
        }
    }

    private fun wire(path: Path): JsonObject = JsonParser.parseString(Files.readString(path)).asJsonObject
}
