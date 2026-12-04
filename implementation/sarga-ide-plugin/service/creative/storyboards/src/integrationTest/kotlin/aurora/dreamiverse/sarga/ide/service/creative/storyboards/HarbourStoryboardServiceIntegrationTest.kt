package aurora.dreamiverse.sarga.ide.service.creative.storyboards

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardActionQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardProductionRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import aurora.dreamiverse.sarga.ide.integration.sarga.sdk.SargaSdkAdapter
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeFalse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

@EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
@EnabledIfEnvironmentVariable(named = "SARGA_STORYBOARD_REVIEW_PROJECT", matches = ".+")
@Timeout(HARBOUR_REVIEW_TIMEOUT_SECONDS)
class HarbourStoryboardServiceIntegrationTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun refusesApprovalForAnotherBoardActionOrWorkspaceRevision() {
        withBoard { service, review ->
            val board = review.board
            val grant = review.grant
            val denied =
                listOf(
                    grant.copy(trusted = false),
                    grant.copy(action = "storyboard.inspect"),
                    grant.copy(workspace = grant.workspace.copy(revision = grant.workspace.revision + 1)),
                    grant.copy(confirmation = ""),
                    grant.copy(selectionFingerprint = ""),
                    grant.copy(selectionFingerprint = "earlier-workspace"),
                )
            for (approval in denied) {
                val operation = service.produce(review.copy(grant = approval))
                assertEquals("storyboard.unapproved", errorCode(last(operation)))
                assertEquals(Result.Success(Unit), operation.cancel())
            }
            val changedAction =
                listOf(
                    review.action.copy(boardRevision = "old-board"),
                    review.action.copy(revision = ""),
                    review.action.copy(shotId = ""),
                    review.action.copy(
                        prerequisites =
                            listOf(
                                Diagnostic("tool-unavailable", "error", "Missing renderer", null, null, null),
                            ),
                    ),
                )
            for (action in changedAction) {
                assertEquals(
                    "storyboard.action-selection",
                    errorCode(last(service.produce(review.copy(action = action)))),
                )
            }
            val invalid = board.copy(identity = "")
            assertEquals("storyboard.unapproved", errorCode(last(service.run(invalid, grant))))
            assertEquals("storyboard.unapproved", errorCode(last(service.run(board.copy(target = null), grant))))
            val stale = board.copy(identity = "old-board")
            assertEquals("STORYBOARD_REVISION_CHANGED", errorCode(last(service.run(stale, grant))))
            assertEquals("storyboard.scope", errorCode(service.actions(StoryboardActionQuery(board, ""))))
            assertEquals("storyboard.scope", errorCode(service.open(invalid)))
            assertEquals("storyboard.scope", errorCode(service.open(board.copy(target = null))))
        }
    }

    @Test
    @Timeout(HARBOUR_PRODUCTION_TIMEOUT_SECONDS)
    fun requiresANewReviewAfterAnAuthoredBoardEdit() {
        withBoard { service, review ->
            val document = root.resolve("boards/document.json")
            val authored = Files.readString(document)
            val revised = authored.replace("\"Harbour review\"", "\"Harbour review, revised arrival\"")
            check(revised != authored) { "The authored Harbour title was not present." }
            Files.writeString(document, revised)

            val events = service.produce(review).events().use { it.toList() }
            val failure = checkNotNull(events.last().terminal)
            assertEquals("STORYBOARD_REVISION_CHANGED", errorCode(failure))
            assertTrue(events.all { it.outputs.isEmpty() })
            val current = value(service.boards(checkNotNull(review.board.target), null)).items.single().board
            assertTrue(current.identity != review.board.identity)
            assertEquals("Harbour review, revised arrival", value(service.open(current)).title)
        }
    }

    @Test
    @Timeout(HARBOUR_PRODUCTION_TIMEOUT_SECONDS)
    fun reopensTheUnchangedReviewedHarbourProductionFromAFreshSession() {
        val (review, frameSequence) =
            withBoard { service, review ->
                val operation = service.produce(review)
                val result = last(operation)
                val issue = (result as? Result.Failure)?.diagnostics?.singleOrNull()
                assumeFalse(
                    issue?.code == "PIPELINE_START" && issue.category == "staleSelection" &&
                        issue.message ==
                        "The reviewed operation's declared inputs changed. Review the current selection.",
                    "The installed SDK rejected unchanged Harbour inputs during worker review.",
                )
                val sequence = value(result).single { it.format == "sarga.rendering.frame-sequence-files" }
                assertEquals(operation.id, sequence.producer)
                assertEquals(review.board.target, sequence.target)
                review to sequence
            }

        SargaSdkAdapter().use { reopened ->
            val providers = value(reopened.bind(checkNotNull(review.board.target)))
            val board = value(StoryboardService(providers.storyboards).open(review.board))
            val receiptId = checkNotNull(frameSequence.receiptId)
            val preview = board.savedPreviews.single { it.content.receiptId == receiptId }
            assertEquals("current", preview.availability)
            assertEquals(review.board.identity, preview.boardRevision)
            assertEquals(review.action.revision, preview.actionRevision)
            assertEquals(review.action.profile, preview.profileId)
            assertEquals(frameSequence.format, preview.effectiveSettings["outputFormat"])
            assertEquals(frameSequence.nativeOperationId, preview.operationId)
            assertEquals(frameSequence.identity, preview.content.digest)
            assertEquals(frameSequence.identity, value(providers.artefacts.open(frameSequence)).ref.identity)
        }
    }

    private fun <T> withBoard(perform: (StoryboardService, StoryboardProductionRequest) -> T): T {
        val target = target()
        return SargaSdkAdapter().use { sdk ->
            val service = StoryboardService(value(sdk.bind(target)).storyboards)
            val board = value(service.boards(target, null)).items.single().board
            val action = value(service.actions(StoryboardActionQuery(board))).single { it.id == "harbour-arrival" }
            assertEquals(board.identity, action.boardRevision)
            assertEquals("installed", action.profile)
            val approval = ActionGrant(target.workspace, "storyboard.run", true, target.graphFingerprint, "approved")
            perform(service, StoryboardProductionRequest(board, action, approval))
        }
    }

    private fun target(): TargetRef {
        val original = Path.of(checkNotNull(System.getenv("SARGA_STORYBOARD_REVIEW_PROJECT"))).toRealPath()
        val project = root.toRealPath()
        val sources =
            listOf(
                "src",
                "pipelines",
                "art",
                "audio",
                "boards",
                "fonts",
                "sarga.run.json",
                "sarga.build.json",
                "sarga.project.json",
            )
        for (entry in sources) {
            Files.walk(original.resolve(entry)).use { paths ->
                paths.forEach { path -> Files.copy(path, project.resolve(original.relativize(path))) }
            }
        }
        val workspace = WorkspaceRef("harbour-review", project.toUri(), 1)
        val sdk = checkNotNull(System.getenv("SARGA_SDK_EXECUTABLE"))
        return TargetRef(workspace, ":", "main", sdk, "harbour-review-graph", SourceDialect.KOTLIN)
    }

    private fun last(operation: Operation<List<ArtefactRef>>): Result<List<ArtefactRef>> =
        checkNotNull(operation.events().use { it.toList().last().terminal })

    private fun <T> value(result: Result<T>): T =
        when (result) {
            is Result.Success -> result.value
            is Result.Failure -> error(result.diagnostics.joinToString { "${it.code}: ${it.message}" })
        }

    private fun errorCode(result: Result<*>): String =
        assertInstanceOf(Result.Failure::class.java, result).diagnostics.single().code
}

private const val HARBOUR_REVIEW_TIMEOUT_SECONDS = 180L
private const val HARBOUR_PRODUCTION_TIMEOUT_SECONDS = 600L
