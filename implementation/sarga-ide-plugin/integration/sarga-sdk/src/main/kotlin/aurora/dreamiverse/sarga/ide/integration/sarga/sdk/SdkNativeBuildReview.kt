package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildAction
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import java.security.MessageDigest
import java.util.HexFormat
import java.util.UUID

/** Converts an approved native build and its verified input receipts into the SDK review fields. */
internal class SdkNativeBuildReview(
    channel: SdkConnection,
) {
    private val saved = SdkSavedReceipts(channel)

    fun fields(
        request: BuildRequest,
        action: BuildAction,
        scope: SdkBuildScope,
    ): Result<Map<String, Any>> {
        val native = action.native
        val inputs = request.inputReceipts.orEmpty()
        val reviewed = native == null || request.declaredAction == action
        return when {
            !reviewed || inputs.keys != native?.inputIds.orEmpty().toSet() -> {
                sdkFailure("sdk.build-inputs", "Review the exact SDK action and choose a receipt for each input.")
            }

            native == null -> {
                Result.success(emptyMap())
            }

            else -> {
                when (val verified = pins(scope, inputs)) {
                    is Result.Failure -> {
                        verified
                    }

                    is Result.Success -> {
                        Result.success(
                            mapOf(
                                "inputReceipts" to verified.value,
                                "toolchainId" to action.toolchain,
                                "toolchainRevision" to native.toolchainRevision,
                                "review" to
                                    mapOf(
                                        "planId" to action.id,
                                        "planRevision" to revision(action, verified.value),
                                        "authorizationRef" to UUID.randomUUID().toString(),
                                    ),
                            ),
                        )
                    }
                }
            }
        }
    }

    private fun pins(
        scope: SdkBuildScope,
        slots: Map<String, ArtefactRef>,
    ): Result<Map<String, Map<String, String>>> {
        val inputs = linkedMapOf<String, Map<String, String>>()
        for ((slot, ref) in slots.toSortedMap()) {
            when (val input = verify(scope, ref)) {
                is Result.Failure -> return input
                is Result.Success -> inputs[slot] = input.value
            }
        }
        return Result.success(inputs)
    }

    private fun verify(
        scope: SdkBuildScope,
        ref: ArtefactRef,
    ): Result<Map<String, String>> {
        val target = ref.target
        val id = ref.receiptId?.takeIf(String::isNotBlank)
        if (target == null || target.workspace != scope.target.workspace || id == null) {
            return sdkFailure("sdk.build-input-receipt", "Choose a saved SDK receipt from the current project.")
        }
        val owner = saved.scope(target)?.takeIf { it.root == scope.root }
        return if (owner == null) {
            sdkFailure("sdk.build-input-project", "Choose a receipt produced in the native build project.")
        } else {
            when (val verified = saved.open(owner, ref)) {
                is Result.Failure -> verified
                is Result.Success -> Result.success(mapOf("receiptId" to id, "digest" to ref.identity))
            }
        }
    }

    private fun revision(
        action: BuildAction,
        inputs: Map<String, Map<String, String>>,
    ): String {
        // This SDK wire review hashes an ordered JSON array of strings and the adopted receipt pins.
        val pins = inputs.map { (slot, pin) -> listOf(slot, pin.getValue("receiptId"), pin.getValue("digest")) }
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update("sarga.ide.unreal.build.review.v1".toByteArray(Charsets.UTF_8))
        digest.update(0.toByte())
        return HexFormat.of().formatHex(digest.digest(sdkIdeJson.writeValueAsBytes(listOf(action.inputRevision, pins))))
    }
}
