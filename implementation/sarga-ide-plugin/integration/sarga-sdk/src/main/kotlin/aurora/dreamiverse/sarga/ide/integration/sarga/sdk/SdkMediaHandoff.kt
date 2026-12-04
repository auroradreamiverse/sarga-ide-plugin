package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaHandoffPlan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaHandoffSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaHandoffTool
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaReview
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Uri
import com.fasterxml.jackson.databind.JsonNode
import java.net.URI
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.util.UUID

/** Reviews and opens exactly the retained media selected by the user. */
internal class SdkMediaHandoff(
    private val scope: SdkBuildScope,
    private val requests: SdkIdeRequests,
    private val selection: MediaHandoffSelection,
) {
    private val pin =
        mapOf(
            "receiptId" to checkNotNull(selection.source.receiptId),
            "digest" to selection.source.identity,
        )
    private val frame = selection.frame
    private val selector: Map<String, Any> =
        if (frame == null) {
            mapOf("kind" to "savedMedia", "receipt" to pin)
        } else {
            mapOf(
                "kind" to "savedFrame",
                "bundle" to pin,
                "passId" to frame.pass,
                "profileId" to frame.profile,
                "ordinal" to frame.ordinal,
            ) +
                listOfNotNull(frame.product?.let { "productId" to it })
        }

    fun plan(profile: String? = null): Result<MediaHandoffPlan> {
        val payload = mapOf("selection" to selector) + listOfNotNull(profile?.let { "toolProfileId" to it })
        return when (val response = requests.query("media.handoff.plan", payload)) {
            is Result.Failure -> {
                response
            }

            is Result.Success -> {
                val reply = response.value
                requireSameSelection(reply.required("selection"), hasKind = true)
                Result.success(
                    MediaHandoffPlan(
                        selection,
                        sdkIdeText(reply, "format"),
                        reply.items("tools").map(::tool),
                        reply.items("prerequisites").map(::sdkIdeDiagnostic),
                        reply.get("reviewPlan")?.mediaReview(),
                    ),
                )
            }
        }
    }

    fun open(approved: MediaHandoffPlan): Result<Uri> {
        if (approved.prerequisites.isNotEmpty()) return Result.failure(approved.prerequisites)
        val tool = approved.tools.singleOrNull()
        val review = approved.review
        return if (tool == null || review == null) {
            reviewRequired()
        } else {
            when (val current = plan(tool.profile)) {
                is Result.Failure -> current
                is Result.Success -> if (current.value == approved) submit(review, tool) else reviewRequired()
            }
        }
    }

    private fun reviewRequired() =
        sdkFailure("media.handoff-review", "Review the current media and native tool before opening it.")

    private fun submit(
        review: MediaReview,
        tool: MediaHandoffTool,
    ): Result<Uri> {
        val digest =
            when (val expected = expectedDigest()) {
                is Result.Failure -> return expected
                is Result.Success -> expected.value
            }
        val payload =
            mapOf(
                "review" to
                    mapOf(
                        "planId" to review.planId,
                        "planRevision" to review.planRevision,
                        "authorizationRef" to UUID.randomUUID().toString(),
                    ),
            )
        return when (val started = requests.start("media.handoff.open", payload)) {
            is Result.Failure -> started
            is Result.Success -> finish(started.value, tool, digest)
        }
    }

    private fun finish(
        operation: SdkIdeOperation,
        tool: MediaHandoffTool,
        digest: String,
    ): Result<Uri> {
        val terminal = operation.observe {}
        if (sdkIdeText(terminal, "status") != "ok") return Result.failure(sdkIdeDiagnostics(terminal))
        val result = terminal.required("result")
        requireSameSelection(result.required("selection"), hasKind = true)
        requireReceipt(result.required("receipt"))
        require(
            sdkIdeText(result, "openStatus") == "opened" &&
                sdkIdeText(result, "operationId") == operation.id &&
                sdkIdeText(result, "toolProfileId") == tool.profile && tool(result.required("tool")) == tool,
        ) { "Sarga opened a different media selection or native tool." }
        val file = Path.of(URI.create(sdkIdeText(result, "nativeUri")))
        val lease = scope.root.resolve(".sarga/editor-handoffs").resolve(operation.id)
        require(
            file.parent == lease && Files.isRegularFile(file, NOFOLLOW_LINKS) &&
                file.toRealPath() == file && artefactDigest(file) == digest,
        ) {
            "Sarga returned an unrelated or changed native media snapshot."
        }
        return Result.success(file.toUri())
    }

    private fun expectedDigest(): Result<String> =
        if (frame == null) {
            Result.success(selection.source.identity)
        } else {
            when (val opened = framePreview()) {
                is Result.Failure -> opened
                is Result.Success -> Result.success(opened.value.identity)
            }
        }

    fun framePreview(): Result<ArtefactRef> {
        requireNotNull(frame)
        return when (val response = requests.query("media.frames.open", selector - "kind")) {
            is Result.Failure -> {
                response
            }

            is Result.Success -> {
                val reply = response.value
                requireSameSelection(reply, hasKind = false)
                val content = reply.required("content")
                val file = Path.of(URI.create(sdkIdeText(content, "uri")))
                val root = Path.of(selection.source.uri)
                val digest = sdkIdeText(content, "digest")
                require(
                    root.startsWith(scope.root) && file.startsWith(root) &&
                        Files.isRegularFile(file, NOFOLLOW_LINKS) && file.toRealPath() == file,
                ) {
                    "Sarga returned a saved frame outside its retained bundle."
                }
                require(artefactDigest(file) == digest) { "The saved frame changed." }
                Result.success(
                    ArtefactRef(
                        file.toUri(),
                        sdkIdeText(reply, "format"),
                        digest,
                        selection.source.target,
                        selection.source.producer,
                        selection.source.source,
                    ),
                )
            }
        }
    }

    private fun requireSameSelection(
        row: JsonNode,
        hasKind: Boolean,
    ) {
        if (hasKind) {
            require(
                sdkIdeText(row, "kind") == selector["kind"],
            ) { "Sarga returned a different media selection kind." }
        }
        if (frame == null) {
            requireReceipt(row.required("receipt"))
        } else {
            requireReceipt(row.required("bundle"))
            val ordinal = row.required("ordinal")
            require(
                sdkIdeText(row, "passId") == frame.pass && sdkIdeText(row, "profileId") == frame.profile &&
                    ordinal.isIntegralNumber && ordinal.canConvertToLong() && ordinal.longValue() == frame.ordinal &&
                    (frame.product == null || row.path("productId").textValue() == frame.product),
            ) { "Sarga returned a different media frame." }
        }
    }

    private fun requireReceipt(receipt: JsonNode) {
        require(
            sdkIdeText(receipt, "receiptId") == pin["receiptId"] && sdkIdeText(receipt, "digest") == pin["digest"],
        ) {
            "Sarga returned a different media receipt."
        }
    }

    private fun tool(row: JsonNode) =
        MediaHandoffTool(sdkIdeText(row, "toolId"), sdkIdeText(row, "profileId"), sdkIdeText(row, "profileRevision"))
}
