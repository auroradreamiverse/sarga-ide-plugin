package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Page
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ReceiptProjectionSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ReceiptProjectionValue
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import com.fasterxml.jackson.databind.JsonNode
import java.net.URI
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path

/** Uses the installed SDK's durable receipt inventory and preserves its native cursor. */
internal class SdkSavedReceipts(
    private val channel: SdkConnection,
) {
    fun scope(target: TargetRef): SdkBuildScope? =
        if ("ide" in channel.commands) {
            SdkBuildScope
                .resolve(
                    target,
                ).takeIf { Files.isRegularFile(it.root.resolve("sarga.project.json"), NOFOLLOW_LINKS) }
        } else {
            null
        }

    fun list(
        scope: SdkBuildScope,
        query: ArtefactQuery,
        known: List<ArtefactRef>,
    ): Result<Page<ArtefactView>> {
        val requestedOperation =
            query.producer?.let { producer ->
                known
                    .firstOrNull {
                        it.target == query.target && it.producer == producer && it.nativeOperationId != null
                    }?.nativeOperationId ?: producer
            }
        val payload = query.payload(requestedOperation)
        val requests = channel.ideAt(scope.root).projectRequests(scope.target)
        return when (val result = requests.query("receipts.list", payload)) {
            is Result.Failure -> {
                result
            }

            is Result.Success -> {
                val page = result.value
                Result.success(
                    Page(
                        page.items("items").map { item ->
                            SdkReceiptRecord(item, scope, sdkIdeText(item, "availability")).summary(query.target, known)
                        },
                        page.path("nextCursor").textValue(),
                        sdkIdeText(page, "revision"),
                    ),
                )
            }
        }
    }

    fun open(
        scope: SdkBuildScope,
        ref: ArtefactRef,
    ): Result<ArtefactView> {
        val requests = channel.ideAt(scope.root).projectRequests(scope.target)
        val payload = mapOf("receiptId" to checkNotNull(ref.receiptId), "expectedDigest" to ref.identity)
        return when (val result = requests.query("receipts.open", payload)) {
            is Result.Failure -> result
            is Result.Success -> verified(scope, ref, result.value)
        }
    }

    fun project(
        scope: SdkBuildScope, ref: ArtefactRef, selection: ReceiptProjectionSelection,
    ): Result<Page<ReceiptProjectionValue>> {
        val request = buildMap {
            put("receiptId", checkNotNull(ref.receiptId))
            put("expectedDigest", ref.identity)
            put("projection", buildMap {
                put("kind", selection.kind.wireId)
                put("version", selection.version)
                put("limit", selection.limit)
                selection.cursor?.let { put("cursor", it) }
            })
        }
        val requests = channel.ideAt(scope.root).projectRequests(scope.target)
        return when (val result = requests.query("receipts.open", request)) {
            is Result.Failure -> result
            is Result.Success -> {
                verifyIdentity(scope, ref, result.value)
                Result.success(SdkReceiptProjection.decode(ref, selection, result.value.required("projection")))
            }
        }
    }

    private fun verifyIdentity(scope: SdkBuildScope, ref: ArtefactRef, reply: JsonNode): ArtefactView {
        val receipt = SdkReceiptRecord(reply.required("receipt"), scope, sdkIdeText(reply, "availability"))
        val view = receipt.summary(checkNotNull(ref.target), listOf(ref))
        val returned = view.ref
        require(
            returned.receiptId == ref.receiptId && returned.identity == ref.identity && returned.uri == ref.uri &&
                returned.format == ref.format &&
                (ref.nativeOperationId == null || returned.nativeOperationId == ref.nativeOperationId),
        ) { "Sarga returned a different saved output." }
        return view
    }

    private fun verified(
        scope: SdkBuildScope,
        ref: ArtefactRef,
        reply: JsonNode,
    ): Result<ArtefactView> {
        val state = sdkIdeText(reply, "availability")
        val view = verifyIdentity(scope, ref, reply)
        if (state != "current") return unavailable(state)
        val content = URI(sdkIdeText(reply, "contentUri"))
        require(content == ref.uri && content.scheme == "file") { "Sarga returned an unrelated local output path." }
        val path = Path.of(content)
        require(path.startsWith(scope.root) && path != scope.root && path.toRealPath() == path) {
            "Sarga returned an output outside the selected project."
        }
        return Result.success(view.copy(ref = ref))
    }

    private fun unavailable(state: String): Result<Nothing> {
        val code = if (state == "replaced") "artefact.modified" else "artefact.$state"
        return sdkFailure(code, "The selected SDK receipt reports that its output is $state.")
    }
}

private fun ArtefactQuery.payload(requestedOperation: String?): Map<String, Any> =
    mapOf(
        "format" to format,
        "operationId" to (operationId ?: requestedOperation),
        "producerId" to producerId,
        "stageId" to stageId,
        "variantId" to variantId,
        "toolchainId" to toolchainId,
        "cursor" to cursor,
        "limit" to limit,
    ).filterValues { it != null }.mapValues { checkNotNull(it.value) }
