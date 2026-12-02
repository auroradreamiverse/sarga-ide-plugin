package aurora.dreamiverse.sarga.ide.service.project.model

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CapabilitySet
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkProjectAccess
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetModel
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Uri
import java.nio.file.Path

internal class TargetResolver(private val sdk: SdkProjectAccess) {
    fun resolve(project: ProjectSnapshot, target: TargetRef): Result<TargetModel> {
        val model = project.targets.firstOrNull { it.ref == target }
            ?: return projectFailure("project.target", "Select an exact target from this workspace revision.")
        val gradle = model.capabilities.available.intersect(setOf("gradle"))
        val capabilities = when (val installed = sdk.capabilities(target)) {
            is Result.Success -> CapabilitySet(
                gradle + installed.value.available,
                installed.value.unavailable,
                installed.value.revision,
            )
            is Result.Failure -> {
                val diagnostic = installed.diagnostics.firstOrNull()
                    ?: Diagnostic("sdk.unavailable", "error", "The selected Sarga SDK is unavailable.", null, null, null)
                CapabilitySet(gradle, mapOf("sdk" to diagnostic), target.graphFingerprint)
            }
        }
        return Result.success(model.copy(capabilities = capabilities))
    }

    fun forSource(project: ProjectSnapshot, uri: Uri): Result<List<TargetModel>> {
        val source = localPath(uri)
            ?: return projectFailure("project.source", "Select a local source file.")
        val matches = project.targets.filter { target ->
            target.sources.any { root -> localPath(root)?.let(source::startsWith) == true }
        }
        return Result.success(matches)
    }

    private fun localPath(uri: Uri): Path? =
        try {
            Path.of(uri).normalize()
        } catch (_: IllegalArgumentException) {
            null
        } catch (_: java.nio.file.FileSystemNotFoundException) {
            null
        }
}
