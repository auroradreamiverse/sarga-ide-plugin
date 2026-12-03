package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildAction
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildOutput
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef

/** Selects a declared action and forwards its SDK-owned lifecycle. */
internal class SdkNativeBuild(
    private val channel: SdkConnection,
) {
    private val catalogue = SdkBuildCatalogue()

    fun supports(request: BuildRequest): Boolean = "ide" in channel.commands && request.profile != null

    fun actions(target: TargetRef): Result<List<BuildAction>> =
        if ("ide" in channel.commands) {
            val scope = SdkBuildScope.resolve(target)
            val requests = channel.ideAt(scope.root).buildCatalogueRequests(scope.target)
            catalogue.list(requests, target, scope.root)
        } else {
            Result.success(emptyList())
        }

    fun check(request: BuildRequest): Result<List<Diagnostic>> {
        val scope = SdkBuildScope.resolve(request.target)
        val requests = channel.ideAt(scope.root).projectRequests(scope.target)
        return when (val action = action(requests, scope, request)) {
            is Result.Failure -> action
            is Result.Success -> Result.success(action.value.prerequisites)
        }
    }

    fun run(
        request: BuildRequest,
        operation: SdkOperation<BuildOutput>,
    ): Result<BuildOutput> {
        val scope = SdkBuildScope.resolve(request.target)
        val requests = channel.ideAt(scope.root).projectRequests(scope.target)
        return when (val listed = action(requests, scope, request)) {
            is Result.Failure -> listed
            is Result.Success -> start(requests, listed.value, request, scope, operation)
        }
    }

    private fun start(
        requests: SdkIdeRequests,
        action: BuildAction,
        request: BuildRequest,
        scope: SdkBuildScope,
        operation: SdkOperation<BuildOutput>,
    ): Result<BuildOutput> {
        val payload =
            mapOf(
                "actionId" to action.id,
                "variantId" to action.variant,
                "roleIds" to action.roles,
                "platform" to action.platform,
                "abi" to action.architecture,
                "profileId" to action.profile,
                "inputRevision" to action.inputRevision,
            )
        return when {
            action.prerequisites.isNotEmpty() -> {
                Result.failure(action.prerequisites)
            }

            action.native != null && !nativeBuildApproved(action, request) -> {
                sdkFailure("sdk.native-build-review", "Approve the native build action with each required saved input receipt.")
            }

            operation.isCancelled -> {
                sdkCancelled()
            }

            else -> {
                when (val admitted = requests.start("build.start", payload + nativeBuildPayload(action, request))) {
                    is Result.Failure -> admitted
                    is Result.Success -> observe(admitted.value, request, scope, operation)
                }
            }
        }
    }

    private fun action(
        requests: SdkIdeRequests,
        scope: SdkBuildScope,
        request: BuildRequest,
    ): Result<BuildAction> =
        when (val listed = catalogue.list(requests, request.target, scope.root, request.variant)) {
            is Result.Failure -> {
                listed
            }

            is Result.Success -> {
                val declared = request.declaredAction
                val selected =
                    listed.value.singleOrNull { candidate ->
                        val exact =
                            if (declared !=
                                null
                            ) {
                                candidate == declared
                            } else {
                                candidate.roles == listOf(request.role)
                            }
                        exact && candidate.matches(request)
                    }
                when {
                    selected != null -> {
                        Result.success(selected)
                    }

                    declared != null -> {
                        sdkFailure(
                            "sdk.build-selection-stale",
                            "Refresh and approve the current SDK build action.",
                        )
                    }

                    else -> {
                        sdkFailure(
                            "sdk.build-selection",
                            "Select an available SDK action for this exact build configuration.",
                        )
                    }
                }
            }
        }

    @Suppress("TooGenericExceptionCaught")
    private fun observe(
        reference: SdkIdeOperation,
        request: BuildRequest,
        scope: SdkBuildScope,
        operation: SdkOperation<BuildOutput>,
    ): Result<BuildOutput> {
        val receipts = SdkBuildReceipts(channel, request, scope, operation.id, reference.id)
        val progress = SdkBuildProgress(operation, receipts, request.action)
        operation.cancelThrough(reference::cancel)
        return try {
            val terminal = reference.observe(progress::publish)
            receipts.record(terminal)
            val build = terminal.get("result")?.takeUnless { it.isNull }
            build?.let(progress::reconcile)
            val diagnostics = sdkIdeDiagnostics(terminal)
            when (sdkIdeText(terminal, "status")) {
                "ok" -> {
                    val result = Result.success(receipts.result(requireNotNull(build), diagnostics))
                    result.also { operation.finishNative(OperationPhase.COMPLETED, it, receipts.outputs, diagnostics) }
                }

                "cancelled" -> {
                    fail(operation, receipts, OperationPhase.CANCELLED, diagnostics)
                }

                else -> {
                    fail(operation, receipts, OperationPhase.FAILED, diagnostics)
                }
            }
        } catch (failure: Exception) {
            val diagnostics = listOf(sdkDiagnostic("sdk.ide-observe", failure.message ?: failure.javaClass.simpleName))
            val result = Result.failure(diagnostics)
            operation.finishNative(OperationPhase.FAILED, result, receipts.outputs, diagnostics)
            result
        }
    }

    private fun fail(
        operation: SdkOperation<BuildOutput>,
        receipts: SdkBuildReceipts,
        phase: OperationPhase,
        diagnostics: List<Diagnostic>,
    ): Result<BuildOutput> {
        require(diagnostics.isNotEmpty()) { "Sarga returned no diagnostic for the build failure." }
        val result = Result.failure(diagnostics)
        operation.finishNative(phase, result, receipts.outputs, diagnostics)
        return result
    }
}


internal fun nativeBuildApproved(action: BuildAction, request: BuildRequest): Boolean =
    request.declaredAction == action && action.native?.inputIds?.toSet() == request.inputReceipts.keys &&
        request.grant.trusted && request.grant.action == action.id && request.grant.workspace == request.target.workspace &&
        request.grant.confirmation.isNotBlank() && request.grant.selectionFingerprint == request.approvalFingerprint

internal fun nativeBuildPayload(action: BuildAction, request: BuildRequest): Map<String, Any> {
    val native = action.native ?: return emptyMap()
    val identities = request.inputReceipts.toSortedMap().map { (slot, pin) -> listOf(slot, pin.receiptId, pin.digest) }
    val hash = java.security.MessageDigest.getInstance("SHA-256")
    hash.update("sarga.ide.unreal.build.review.v1".toByteArray(Charsets.UTF_8))
    hash.update(0.toByte())
    val revision = java.util.HexFormat.of().formatHex(
        hash.digest(sdkIdeJson.writeValueAsBytes(listOf(action.inputRevision, identities))),
    )
    return mapOf(
        "toolchainId" to action.toolchain,
        "toolchainRevision" to native.toolchainRevision,
        "inputReceipts" to request.inputReceipts.mapValues { (_, pin) ->
            mapOf("receiptId" to pin.receiptId, "digest" to pin.digest)
        },
        "review" to mapOf("planId" to action.id, "planRevision" to revision, "authorizationRef" to request.grant.confirmation),
    )
}
