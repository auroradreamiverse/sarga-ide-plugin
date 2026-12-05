package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaRange
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardActionQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardCuePosition
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardProductionRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardTickRange
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import java.nio.file.Path
import javax.imageio.ImageIO

@EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
class SdkStoryboardIntegrationTest {
    @Test
    @EnabledIfEnvironmentVariable(named = "SARGA_LOTUSRING_PROJECT", matches = ".+")
    fun reopensTheSelectedLotusBoardAndVerifiesTheHeroStillAgainstItsFile() {
        val root = Path.of(checkNotNull(System.getenv("SARGA_LOTUSRING_PROJECT"))).toRealPath()
        val projectDigest = sdkFixtureDigest(root.resolve("sarga.project.json"))
        val target =
            TargetRef(
                WorkspaceRef("lotus-editorial", root.toUri(), 1L),
                ":lotus-ring-production",
                "storyboards",
                checkNotNull(System.getenv("SARGA_SDK_EXECUTABLE")),
                projectDigest,
                SourceDialect.KOTLIN,
            )
        val selection =
            SargaSdkAdapter().use { adapter ->
                val boards = value(adapter.bind(target)).storyboards
                val page = value(boards.boards(target, null))
                assertTrue(page.revision.isNotBlank())
                page.items.single { it.title == "Lotus Diamond Ring Production" }.board
            }

        SargaSdkAdapter().use { reopened ->
            val boards = value(reopened.bind(target)).storyboards
            val view = value(boards.openBoard(selection))
            assertEquals(selection, view.board)
            assertEquals(selection.identity, checkNotNull(view.sdkIdentity).sourceDigest)
            val heroGroup = view.groups.single { it.id == "product-010-hero" }
            assertEquals("product-hero", heroGroup.parent)
            val hero = view.shots.single { it.id == heroGroup.entries.single() }
            val still = hero.media.single()
            val image = Path.of(still.uri)
            assertEquals("product_hero_key.png", image.fileName.toString())
            assertTrue(image.toRealPath().startsWith(root))
            assertEquals(still.identity, sdkFixtureDigest(image))

            val changed = boards.openBoard(selection.copy(identity = projectDigest)) as Result.Failure
            assertEquals("STORYBOARD_REVISION_CHANGED", changed.diagnostics.single().code)
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "SARGA_UNREAL_STORYBOARD_PROJECT", matches = ".+")
    fun reopensDistinctUnrealCutsceneAndAnimaticFramesFromTheAuthoredShot() {
        val target = arrivalTarget("SARGA_UNREAL_STORYBOARD_PROJECT")
        val root = Path.of(target.workspace.root)
        val selection =
            SargaSdkAdapter().use { adapter ->
                val boards = value(adapter.bind(target)).storyboards
                value(boards.boards(target, null)).items.single { it.title == "Arrival" }.board
            }

        SargaSdkAdapter().use { adapter ->
            val providers = value(adapter.bind(target))
            val storyboard = value(providers.storyboards.openBoard(selection))
            val arrival = storyboard.shots.single { it.id == "arrival" }
            val receipts = arrival.media.filter { it.format == "unreal.storyboard.media" }
            val receiptIds = receipts.map { checkNotNull(it.receiptId) }.toSet()
            assertEquals(receipts.size, receiptIds.size)
            val previews = arrival.savedPreviews.associateBy { it.content.receiptId }
            assertEquals(receiptIds, previews.keys)
            assertTrue(storyboard.savedPreviews.containsAll(arrival.savedPreviews))
            val requestedFrame = 8L
            val kinds =
                receipts.map { receipt ->
                    val saved = previews.getValue(receipt.receiptId)
                    assertEquals(receipt.identity, saved.content.digest)
                    assertEquals(receipt.nativeOperationId, saved.operationId)
                    assertEquals(arrival.id, saved.entryId)
                    assertEquals(storyboard.revision, saved.boardRevision)
                    val request = MediaRequest(target, receipt, "main", requestedFrame, requestedFrame, null, null)
                    val view = value(providers.media.preview(request))
                    assertEquals(receipt, view.source)
                    assertEquals(listOf(MediaRange("frames", requestedFrame, requestedFrame + 1)), view.availableRanges)
                    val preview = checkNotNull(view.preview)
                    val file = Path.of(preview.uri)
                    val png = checkNotNull(ImageIO.read(file.toFile()))
                    assertTrue(file.toRealPath().startsWith(root))
                    assertEquals(sdkFixtureDigest(file), preview.identity)
                    assertTrue(png.width > 0 && png.height > 0)
                    val earlier = request.copy(firstFrame = requestedFrame - 1, lastFrame = requestedFrame - 1)
                    val unavailable = value(providers.media.preview(earlier))
                    assertNull(unavailable.preview)
                    assertTrue(unavailable.diagnostics.any { it.code == "media.preview-unavailable" })
                    view.settings.getValue("kind")
                }
            assertEquals(setOf("cutscene", "animatic"), kinds.toSet())
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "SARGA_GROUPED_ARRIVAL_PROJECT", matches = ".+")
    fun reopensTheAuthoredArrivalGroupDescriptionAndReadingOrder() {
        val target = arrivalTarget("SARGA_GROUPED_ARRIVAL_PROJECT")
        val selection =
            SargaSdkAdapter().use { adapter ->
                val boards = value(adapter.bind(target)).storyboards
                value(boards.boards(target, null)).items.single { it.title == "Arrival" }.board
            }

        SargaSdkAdapter().use { adapter ->
            val storyboard = value(value(adapter.bind(target)).storyboards.openBoard(selection))
            val sequence = storyboard.groups.single { it.id == "arrival-sequence" }
            val pickups = storyboard.groups.single { it.id == "arrival-pickups" }
            assertNull(sequence.parent)
            assertEquals(sequence.id, pickups.parent)
            assertEquals(listOf("arrival"), sequence.entries)
            assertEquals(listOf("arrival-pickup"), pickups.entries)
            assertEquals("Alternate framing of the Arrival shot.", pickups.description)
            assertEquals(listOf("arrival", "arrival-pickup"), storyboard.shots.map { it.id })
            assertEquals(selection.identity, storyboard.sdkIdentity?.sourceDigest)
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "SARGA_UNREAL_STORYBOARD_PRODUCTION_PROJECT", matches = ".+")
    fun producesTheReviewedUnrealCutsceneAndAnimaticForTheAuthoredEntry() {
        val target = arrivalTarget("SARGA_UNREAL_STORYBOARD_PRODUCTION_PROJECT")
        val grant = ActionGrant(target.workspace, "storyboard.run", true, target.graphFingerprint, "approved")
        SargaSdkAdapter().use { adapter ->
            val providers = value(adapter.bind(target))
            val boards = providers.storyboards
            val board = value(boards.boards(target, null)).items.single { it.title == "Arrival" }.board
            val choices = value(boards.actions(StoryboardActionQuery(board, "arrival")))
            assertEquals(setOf("unreal.game.cutscene", "unreal.game.animatic"), choices.map { it.id }.toSet())
            val recorded =
                choices.map { action ->
                    val review = checkNotNull(action.review)
                    assertEquals(emptyList<String>(), review.shotIds)
                    assertEquals(listOf("arrival"), review.entryIds)
                    assertEquals("arrival", review.sequenceId)
                    assertEquals(action.revision, review.planRevision)
                    val request = StoryboardProductionRequest(board, action, grant)
                    val forged = action.copy(review = review.copy(planRevision = "0".repeat(64)))
                    val rejected = courseTerminal(boards.produce(request.copy(action = forged))) as Result.Failure
                    assertEquals("STORYBOARD_PRODUCTION_STALE", rejected.diagnostics.single().code)
                    val output = value(courseTerminal(boards.produce(request))).single()
                    val saved = value(providers.artefacts.open(output))
                    assertTrue(saved.sources.any { it.path.endsWith("/src/main/storyboards/route.json") })
                    assertEquals("unreal.storyboard.media", output.format)
                    checkNotNull(output.receiptId)
                }
            assertEquals(2, recorded.toSet().size)
            val shot = value(boards.openBoard(board)).shots.single { it.id == "arrival" }
            assertTrue(shot.media.mapNotNull { it.receiptId }.containsAll(recorded))
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "SARGA_UNREAL_STORYBOARD_PRODUCTION_PROJECT", matches = ".+")
    fun rejectsChangedArrivalReviewsAndReopensTheOriginalSavedFrames() {
        val target = arrivalTarget("SARGA_UNREAL_STORYBOARD_PRODUCTION_PROJECT")
        val grant = ActionGrant(target.workspace, "storyboard.run", true, target.graphFingerprint, "reviewed Arrival")
        val selected =
            SargaSdkAdapter().use { adapter ->
                val boards = value(adapter.bind(target)).storyboards
                val board = value(boards.boards(target, null)).items.single { it.title == "Arrival" }.board
                val before = value(boards.openBoard(board))
                val action =
                    value(boards.actions(StoryboardActionQuery(board, "arrival"))).single {
                        it.id == "unreal.game.animatic"
                    }
                val review = checkNotNull(action.review)
                val approved = StoryboardProductionRequest(board, action, grant)
                val wrongSequence = action.copy(review = review.copy(sequenceId = "unlisted-sequence"))
                val unspecified = courseTerminal(boards.run(board, grant)) as Result.Failure
                assertEquals("storyboard.action-required", unspecified.diagnostics.single().code)

                val invalid =
                    listOf(
                        approved.copy(grant = grant.copy(trusted = false)) to "storyboard.unapproved",
                        approved.copy(action = action.copy(profile = "unlisted-profile")) to
                            "STORYBOARD_PRODUCTION_STALE",
                        approved.copy(action = action.copy(revision = "0".repeat(64))) to "STORYBOARD_PRODUCTION_STALE",
                        approved.copy(action = wrongSequence) to "STORYBOARD_PRODUCTION_STALE",
                    )
                for ((request, code) in invalid) {
                    val terminal = boards.produce(request).events().use { it.toList().last() }
                    assertEquals(OperationPhase.FAILED, terminal.phase)
                    assertEquals(code, (terminal.terminal as Result.Failure).diagnostics.single().code)
                    assertTrue(terminal.outputs.isEmpty())
                }
                before
            }
        val original = selected.shots.single { it.id == "arrival" }.savedPreviews
        assertTrue(original.isNotEmpty())
        SargaSdkAdapter().use { reopened ->
            val boards = value(reopened.bind(target)).storyboards
            val current = value(boards.openBoard(selected.board))
            assertEquals(selected.revision, current.revision)
            assertEquals(original, current.shots.single { it.id == "arrival" }.savedPreviews)
        }
    }

    @Test
    @Timeout(TIMED_HARBOUR_TIMEOUT)
    @EnabledIfEnvironmentVariable(named = "SARGA_TIMED_STORYBOARD_PROJECT", matches = ".+")
    fun resolvesTheAdmittedHarbourBoardAndRecordedVoiceCue() {
        val root = Path.of(checkNotNull(System.getenv("SARGA_TIMED_STORYBOARD_PROJECT"))).toRealPath()
        val target =
            TargetRef(
                WorkspaceRef("timed-harbour", root.toUri(), 1L),
                ":",
                "main",
                checkNotNull(System.getenv("SARGA_SDK_EXECUTABLE")),
                sdkFixtureDigest(root.resolve("sarga.project.json")),
                SourceDialect.KOTLIN,
            )
        SargaSdkAdapter().use { adapter ->
            val boards = value(adapter.bind(target)).storyboards
            val selected = value(boards.boards(target, null)).items.single { it.title == "Harbour review" }
            val view = value(boards.openBoard(selected.board))
            val timing = checkNotNull(view.timing)
            assertEquals(selected.revision, timing.selection.boardRevision)
            assertEquals("review-playback", timing.selection.profileId)
            val clock = checkNotNull(timing.clock)
            assertEquals(HARBOUR_TICKS_PER_SECOND, clock.ticksPerSecond)
            assertEquals(0L, clock.originTick)
            assertTrue(checkNotNull(timing.resolvedRevision).isNotBlank())
            val arrival = view.shots.single { it.id == "arrival" }
            assertEquals(
                StoryboardTickRange(HARBOUR_START_TICK, HARBOUR_START_TICK + HARBOUR_TICKS_PER_SECOND),
                arrival.resolvedRange,
            )
            val reaction = view.shots.single { it.id == "reaction" }
            assertEquals(
                StoryboardCuePosition("voice", "reading", HARBOUR_VOICE_TICK, HARBOUR_TICKS_PER_SECOND),
                reaction.resolvedCues.single(),
            )
        }
    }

    private fun arrivalTarget(environment: String): TargetRef {
        val root = Path.of(checkNotNull(System.getenv(environment))).toRealPath()
        return TargetRef(
            WorkspaceRef("arrival-storyboard", root.toUri(), 1L),
            ":",
            "boards",
            checkNotNull(System.getenv("SARGA_SDK_EXECUTABLE")),
            sdkFixtureDigest(root.resolve("sarga.project.json")),
            SourceDialect.KOTLIN,
        )
    }

    private fun <T> value(result: Result<T>): T =
        when (result) {
            is Result.Success -> result.value
            is Result.Failure -> error(result.diagnostics.joinToString { it.message })
        }
}

private const val TIMED_HARBOUR_TIMEOUT = 600L
private const val HARBOUR_START_TICK = 40L
private const val HARBOUR_TICKS_PER_SECOND = 4L
private const val HARBOUR_VOICE_TICK = 45L
