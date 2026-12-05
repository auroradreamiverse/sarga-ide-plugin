package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardActionQuery
import com.fasterxml.jackson.databind.node.ObjectNode
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.nio.file.Files
import java.nio.file.Path

@EnabledOnOs(OS.LINUX, OS.MAC)
class SdkStoryboardReviewTest {
    @TempDir
    lateinit var root: Path

    private lateinit var fixture: SdkArrivalStoryboardEvidence
    private val wire get() = fixture.replay

    @BeforeEach
    fun loadTheAuthoredArrivalBoardAndRecordedReviews() {
        fixture = SdkArrivalStoryboardEvidence(root)
    }

    @AfterEach
    fun closeWorkspaceBinding() = fixture.close()

    @Test
    fun preservesTheBoardCatalogueCursorAndVerifiedSource() {
        fixture.catalogue.put("nextCursor", "after-arrival")
        wire.respond("storyboards.query", fixture.catalogue)
        val page = value(fixture.storyboards.boards(wire.target, "next-board-page"))
        val arrival = page.items.single()
        assertEquals("Arrival", arrival.title)
        assertEquals(fixture.board, arrival.board)
        assertEquals("after-arrival", page.next)
        assertEquals("next-board-page", sdkIdeText(wire.payload(0), "cursor"))
        val source = Path.of(checkNotNull(arrival.sdkIdentity?.source))
        assertEquals(arrival.sdkIdentity?.sourceDigest, artefactDigest(source))
    }

