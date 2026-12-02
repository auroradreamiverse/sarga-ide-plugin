package aurora.dreamiverse.sarga.ide.service.execution.build

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildOutput
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.GradleTaskRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result

internal class BuildRoute {
    fun gradleRequest(request: BuildRequest): Result<GradleTaskRequest?> {
        val target = request.target
        val grant = request.grant
        if (!grant.trusted || grant.workspace != target.workspace || grant.action != request.action ||
            grant.confirmation.isBlank() || grant.selectionFingerprint.isBlank() || grant.selectionFingerprint != target.graphFingerprint) {
            return Result.Failure(listOf(buildDiagnostic("build.unapproved", "Approve the exact target and build action.")))
        }
        if (target.target.isBlank() || listOf(request.variant, request.role, request.platform, request.architecture).any(String::isBlank) ||
            request.profile?.isBlank() == true) {
            return Result.Failure(listOf(buildDiagnostic("build.selection", "Choose a complete build target, variant and platform.")))
        }
        if (request.action == "compile") return Result.success(null)
        val action = request.action
        val module = action.substringBeforeLast(':').ifEmpty { ":" }
        if (!action.startsWith(':') || action.removePrefix(":").split(':').any(String::isBlank) || module != target.module) {
            return Result.Failure(listOf(buildDiagnostic("build.action", "Select the SDK compile action or a declared Gradle task in this module.")))
        }
        return Result.success(GradleTaskRequest(target, action, emptyList(), grant, request))
    }

    fun validateOutput(request: BuildRequest, id: String, result: BuildOutput): Result<BuildOutput> {
        if (result.request != request || (result.primary != null && result.primary !in result.produced) ||
            result.produced.any { !owns(request, id, it) }) {
            return Result.Failure(result.diagnostics + buildDiagnostic(
                "build.output-mismatch", "The provider returned output for another build selection or operation.",
            ))
        }
        return Result.success(result)
    }

    fun owns(request: BuildRequest, id: String, artefact: ArtefactRef): Boolean =
        artefact.target == request.target && artefact.producer == id && artefact.uri.isAbsolute &&
            artefact.identity.isNotBlank() && artefact.format.isNotBlank()
}

internal fun buildDiagnostic(code: String, message: String): Diagnostic = Diagnostic(code, "error", message, null, null, null)
