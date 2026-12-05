package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaRange
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaRenderChoice
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaReview
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import com.fasterxml.jackson.databind.JsonNode

/** Reads the SDK's render products and obtains a plan for the exact selected interval. */
internal class SdkMediaOptions(
    private val requests: SdkIdeRequests,
) {
    fun read(
        request: MediaRequest,
        source: ArtefactView,
    ): Result<List<MediaRenderChoice>> {
        val revision =
            source.metadata["workflowGraphRevision"]
                ?: return sdkFailure("media.render-source", "Select a retained output from a reviewed render graph.")
        val receipt = checkNotNull(source.ref.receiptId)
        val pin = mapOf("receiptId" to receipt, "digest" to source.ref.identity)
        val payload = mapOf("sourceReceipt" to pin, "graphRevision" to revision)
        val choice = request.renderChoice
        return if (choice == null) {
            if (request.firstFrame == null && request.lastFrame == null) {
                discover(payload, pin, revision)
            } else {
                sdkFailure("media.render-selection", "Choose a declared render product before choosing its interval.")
            }
        } else {
            review(payload, pin, revision, choice, request.frameRange())
        }
    }

    private fun discover(
        payload: Map<String, Any>,
        pin: Map<String, String>,
        graph: String,
    ): Result<List<MediaRenderChoice>> {
        val items = mutableListOf<MediaRenderChoice>()
        val cursors = mutableSetOf<String>()
        var revision: String? = null
        var next: String? = null
        do {
            val page =
                when (
                    val response =
                        requests.query(
                            "media.render.options",
                            payload + listOfNotNull(next?.let { "cursor" to it }),
                        )
                ) {
                    is Result.Failure -> return response
                    is Result.Success -> response.value
                }
            val current = sdkIdeText(page, "revision")
            require(revision == null || revision == current) { "Sarga changed the render options during paging." }
            revision = current
            items +=
                page.items("items").map {
                    val choice = it.option(pin, graph)
                    require(choice.review == null) { "Sarga returned an interval review during render discovery." }
                    choice
                }
            next = if (page.hasNonNull("nextCursor")) sdkIdeText(page, "nextCursor") else null
            require(next == null || cursors.add(next)) { "Sarga returned a repeated render options cursor." }
        } while (next != null)
        require(items.map { it.id }.distinct().size == items.size) { "Sarga repeated a render option." }
        return Result.success(items)
    }

    private fun review(
        payload: Map<String, Any>,
        pin: Map<String, String>,
        graph: String,
        choice: MediaRenderChoice,
        range: MediaRange?,
    ): Result<List<MediaRenderChoice>> {
        if (range == null || choice.graphRevision != graph || choice.ranges.none { it.contains(range) }) {
            return sdkFailure(
                "media.render-selection",
                "Choose an interval from the current render product and profile.",
            )
        }
        val selection =
            mapOf(
                "optionId" to choice.id,
                "optionRevision" to choice.revision,
                "ranges" to listOf(range.payload()),
            )
        return when (val response = requests.query("media.render.options", payload + ("selection" to selection))) {
            is Result.Failure -> {
                response
            }

            is Result.Success -> {
                val page = response.value
                val reviewed = page.items("items").single().option(pin, graph)
                require(
                    !page.hasNonNull("nextCursor") &&
                        reviewed.review?.planRevision == sdkIdeText(page, "revision") &&
                        reviewed.copy(review = null) == choice.copy(review = null),
                ) { "Sarga returned a review for different render settings." }
                Result.success(listOf(reviewed))
            }
        }
    }

    private fun JsonNode.option(
        pin: Map<String, String>,
        graph: String,
    ): MediaRenderChoice {
        val origin = required("sourceReceipt")
        require(
            sdkIdeText(origin, "receiptId") == pin["receiptId"] && sdkIdeText(origin, "digest") == pin["digest"] &&
                sdkIdeText(this, "graphRevision") == graph,
        ) { "Sarga returned an option for a different source or graph." }
        return renderChoice()
    }

    private fun JsonNode.renderChoice(): MediaRenderChoice =
        MediaRenderChoice(
            sdkIdeText(this, "optionId"),
            sdkIdeText(this, "optionRevision"),
            sdkIdeText(this, "graphRevision"),
            sdkIdeText(this, "inputRevision"),
            sdkIdeText(this, "passId"),
            path("productId").textValue(),
            strings("planes"),
            sdkIdeText(this, "profileId"),
            sdkIdeText(this, "profileRevision"),
            mediaTimebase(required("clock")),
            items("allowedRanges").map(::mediaRange),
            strings("formats"),
            items("prerequisites").map(::sdkIdeDiagnostic),
            get("reviewPlan")?.mediaReview(),
        )
}

internal fun JsonNode.mediaReview(): MediaReview =
    MediaReview(sdkIdeText(this, "planId"), sdkIdeText(this, "planRevision"))

internal fun MediaRange.contains(range: MediaRange): Boolean =
    unit == range.unit && start <= range.start && endExclusive >= range.endExclusive
