package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardAction
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardActionQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardProductionRequest
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.ObjectNode
import java.nio.file.Files
import java.nio.file.Path

/** SDK records for the authored Arrival storyboard and its two qualified Unreal profiles. */
internal class SdkArrivalStoryboardEvidence(
    root: Path,
) : AutoCloseable {
    val replay = SdkRequestReplay(root, "boards")
    val storyboards = SdkStoryboards(replay.channel)
    val catalogue = storyboardFixture("arrival-catalogue.json")
    val page = storyboardFixture("arrival-entry-page.json")
    val offered = storyboardFixture("arrival-actions.json")
    val board: ArtefactRef
    val grant: ActionGrant

    init {
        replay.announceSession(GENERATION)
        val project = replay.scope.root
        Files.writeString(project.resolve("sarga.project.json"), """{"targets":[{"id":":boards"}]}""")
        val header = catalogue.items("items").single()
        val authored = project.resolve(sdkIdeText(header.required("source"), "path"))
        Files.createDirectories(authored.parent)
        checkNotNull(javaClass.getResourceAsStream("/sdk-storyboard-production/arrival-route.json"))
            .use { Files.copy(it, authored) }
        val view = SdkStoryboardRecords(replay.scope, replay.target).board(header)
        check(view.sdkIdentity?.source == authored.toUri())
        board = view.board
        val target = replay.target
        grant = ActionGrant(target.workspace, "storyboard.run", true, target.graphFingerprint, "review-arrival")
    }

    override fun close() = replay.close()

    fun action(kind: String): StoryboardAction {
        replay.respond("storyboards.actions.list", offered)
        val reviewed = storyboards.actions(StoryboardActionQuery(board, "arrival")) as Result.Success
        return reviewed.value.single { it.id == "unreal.game.$kind" }
    }

    fun request(kind: String): StoryboardProductionRequest = StoryboardProductionRequest(board, action(kind), grant)

    fun observe(
        kind: String,
        records: List<ObjectNode>,
    ) {
        val admitted = storyboardFixture("arrival-$kind-admission.json")
        (admitted.required("result") as ObjectNode).put("hostGeneration", GENERATION)
        replay.records("storyboards.produce", listOf(admitted), 0)
        val status = sdkIdeText(records.last(), "status")
        replay.records("operation.observe", records, if (status == "ok") 0 else sdkIdeFailureExit(status))
    }

    private companion object {
        const val GENERATION = "recorded-arrival-production"
    }
}

internal fun storyboardFixture(name: String): ObjectNode = storyboardReply(name) as ObjectNode

internal fun storyboardRecords(name: String): List<ObjectNode> = storyboardReply(name).map { it as ObjectNode }

private fun storyboardReply(name: String): JsonNode =
    checkNotNull(SdkArrivalStoryboardEvidence::class.java.getResourceAsStream("/sdk-storyboard-production/$name"))
        .use { sdkIdeJson.readTree(it) }
