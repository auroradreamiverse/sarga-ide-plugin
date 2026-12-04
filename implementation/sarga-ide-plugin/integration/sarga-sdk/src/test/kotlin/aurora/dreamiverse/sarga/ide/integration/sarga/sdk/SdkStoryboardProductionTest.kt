package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardAction
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardActionContext
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardActionReview
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardProductionRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardNativeSequence
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test
import java.net.URI

class SdkStoryboardProductionTest {
    @Test
    fun sendsTheExactReviewedEntryAndKeepsTheLegacyWholeBoardShape() {
        val board = ArtefactRef(URI("sarga://storyboard/board"), "sdk-storyboard", "board-1", null, null, null)
        val grant = ActionGrant(WorkspaceRef("fixture", URI("file:///sample"), 1), "storyboard.run", true, "graph", "approved")
        val context = StoryboardActionContext("board", "board-1", ":boards", ":preview", "graph", "default",
            "profile-1", "inputs-1", emptyList(), listOf("arrival"), emptyMap())
        val action = StoryboardAction("page", "action-1", "board-1", "arrival", "default", ":preview", emptyList(),
            StoryboardActionReview("plan", "action-1"), context)
        val request = StoryboardProductionRequest(board, action, grant)
        val reviewed = storyboardProductionPayload(request, "board", "user-approved")
        assertEquals(mapOf("planId" to "plan", "planRevision" to "action-1", "authorizationRef" to "user-approved"), reviewed["review"])
        assertEquals(listOf("arrival"), reviewed["entryIds"])
        assertEquals(emptyList<String>(), reviewed["shotIds"])
        assertEquals("action-1", reviewed["actionRevision"])
        val sequence = StoryboardNativeSequence("sarga.unreal.cutscene@1", "project", "project-1", "unreal",
            "sequence", "sequence-1", "Game", "default", "profile-1", "/Game/Sequence.Sequence", "/Game/Level.Level",
            "/Game/Preset.Preset", "png-sequence", 1, 8, 9, 24, 0, emptyMap(), mapOf("arrival" to "entry-1"))
        val native = request.copy(action = action.copy(selection = context.copy(nativeSequence = sequence)))
        assertEquals("sequence", storyboardProductionPayload(native, "board", "user-approved")["sequenceId"])
        val legacy = storyboardProductionPayload(request.copy(action = action.copy(shotId = null, reviewPlan = null,
            selection = null)), "board", "legacy")
        assertEquals(mapOf("planId" to "page", "planRevision" to "action-1", "authorizationRef" to "legacy"), legacy["review"])
        assertFalse("entryIds" in legacy)
    }
}
