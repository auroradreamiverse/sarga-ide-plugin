package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactProjectionQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Page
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
                        if (page.hasNonNull("nextCursor")) sdkIdeText(page, "nextCursor") else null,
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

    fun resolve(
        scope: SdkBuildScope,
        receiptId: String,
        digest: String,
    ): Result<ArtefactRef> {
        val requests = channel.ideAt(scope.root).projectRequests(scope.target)
        return when (
            val result =
                requests.query(
                    "receipts.open",
                    mapOf(
                        "receiptId" to receiptId,
                        "expectedDigest" to digest,
                    ),
                )
        ) {
            is Result.Failure -> {
                result
            }

            is Result.Success -> {
                val reply = result.value
                val state = sdkIdeText(reply, "availability")
                val ref =
                    SdkReceiptRecord(
                        reply.required("receipt"),
                        scope,
                        state,
                    ).summary(scope.target, emptyList()).ref
                require(
                    ref.receiptId == receiptId && ref.identity == digest,
                ) { "Sarga returned a different retained receipt." }
                when (val opened = verified(scope, ref, reply)) {
                    is Result.Failure -> opened
                    is Result.Success -> Result.success(opened.value.ref)
                }
            }
        }
    }

    fun project(
        scope: SdkBuildScope,
        query: ArtefactProjectionQuery,
    ): Result<ArtefactView> {
        if (SdkPlanArchiveIndex.continues(query)) return projectArchive(scope, query)
        val ref = query.ref
        val request =
            mapOf(
                "receiptId" to checkNotNull(ref.receiptId),
                "expectedDigest" to ref.identity,
                "projection" to SdkReceiptProjection.payload(query),
            )
        val requests = channel.ideAt(scope.root).projectRequests(scope.target)
        return when (val result = requests.query("receipts.open", request)) {
            is Result.Failure -> archivedDeclarations(scope, query, result)
            is Result.Success -> projectVerified(scope, query, result.value)
        }
    }

    private fun archivedDeclarations(
        scope: SdkBuildScope,
        query: ArtefactProjectionQuery,
        rejected: Result.Failure,
    ): Result<ArtefactView> {
        val archive = query.kind == "planDeclarations" && query.ref.format == "sarga-plan-archive"
        if (!archive || rejected.diagnostics.none { it.code == "RECEIPT_PROJECTION_INVALID" }) return rejected
        return projectArchive(scope, query)
    }

    private fun projectArchive(
        scope: SdkBuildScope,
        query: ArtefactProjectionQuery,
    ): Result<ArtefactView> =
        when (val opened = open(scope, query.ref)) {
            is Result.Failure -> opened
            is Result.Success -> SdkPlanArchiveIndex.project(query, opened.value)
        }

    private fun projectVerified(
        scope: SdkBuildScope,
        query: ArtefactProjectionQuery,
        reply: JsonNode,
    ): Result<ArtefactView> =
        when (val opened = verified(scope, query.ref, reply, query.kind == "previewCapabilities")) {
            is Result.Failure -> {
                opened
            }

            is Result.Success -> {
                val projection = SdkReceiptProjection.read(query, reply.required("projection"))
                Result.success(
                    opened.value.copy(
                        projection = projection,
                        reconstructed = projection.items.any { it.provenance == "reconstructed" },
                    ),
                )
            }
        }

    private fun verified(
        scope: SdkBuildScope,
        ref: ArtefactRef,
        reply: JsonNode,
        allowUnavailableMetadata: Boolean = false,
    ): Result<ArtefactView> {
        val state = sdkIdeText(reply, "availability")
        val receipt = SdkReceiptRecord(reply.required("receipt"), scope, state)
        val view = receipt.summary(checkNotNull(ref.target), listOf(ref))
        val returned = view.ref
        require(
            returned.receiptId == ref.receiptId && returned.identity == ref.identity && returned.uri == ref.uri &&
                returned.format == ref.format &&
                (ref.nativeOperationId == null || returned.nativeOperationId == ref.nativeOperationId),
        ) { "Sarga returned a different saved output." }
        if (state != "current") {
            return if (allowUnavailableMetadata) Result.success(view.copy(ref = ref)) else unavailable(state)
        }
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
