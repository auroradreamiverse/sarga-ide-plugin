package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaRequest
import com.fasterxml.jackson.databind.node.ObjectNode
import java.nio.file.Files
import java.nio.file.Path

/** Relocates the captured Arrival frame while retaining its SDK receipt and file digest. */
internal class SdkArrivalReplay(
    root: Path,
) : AutoCloseable {
    val replay = SdkRequestReplay(root, "boards")
    val page = sdkObservationFixture("arrival-media-page.json") as ObjectNode
    val frameReply = sdkObservationFixture("arrival-frame.json") as ObjectNode
    val handoff = sdkObservationFixture("arrival-handoff-plan.json") as ObjectNode
    val frame: Path
    val current: ArtefactView
    val request: MediaRequest

    init {
        val folder = Files.createDirectory(replay.scope.root.resolve("arrival"))
        frame = folder.resolve("frame.png")
        checkNotNull(javaClass.getResourceAsStream("/sdk-observation-replies/arrival-frame.png"))
            .use { Files.copy(it, frame) }
        val row = page.items("items").single()
        val source = row.required("sourceReceipt") as ObjectNode
        for (record in listOf(source, row.required("previewReceipt") as ObjectNode)) {
            record.put("uri", folder.toUri().toASCIIString())
        }
        (frameReply.required("content") as ObjectNode).put("uri", frame.toUri().toASCIIString())
        current = SdkReceiptRecord(source, replay.scope, "current").summary(replay.target, emptyList())
        request = MediaRequest(replay.target, current.ref, "main", 8, 8, null, null, profile = "production")
    }

    override fun close() = replay.close()
}
