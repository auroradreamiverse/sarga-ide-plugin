package aurora.dreamiverse.sarga.ide.contract.shared.contracts

import com.google.gson.Gson
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

class ReviewedMediaContractsTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun keepsTheBlenderProductAndPlaneSeparateInTheRenderChoice() {
        // Sarga's reopened review-frame scene advertises this exact render option on Blender 5.2.3.
        val option =
            MediaRenderChoice(
                "1b0082660dde45af02aceecc185f64b5fac46ef782a5b7ac697081c8775f54d9",
                "9bbb64b3003ae66df4efed907b33c49b1eb2e97f45204266a4a6a45efe5b1cc8",
                "c1e866685a157835c8ddafa14ab0427c3175088b1b04b51a9918999bbbd3e06c",
                "d86ab9708e51759d38b7b1ba7f33c6645a887617ec30b207fd841dd23c94073c",
                "main",
                "main",
                listOf("beauty"),
                "sarga.blender.render-tool",
                "7574ea6edbeb7d4da44c7f0098cdeb78ae254413f63521af971027ea02876441",
                MediaTimebase("f06089058afb9d9a062f8b62dc0cad243ca10f632379a3a6545fe9450e2ad4c5", "frames", 1, 24),
                listOf(MediaRange("frames", 0, 1)),
                listOf("png"),
                emptyList(),
                null,
            )
        val wire = Gson()
        val restored = wire.fromJson(wire.toJson(option), MediaRenderChoice::class.java)
        assertEquals(option, restored)
        assertNotEquals(restored.id, restored.revision)
        assertNotEquals(restored.graphRevision, restored.inputRevision)
        assertNotEquals(restored.profile, restored.profileRevision)
        assertEquals("main", restored.pass)
        assertEquals("main", restored.product)
        assertEquals("beauty", restored.planes.single())
        assertEquals(listOf("png"), restored.formats)
        assertEquals(24L, restored.clock.denominator)
        assertEquals(0L, restored.ranges.single().start)
        assertEquals(1L, restored.ranges.single().endExclusive)
        assertTrue(restored.prerequisites.isEmpty())
        assertNull(restored.review)
    }

    @Test
    fun keepsArrivalAnimaticAndCutsceneReceiptsDistinctForTheSameFrame() {
        // Both captured results came from the Arrival board and frame 8 on the same timeline.
        val animatic =
            arrivalPreview(
                "preview",
                "df1735bdb3268831f0739834590e04518ef471c9cdc96d636521d8b7950c82dd",
                "85c47a293d231d1eb2d5dbde6a2af558335515d1c766b994b999baa7c48b5651",
                "c7be28e5-c5d4-4d80-9942-123ecce5cce8",
                "e6d253c595c8514afaa41d209f8a7dac4bd6509cd574c2898502c82de2068305",
                "animatic",
            )
        val cutscene =
            arrivalPreview(
                "production",
                "81f2e633e726213cffa38c1c59fa0d4923d291e3b7d493f014c5b1a2e8b421dd",
                "ea0003fca59ad63ac946ff8e3bac8ce615de26fc7db3d74eea1955cdb768462d",
                "a5bda20c-1b59-4461-b698-9115a0c3d444",
                "189b8793b86bbd7a85c7892803dd959a267e9fe102ca65957595142883025cad",
                "cutscene",
            )
        val wire = Gson()
        val outputs = wire.fromJson(wire.toJson(arrayOf(animatic, cutscene)), Array<SavedStoryboardPreview>::class.java)
        val preview = outputs.single { it.profileId == "preview" }
        val production = outputs.single { it.profileId == "production" }
        assertEquals(animatic, preview)
        assertEquals(cutscene, production)
        assertEquals(preview.boardId, production.boardId)
        assertEquals(preview.boardRevision, production.boardRevision)
        assertEquals(preview.entryId, production.shotId)
        assertEquals(preview.sourceRefs, production.sourceRefs)
        assertEquals(preview.timebase, production.timebase)
        assertEquals(listOf(MediaRange("frames", 8, 9)), preview.ranges)
        assertEquals(preview.ranges, production.ranges)
        assertEquals("available", preview.availability)
        assertNotEquals(preview.profileRevision, production.profileRevision)
        assertNotEquals(preview.actionRevision, production.actionRevision)
        assertNotEquals(preview.operationId, production.operationId)
        assertNotEquals(preview.content.receiptId, production.content.receiptId)
        assertNotEquals(preview.content.digest, production.content.digest)
        assertEquals("unreal.storyboard.media", production.content.format)
        assertEquals("cutscene", production.effectiveSettings["kind"])
        assertEquals(root.resolve("cutscene-frames").toUri(), production.content.uri)
    }

    @Test
    fun keepsTheResolvedHarbourVoiceCueOnItsAuthoredReactionPanel() {
        val selection =
            StoryboardTimingSelection(
                "storyboard:harbour-review@1.0.0:4bb0162c708e14482e89f3b1dde7c90c99074758c13ba236d3a631d181540db5",
                "48c24a2605243906e88aa50d996add3e022376928c25d94095b971e6f89b44f0",
                "01fc51a5fb5cb0be4a16c834bacb7cb84422dbad9b4c41a618be41241007fcc9",
                "review-playback",
                "5b153b746fa4db6318127bb95350cad9a2245357c7e0893d65532194e7b07af1",
                "0c9899015a332fb23c6cb232ca9c6ff81e7f73669f0d7f0a8967f83d5b64ad12",
                "43fdbb424ee92c653f614f998065f9d8bc90a0493b3a2fbb6125ab606722bb91",
            )
        val timing =
            StoryboardTiming(
                selection,
                StoryboardClock(4, 0),
                "6c3ae5bd079bd21e208e0e4a9f218087218135e778f25388054affc526190951",
            )
        val wire = Gson()
        val restored = wire.fromJson(wire.toJson(timing), StoryboardTiming::class.java)
        val cue = StoryboardCuePosition("voice", "reading", 45, 4)
        val voice = wire.fromJson(wire.toJson(cue), StoryboardCuePosition::class.java)
        val arrival = StoryboardTickRange(40, 44)
        val reaction = StoryboardTickRange(44, 48)
        val returned = StoryboardTickRange(48, 52)
        assertEquals(selection, restored.selection)
        assertEquals(timing.resolvedRevision, restored.resolvedRevision)
        assertEquals("review-playback", restored.selection.profileId)
        assertEquals(4L, restored.clock?.ticksPerSecond)
        assertEquals(0L, restored.clock?.originTick)
        assertFalse(44L in arrival)
        assertFalse(43L in reaction)
        assertTrue(44L in reaction)
        assertEquals("voice", voice.cueId)
        assertEquals("reading", voice.trackId)
        assertTrue(voice.tick in reaction)
        assertTrue(voice.tick + checkNotNull(voice.durationTicks) in returned)
    }

    @Test
    fun carriesTheReviewedArrivalCutscenePlanAndExactSequence() {
        val revision = "bca8e3172b68c1a710fc904afb8b917a5317cb75c1b1d2c7ac06a88ea696b3f2"
        val boardRevision = "e687a3f4d73a2eba0820d5a08cecbff5fe9016989eb0ee2eae66f609fe219945"
        val workspace = WorkspaceRef("arrival-relocated", root.toUri(), 1)
        val board =
            ArtefactRef(
                root.resolve("src/main/storyboards/route.json").toUri(),
                "sdk-storyboard",
                boardRevision,
                null,
                null,
                null,
            )
        val plan =
            StoryboardActionReview(
                "board-action.c174d1c566d2f760d0fb2932ad044d5e8474e5fb991258e715567764e1627e5b",
                revision,
                emptyList(),
                listOf("arrival"),
                "arrival",
            )
        val action =
            StoryboardAction(
                "unreal.game.cutscene",
                revision,
                boardRevision,
                null,
                "production",
                ":unreal",
                emptyList(),
                plan,
            )
        val grant = ActionGrant(workspace, "storyboard.run", true, revision, "Review Arrival cutscene")
        val request = StoryboardProductionRequest(board, action, grant)
        val wire = Gson()
        val restored = wire.fromJson(wire.toJson(request), StoryboardProductionRequest::class.java)
        val selected = restored.action
        val reviewed = checkNotNull(selected.review)
        assertEquals("unreal.game.cutscene", selected.id)
        assertEquals(restored.board.identity, selected.boardRevision)
        assertNull(selected.shotId)
        assertEquals("production", selected.profile)
        assertEquals(":unreal", selected.producingTarget)
        assertTrue(selected.prerequisites.isEmpty())
        assertEquals(selected.revision, reviewed.planRevision)
        assertEquals(restored.grant.selectionFingerprint, reviewed.planRevision)
        assertEquals(plan.planId, reviewed.planId)
        assertTrue(reviewed.shotIds.isEmpty())
        assertEquals(listOf("arrival"), reviewed.entryIds)
        assertEquals(reviewed.entryIds.single(), reviewed.sequenceId)
    }

    private fun arrivalPreview(
        profile: String,
        profileRevision: String,
        actionRevision: String,
        operation: String,
        digest: String,
        kind: String,
    ): SavedStoryboardPreview =
        SavedStoryboardPreview(
            "storyboard:neutral-unreal-sequence@1:87e12e56721530ec6f5791bb9f664b43f81a9fcdf8d5d4ecc6c1851c1f2ce865",
            "e687a3f4d73a2eba0820d5a08cecbff5fe9016989eb0ee2eae66f609fe219945",
            "arrival",
            "arrival",
            listOf(root.resolve("src/main/storyboards/route.json").toUri()),
            StoryboardPreviewContent(
                root.resolve("$kind-frames").toUri(),
                digest,
                "$operation.stage.05c8aea2fda6bffb60c57985168220a0faef1a3311113e14a81f1af4c9a0dbcc.1",
                "unreal.storyboard.media",
            ),
            actionRevision,
            profile,
            profileRevision,
            mapOf("kind" to kind, "sequenceId" to "arrival", "mediaFormat" to "png-sequence"),
            operation,
            "available",
            MediaTimebase("f2c60ae59788a31a2107b23ee6db23754da45f341395fb829cf29efdb777cc1f", "frames", 1, 24),
            listOf(MediaRange("frames", 8, 9)),
        )
}
