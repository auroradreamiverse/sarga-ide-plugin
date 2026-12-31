package aurora.dreamiverse.sarga.ide.service.execution.build

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildOutput
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.GradleTaskRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result

internal class BuildRoute {
    fun gradleRequest(request: BuildRequest): Result<GradleTaskRequest?> {
        val declared = request.declaredAction
        val item = request.itemReview
        return when {
            !approved(request) -> {
                failure("build.unapproved", "Approve the exact target and build action.")
            }

            !complete(request) -> {
                failure("build.selection", "Choose a complete build target, variant and platform.")
            }

            item != null && !itemMatches(request) -> {
                failure("build.item-selection", "Use the reviewed compiler and target for this build item.")
            }

            request.refreshScope != null && request.refreshScope != item?.refreshScope -> {
                failure("build.cache-scope", "Choose Cold only for the refresh scope offered in the review.")
            }

            item?.diagnostics?.isNotEmpty() == true -> {
                Result.failure(item.diagnostics)
            }

            declared?.matches(
                request,
            ) == false -> {
                failure("build.selection", "Select the exact SDK action offered for this build.")
            }

            request.inputReceipts.orEmpty().keys !=
                declared
                    ?.native
                    ?.inputIds
                    .orEmpty()
                    .toSet()
            -> {
                failure("build.inputs", "Choose a saved SDK receipt for every input in the selected build action.")
            }

            declared != null || request.action == "compile" -> {
                Result.success(null)
            }

            else -> {
                gradleTask(request)
            }
        }
    }

    private fun itemMatches(request: BuildRequest): Boolean =
        request.itemReview?.query?.target == request.target &&
            request.itemReview?.query?.runScope == null &&
            request.action == "compile" && request.declaredAction == null

    private fun approved(request: BuildRequest): Boolean {
        val grant = request.grant
        return grant.trusted && grant.workspace == request.target.workspace && grant.action == request.action &&
            grant.confirmation.isNotBlank() && grant.selectionFingerprint.isNotBlank() &&
            grant.selectionFingerprint == request.approvalFingerprint
    }

    private fun complete(request: BuildRequest): Boolean =
        listOf(request.target.target, request.variant, request.role, request.platform, request.architecture)
            .none(String::isBlank) && request.profile?.isBlank() != true

    private fun gradleTask(request: BuildRequest): Result<GradleTaskRequest> {
        val action = request.action
        val module = action.substringBeforeLast(':').ifEmpty { ":" }
        if (!action.startsWith(':') || action.removePrefix(":").split(':').any(String::isBlank) ||
            module != request.target.module
        ) {
            return failure("build.action", "Select an SDK action or a declared Gradle task in this module.")
        }
        return Result.success(GradleTaskRequest(request.target, action, emptyList(), request.grant, request))
    }

    private fun failure(
        code: String,
        message: String,
    ): Result.Failure = Result.Failure(listOf(buildDiagnostic(code, message)))

    fun validateOutput(
        request: BuildRequest,
        id: String,
        result: BuildOutput,
    ): Result<BuildOutput> {
        if (result.request != request || (result.primary != null && result.primary !in result.produced) ||
            result.produced.any { !owns(request, id, it) }
        ) {
            return Result.Failure(
                result.diagnostics +
                    buildDiagnostic(
                        "build.output-mismatch",
                        "The provider returned output for another build selection or operation.",
                    ),
            )
        }
        return Result.success(result)
    }

    fun owns(
        request: BuildRequest,
        id: String,
        artefact: ArtefactRef,
    ): Boolean =
        artefact.target == request.target && artefact.producer == id && artefact.uri.isAbsolute &&
            artefact.identity.isNotBlank() && artefact.format.isNotBlank()
}

internal fun buildDiagnostic(
    code: String,
    message: String,
): Diagnostic = Diagnostic(code, "error", message, null, null, null)