    @Test
    fun resolvesTheExactCataloguedBoardAcrossPagesWithoutDroppingItsPanel() {
        val first = fixture.page.deepCopy().put("nextCursor", "after-header")
        first.putArray("items").add(fixture.page.items("items").first())
        val second = fixture.page.deepCopy()
        second.putArray("items").add(fixture.page.items("items").last())
        wire.respond("storyboards.query", first)
        wire.respond("storyboards.query", second)
        val board = value(fixture.storyboards.openBoard(fixture.board))
        assertEquals(fixture.board, board.board)
        assertEquals(listOf("arrival"), board.shots.map { it.id })
        assertNull(board.timing)
        assertEquals(fixture.board.identity, sdkIdeText(wire.payload(0), "boardRevision"))
        assertEquals("after-header", sdkIdeText(wire.payload(1), "cursor"))
        assertEquals(2L, wire.requestCount())
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "cursor type",
            "page changed",
            "repeated cursor",
            "missing panel",
            "repeated board",
            "foreign panel",
        ],
    )
    fun refusesIncompleteOrChangedPagedStoryboardEntries(dimension: String) {
        val header = fixture.page.items("items").first()
        val panel =
            fixture.page
                .items("items")
                .last()
                .deepCopy<ObjectNode>()
        val first = fixture.page.deepCopy().put("nextCursor", "after-header")
        first.putArray("items").add(header)
        val second = fixture.page.deepCopy()
        second.putArray("items").add(panel)
        when (dimension) {
            "cursor type" -> first.put("nextCursor", 4)
            "page changed" -> second.put("revision", "unrelated")
            "repeated cursor" -> second.put("nextCursor", "after-header")
            "missing panel" -> second.putArray("items")
            "repeated board" -> second.withArray("items").add(header)
            "foreign panel" -> panel.put("boardRevision", "unrelated")
        }
        wire.respond("storyboards.query", first)
        wire.respond("storyboards.query", second)
        assertEquals("sdk.storyboard", failure(fixture.storyboards.openBoard(fixture.board)))
    }

    @ParameterizedTest
    @ValueSource(strings = ["board open", "action list", "catalogue"])
    fun preservesTheSdkDiagnosticAtTheRequestedStoryboardBoundary(operation: String) {
        val result =
            when (operation) {
                "board open" -> {
                    wire.fail("storyboards.query", "STORYBOARD_ENTRY_UNAVAILABLE")
                    fixture.storyboards.openBoard(fixture.board) to "STORYBOARD_ENTRY_UNAVAILABLE"
                }

                "action list" -> {
                    wire.fail("storyboards.actions.list", "STORYBOARD_ACTION_UNAVAILABLE")
                    fixture.storyboards.actions(StoryboardActionQuery(fixture.board, "arrival")) to
                        "STORYBOARD_ACTION_UNAVAILABLE"
                }

                else -> {
                    wire.fail("storyboards.query", "STORYBOARD_CATALOGUE_UNAVAILABLE")
                    fixture.storyboards.boards(wire.target, null) to "STORYBOARD_CATALOGUE_UNAVAILABLE"
                }
            }
        assertEquals(result.second, failure(result.first))
    }

    @Test
    fun checksAvailabilityBeforeRequestingBoardsOrActions() {
        Files.delete(wire.scope.root.resolve("sarga.project.json"))
        assertEquals("sdk.unsupported", failure(fixture.storyboards.boards(wire.target, null)))
        assertEquals("sdk.unsupported", failure(fixture.storyboards.openBoard(fixture.board)))
        assertEquals(
            "sdk.unsupported",
            failure(fixture.storyboards.actions(StoryboardActionQuery(fixture.board, "arrival"))),
        )
        assertEquals(0L, wire.requestCount())
    }

    @Test
    fun preservesBothReviewedProfilesAndTheExactArrivalSequence() {
        wire.respond("storyboards.actions.list", fixture.offered)
        val choices = value(fixture.storyboards.actions(StoryboardActionQuery(fixture.board, "arrival")))
        assertEquals(
            mapOf("unreal.game.cutscene" to "production", "unreal.game.animatic" to "preview"),
            choices.associate {
                it.id to
                    it.profile
            },
        )
        for (choice in choices) {
            val review = checkNotNull(choice.review)
            assertEquals(choice.revision, review.planRevision)
            assertEquals(listOf("arrival"), review.entryIds)
            assertTrue(review.shotIds.isEmpty())
            assertEquals("arrival", review.sequenceId)
        }
        assertEquals("arrival", sdkIdeText(wire.payload(0), "shotId"))
        assertEquals(fixture.board.identity, sdkIdeText(wire.payload(0), "boardRevision"))
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "boardId",
            "boardRevision",
            "shotId",
            "planRevision",
            "selection board",
            "profile",
            "workflow",
            "reviewed entry",
        ],
    )
    fun refusesAnActionOrReviewForAnotherBoardShotOrProfile(field: String) {
        val action = fixture.offered.items("items").first() as ObjectNode
        val selection = action.required("selection") as ObjectNode
        when (field) {
            "planRevision" -> (action.required("reviewPlan") as ObjectNode).put(field, "different")
            "selection board" -> selection.put("boardId", "different")
            "profile" -> selection.put("profileId", "different")
            "workflow" -> selection.put("workflowRef", ":different")
            "reviewed entry" -> selection.putArray("entryIds").add("another-shot")
            else -> action.put(field, "different")
        }
        wire.respond("storyboards.actions.list", fixture.offered)
        assertEquals(
            "sdk.storyboard",
            failure(fixture.storyboards.actions(StoryboardActionQuery(fixture.board, "arrival"))),
        )
        assertEquals(1L, wire.requestCount())
    }

    @Test
    fun keepsALegacyActionWithNoSdkReviewPlan() {
        val action = fixture.offered.items("items").first() as ObjectNode
        action.putNull("reviewPlan")
        val choices = fixture.offered.putArray("items").add(action)
        assertEquals(1, choices.size())
        wire.respond("storyboards.actions.list", fixture.offered)
        val approved = value(fixture.storyboards.actions(StoryboardActionQuery(fixture.board, "arrival"))).single()
        assertNull(approved.review)
        assertEquals("production", approved.profile)
    }

    @ParameterizedTest
    @ValueSource(strings = ["ordinary JSON file", "wrong SDK host", "empty board id", "wrong receipt format"])
    fun requiresAnExactSdkBoardIdentityBeforeStoryboardActionsCanBeRead(locator: String) {
        val board = fixture.board
        val changed =
            when (locator) {
                "ordinary JSON file" -> {
                    board.copy(
                        uri =
                            wire.scope.root
                                .resolve("arrival.json")
                                .toUri(),
                    )
                }

                "wrong SDK host" -> {
                    board.copy(uri = java.net.URI("sarga://media/arrival"))
                }

                "empty board id" -> {
                    board.copy(uri = java.net.URI("sarga://storyboard/"))
                }

                else -> {
                    board.copy(format = "json")
                }
            }

        assertEquals("sdk.unsupported", failure(fixture.storyboards.openBoard(changed)))
        assertEquals("sdk.unsupported", failure(fixture.storyboards.actions(StoryboardActionQuery(changed))))
        assertEquals(0L, wire.requestCount())
    }

    @Test
    fun keepsTheBoardScopedArrivalActionsWithoutSendingAShotFilter() {
        fixture.offered.items("items").forEach { (it as ObjectNode).remove("shotId") }
        wire.respond("storyboards.actions.list", fixture.offered)
        val choices = value(fixture.storyboards.actions(StoryboardActionQuery(fixture.board)))

        assertEquals(setOf("unreal.game.cutscene", "unreal.game.animatic"), choices.map { it.id }.toSet())
        assertTrue(choices.all { it.review?.entryIds == listOf("arrival") })
        assertFalse(wire.payload(0).has("shotId"))
        assertEquals(fixture.board.identity, sdkIdeText(wire.payload(0), "boardRevision"))
    }

    private fun <T> value(result: Result<T>): T = (result as Result.Success).value

    private fun failure(result: Result<*>): String = (result as Result.Failure).diagnostics.single().code
}
