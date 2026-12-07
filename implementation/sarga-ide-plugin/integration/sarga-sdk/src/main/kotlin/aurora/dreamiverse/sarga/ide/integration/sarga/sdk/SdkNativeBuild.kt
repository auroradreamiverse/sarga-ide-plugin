package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildAction
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildOutput
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Range
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef

/** Selects a declared action and forwards its SDK-owned lifecycle. */
internal class SdkNativeBuild(
    private val channel: SdkConnection,
) {
    private val catalogue = SdkBuildCatalogue()
    private val review = SdkNativeBuildReview(channel)

    fun supports(request: BuildRequest): Boolean = "ide" in channel.commands && request.profile != null

    fun actions(
        target: TargetRef,
        destinationId: String? = null,
    ): Result<List<BuildAction>> =
        if ("ide" in channel.commands) {
            val scope = SdkBuildScope.resolve(target)
            val requests = channel.ideAt(scope.root).discoveryRequests(scope.target)
            catalogue.list(requests::query, target, scope.root, destinationId = destinationId)
        } else {
            Result.success(emptyList())
        }

    fun sourceEntry(
        source: SourceSnapshot,
        range: Range?,
    ): Result<SdkNativeSourceEntry?> =
        runCatching {
            val scope = SdkBuildScope.resolve(source.target)
            val project = requireNotNull(SdkPublishedProject.open(scope.root))
            val requests = channel.ideAt(scope.root).projectRequests(scope.target)
            require(requests.exportScope.second["graphRevision"] == project.graphRevision) {
                "Sarga project declarations changed before resolving the selected source."
            }
            val selection = SdkBuildSourceSelection(source, range, scope.target.sdkTargetId(), project.graphRevision)
            when (val listed = catalogue.list(requests::query, source.target, scope.root, source = selection)) {
                is Result.Failure -> {
                    listed
                }

                is Result.Success -> {
                    require(project.isCurrent()) {
                        "Sarga project declarations changed while resolving the selected source."
                    }
                    Result.success(selection.bind(listed.value))
                }
            }
        }.getOrElse { failure ->
            sdkFailure("sdk.native-source-entry", failure.message ?: failure.javaClass.simpleName)
        }

    fun check(request: BuildRequest): Result<List<Diagnostic>> {
        val scope = SdkBuildScope.resolve(request.target)
        val requests = channel.ideAt(scope.root).projectRequests(scope.target)
        return when (val action = action(requests, scope, request)) {
            is Result.Failure -> {
                action
            }

            is Result.Success -> {
                if (action.value.prerequisites.isNotEmpty()) return Result.success(action.value.prerequisites)
                when (val ready = review.fields(request, action.value, scope)) {
                    is Result.Failure -> ready
                    is Result.Success -> Result.success(emptyList())
                }
            }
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
            ) + listOfNotNull(request.destinationId?.let { "destinationId" to it })
        return when {
            action.prerequisites.isNotEmpty() -> {
                Result.failure(action.prerequisites)
            }

            operation.isCancelled -> {
                sdkCancelled()
            }

            else -> {
                when (val approved = review.fields(request, action, scope)) {
                    is Result.Failure -> approved
                    is Result.Success -> admit(requests, payload + approved.value, request, scope, operation)
                }
            }
        }
    }

    private fun admit(
        requests: SdkIdeRequests,
        payload: Map<String, Any>,
        request: BuildRequest,
        scope: SdkBuildScope,
        operation: SdkOperation<BuildOutput>,
    ): Result<BuildOutput> {
        if (operation.isCancelled) return sdkCancelled()
        return when (val admitted = requests.start("build.start", payload)) {
            is Result.Failure -> admitted
            is Result.Success -> observe(admitted.value, request, scope, operation)
        }
    }

    private fun action(
        requests: SdkIdeRequests,
        scope: SdkBuildScope,
        request: BuildRequest,
    ): Result<BuildAction> {
        if (request.destinationId != null && request.declaredAction == null) {
            return sdkFailure("sdk.build-selection", "Review the SDK build action for the selected destination.")
        }
        val listed = catalogue.list(requests::query, request.target, scope.root, request.variant, request.destinationId)
        return when (listed) {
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
