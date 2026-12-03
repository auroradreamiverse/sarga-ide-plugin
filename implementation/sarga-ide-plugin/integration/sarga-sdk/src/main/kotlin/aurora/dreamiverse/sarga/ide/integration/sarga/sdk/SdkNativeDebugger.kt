package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugAttachApproval
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugAttachReview
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugCommand
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugSessionRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkDebugAccess
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import com.fasterxml.jackson.databind.JsonNode
import java.util.concurrent.ConcurrentHashMap

/** Connects DAP and language-server requests to the debug operations advertised by the installed SDK. */
internal class SdkNativeDebugger(
    private val channel: SdkConnection,
) : SdkDebugAccess {
    private val sessions = ConcurrentHashMap<RunRef, SdkDebugSession>()

    override fun attach(request: DebugRequest, approval: DebugAttachApproval?): Operation<DebugSnapshot> =
        SdkOperation("debug.attach") {
            val run = request.run
            val target = run.build.target
            when {
                target == null || request.expectedBuild != run.build.identity ->
                    sdkFailure("sdk.debug-binding", "Select the exact live run and build.")
                run.sdkReview == null || "ide" !in channel.commands -> channel.unsupported("runtime debugging")
                approval == null -> sdkFailure("sdk.debug-review-required", "Approve the live debugger plan in a compatible editor.")
                else -> attachNative(SdkRunBinding(channel, run, request.world), target, request.mode, approval)
            }
        }

    private fun SdkOperation<DebugSnapshot>.attachNative(
        run: SdkRunBinding,
        target: TargetRef,
        requestedMode: String?,
        approval: DebugAttachApproval,
    ): Result<DebugSnapshot> {
        val binding = run.binding()
        val mode = requestedMode ?: if (run.run.nativeBinding != null) "interactive" else "observe"
        when (val capability = managedAttachCapability(run.requests, mode)) {
            is Result.Failure -> return capability
            is Result.Success -> Unit
        }
        if (isCancelled) return sdkCancelled()
        val selection = mapOf("binding" to binding, "mode" to mode)
        val plan = when (val reply = run.requests.query("run.plan", mapOf("debugAttach" to selection))) {
            is Result.Failure -> return reply
            is Result.Success -> reply.value
        }
        require(
            sdkIdeText(plan, "ownerGeneration") == run.review.hostGeneration &&
                sdkIdeText(plan, "mode") == mode && plan.required("binding") == sdkIdeJson.valueToTree<JsonNode>(binding),
        ) { "Sarga reviewed a different live run, process, mode or SDK owner." }
        val prerequisites = sdkIdeDiagnostics(plan, "prerequisites")
        if (prerequisites.isNotEmpty()) return Result.failure(prerequisites)
        if (isCancelled) return sdkCancelled()

        val review =
            DebugAttachReview(
                sdkIdeText(plan, "planId"), sdkIdeText(plan, "planRevision"), run.review.hostGeneration,
                binding.getValue("runId"), binding.getValue("buildFingerprint"), binding.getValue("roleId"),
                binding.getValue("destinationId"), binding.getValue("processRef"), binding["worldId"], mode,
            )
        val grant = approval.review(review) ?: return sdkCancelled()
        if (isCancelled) return sdkCancelled()
        if (!grant.approvesSdkAction(target, "debug.attach", review.planRevision)) {
            return sdkFailure("sdk.unapproved", "Approve the exact debugger plan revision before attaching.")
        }
        val authorization = mapOf(
            "planId" to review.planId,
            "planRevision" to review.planRevision,
            "authorizationRef" to grant.confirmation,
        )
        return when (val started = run.requests.start("debug.attach", selection + ("review" to authorization))) {
            is Result.Failure -> started
            is Result.Success -> {
                val operation = started.value
                cancelThrough(operation::cancel)
                val completed = operation.observe {}
                if (sdkIdeText(completed, "status") != "ok") {
                    Result.failure(sdkIdeDiagnostics(completed))
                } else {
                    acceptAttachment(run, binding, mode, completed.required("result"), isCancelled)
                }
            }
        }
    }

    private fun acceptAttachment(
        run: SdkRunBinding,
        binding: Map<String, String>,
        mode: String,
        result: JsonNode,
        cancelled: Boolean,
    ): Result<DebugSnapshot> {
        require(
            sdkIdeText(result, "ownerGeneration") == run.review.hostGeneration &&
                sdkIdeText(result, "mode") == mode &&
                result.required("binding") == sdkIdeJson.valueToTree<JsonNode>(binding),
        ) {
            "Sarga attached to a different run, process or SDK owner."
        }
        val session = SdkDebugSession(run, result)
        return when {
            cancelled -> {
                session.detach()
                sdkCancelled()
            }

            sessions.putIfAbsent(run.run, session) != null -> {
                session.detach()
                sdkFailure("sdk.debug-active", "A debugger is already attached to this run.")
            }

            else -> {
                Result.success(session.initial)
            }
        }
    }

    override fun observe(session: DebugSessionRef): Operation<DebugSnapshot> =
        SdkOperation("debug.observe") {
            val attached = sessions[session.run]?.takeIf { it.initial.sessionId == session.sessionId }
            if (attached == null) {
                missing(session.run, "runtime debugger events")
            } else {
                attached.observe(this) { sessions.remove(session.run, attached) }
            }
        }

    @Suppress("TooGenericExceptionCaught")
    override fun command(command: DebugCommand): Result<DebugSnapshot> {
        val session =
            sessions[command.run]?.takeIf { it.initial.sessionId == command.sessionId }
                ?: return missing(command.run, "runtime debugger commands")
        return try {
            session.command(command).also {
                if (it is Result.Success && command.action == "detach") sessions.remove(command.run, session)
            }
        } catch (failure: Exception) {
            sdkFailure("sdk.debug-control", failure)
        }
    }

    @Suppress("TooGenericExceptionCaught")
    override fun detach(run: RunRef): Result<Unit> {
        val active = sessions[run] ?: return missing(run, "runtime debugger detach")
        return try {
            active.detach().also { if (it is Result.Success) sessions.remove(run, active) }
        } catch (failure: Exception) {
            sdkFailure("sdk.debug-detach", failure)
        }
    }

    @Suppress("TooGenericExceptionCaught")
    override fun checkManagedAttach(
        target: TargetRef,
        destinationId: String,
    ): Result<Unit> =
        try {
            when {
                target.workspace != channel.workspace -> {
                    sdkFailure("sdk.workspace", "Select the active IDE workspace revision.")
                }

                destinationId == "local" || "ide" !in channel.commands -> {
                    channel.unsupported("attaching to a reviewed run on the selected destination")
                }

                else -> {
                    managedAttachCapability(target)
                }
            }
        } catch (failure: Exception) {
            sdkFailure("sdk.debug-capabilities", failure)
        }

    private fun managedAttachCapability(target: TargetRef): Result<Unit> {
        val scope = SdkBuildScope.resolve(target)
        val requests = channel.ideAt(scope.root).buildCatalogueRequests(scope.target)
        return managedAttachCapability(requests, null)
    }

    private fun managedAttachCapability(requests: SdkIdeRequests, mode: String?): Result<Unit> =
        when (val result = requests.query("capabilities.list", mapOf("operationIds" to listOf("debug.attach")))) {
            is Result.Failure -> result
            is Result.Success -> {
                val operation = "debug.attach"
                val page = requests.capabilityPage(result.value, setOf(operation))
                val entry = result.value.items("items").single { sdkIdeText(it, "operationId") == operation }
                val features = entry.path("features")
                val plan = features.path("reviewPlan")
                when {
                    operation !in page.available ->
                        page.unavailable[operation]?.let { Result.failure(listOf(it)) }
                            ?: channel.unsupported("attaching to a reviewed run")
                    plan.path("operation").textValue() != "run.plan" || plan.path("kind").textValue() != "debugAttach" ||
                        !plan.path("version").isInt || plan.path("version").intValue() != 1 ->
                        sdkFailure("sdk.debug-upgrade-required", "Update the Sarga SDK to review the exact live attach plan.")
                    mode != null && features.path("modes").none {
                        it.path("mode").textValue() == mode && it.path("supported").booleanValue()
                    } -> sdkFailure("sdk.debug-mode", "The selected SDK does not support $mode debugging.")
                    else -> Result.success(Unit)
                }
            }
        }

    @Suppress("TooGenericExceptionCaught")
    fun checkInteractiveLaunch(target: TargetRef): Result<Nothing> =
        try {
            val scope = SdkBuildScope.resolve(target)
            val requests = channel.ideAt(scope.root).buildCatalogueRequests(scope.target)
            when (val result = requests.query("capabilities.list", mapOf("operationIds" to listOf("debug.launch")))) {
                is Result.Failure -> {
                    result
                }

                is Result.Success -> {
                    val entry = result.value.items("items").single { sdkIdeText(it, "operationId") == "debug.launch" }
                    val diagnostics = sdkIdeDiagnostics(entry, "prerequisites")
                    if (diagnostics.isEmpty()) {
                        sdkFailure(
                            "sdk.unsupported",
                            "Direct debugger launch requires an SDK-managed run with independent stop and detach. " +
                                "Attach to an existing reviewed run to debug this role.",
                        )
                    } else {
                        Result.failure(diagnostics)
                    }
                }
            }
        } catch (failure: Exception) {
            sdkFailure("sdk.debug-capabilities", failure)
        }

    fun clear() = sessions.clear()

    private fun missing(
        run: RunRef,
        feature: String,
    ): Result<Nothing> =
        if (run.sdkReview == null) {
            channel.unsupported(feature)
        } else {
            sdkFailure("sdk.debug-stale", "Attach to the exact active SDK debugger session.")
        }
}
