package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.AssetConversion
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.AssetProvenance
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.AssetReceiptLink
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.AssetRecipe
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.AssetView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import com.fasterxml.jackson.databind.JsonNode

/** Links reviewed recipe progress and the stage evidence published by the installed SDK. */
internal class SdkAssetApplication(
    scope: SdkBuildScope,
    private val requests: SdkIdeRequests,
    private val request: AssetConversion,
    private val recipe: AssetRecipe,
) {
    private val records = SdkAssetRecords(scope, request.target)
    private val outputs = linkedMapOf<String, ArtefactView>()

    fun execute(operation: SdkOperation<AssetView>): Result<AssetView> {
        val payload =
            request.source.selection() +
                mapOf(
                    "recipeId" to recipe.id,
                    "recipeRevision" to recipe.revision,
                    "profileId" to recipe.profile,
                    "settings" to recipe.settings,
                    "destinationId" to recipe.destination,
                    "review" to assetReview(recipe.id, recipe.revision),
                )
        if (operation.isCancelled) return sdkCancelled()
        return when (val admitted = requests.start("assets.apply", payload)) {
            is Result.Failure -> admitted
            is Result.Success -> observe(admitted.value, operation)
        }
    }

    private fun observe(
        native: SdkIdeOperation,
        operation: SdkOperation<AssetView>,
    ): Result<AssetView> {
        operation.cancelThrough(native::cancel)
        val terminal =
            native.observe { record ->
                val stage = sdkIdeText(record, "stageId")
                val state = sdkIdeText(record, "state")
                val reported = remember(record.items("receipts"), native.id, operation.id)
                operation.publish(stage, phase(state), outputs = reported, diagnostics = sdkIdeDiagnostics(record))
            }
        val state = sdkIdeText(terminal, "status")
        val evidence = remember(terminal.items("receipts"), native.id, operation.id)
        val diagnostics = sdkIdeDiagnostics(terminal)
        val result =
            if (state == "ok") {
                completed(terminal.required("result"))
            } else {
                Result.failure(diagnostics)
            }
        val phase =
            when {
                state == "cancelled" -> OperationPhase.CANCELLED
                result is Result.Success -> OperationPhase.COMPLETED
                else -> OperationPhase.FAILED
            }
        operation.finishNative(phase, result, evidence, (result as? Result.Failure)?.diagnostics.orEmpty())
        return result
    }

    private fun completed(reply: JsonNode): Result<AssetView> {
        require(
            sdkIdeText(reply, "assetId") == request.source.receiptId &&
                sdkIdeText(reply, "assetRevision") == request.source.identity,
        ) { "Sarga applied the recipe to a different source." }
        require(sdkIdeText(reply, "recipeId") == recipe.id && sdkIdeText(reply, "recipeRevision") == recipe.revision) {
            "Sarga applied a different asset recipe revision."
        }
        val primary =
            outputs.values.firstOrNull()
                ?: return sdkFailure(
                    "asset.output-missing",
                    "The SDK completed the recipe without an attributable output receipt.",
                )
        val settings = sdkAssetSettings(reply.required("effectiveSettings"))
        require(settings == recipe.settings) { "Sarga used different asset recipe settings." }
        return Result.success(
            AssetView(
                primary.ref,
                listOf(request.source),
                emptyList(),
                outputs.values.drop(1).map { it.ref },
                emptyList(),
                reply.items("stages").flatMap(::sdkIdeDiagnostics),
                primary.metadata,
                settings,
                AssetProvenance(
                    primary.sources,
                    listOfNotNull(primary.metadata["pipelineRef"]),
                    primary.dependencyReceiptIds.map {
                        val source = request.source.takeIf { ref -> ref.receiptId == it }
                        AssetReceiptLink(it, source?.identity, if (source != null) "current" else "unavailable")
                    },
                    emptyList(),
                    dependencyCatalogueAvailable = false,
                    derivedVariantsComplete = false,
                ),
            ),
        )
    }

    private fun remember(
        receipts: JsonNode,
        nativeId: String,
        operationId: String,
    ): List<ArtefactRef> =
        receipts.map { receipt ->
            val item = records.receipt(receipt, "current", emptyList())
            require(
                item.ref.nativeOperationId == nativeId,
            ) { "Sarga returned an output receipt from another asset conversion." }
            val ref = item.ref.copy(producer = operationId)
            outputs[checkNotNull(ref.receiptId)] = item.copy(ref = ref)
            ref
        }

    private fun phase(state: String): OperationPhase =
        when (state) {
            "running" -> OperationPhase.RUNNING
            "completed" -> OperationPhase.COMPLETED
            "reused" -> OperationPhase.REUSED
            "unexecuted" -> OperationPhase.SKIPPED
            "failed" -> OperationPhase.FAILED
            "cancelled" -> OperationPhase.CANCELLED
            else -> error("Sarga returned an unknown asset conversion stage state: $state.")
        }
}
