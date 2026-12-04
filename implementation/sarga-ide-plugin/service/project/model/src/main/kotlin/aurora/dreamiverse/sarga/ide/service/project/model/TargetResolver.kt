package aurora.dreamiverse.sarga.ide.service.project.model

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildActionAccess
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CapabilitySet
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkProjectAccess
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetModel
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Uri
import java.io.IOException
import java.nio.file.NoSuchFileException
import java.nio.file.Path

internal class TargetResolver(
    private val sdk: SdkProjectAccess,
    private val builds: BuildActionAccess,
) {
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
        val actions =
            if ("build.actions.list" in capabilities.available) {
                builds.actions(target)
            } else {
                Result.success(emptyList())
            }
        val resolved =
            when (actions) {
                is Result.Success -> {
                    model.copy(
                        capabilities = capabilities,
                        buildActions = actions.value,
                        buildActionDiagnostics = emptyList(),
                    )
                }

                is Result.Failure -> {
                    model.copy(
                        capabilities = capabilities,
                        buildActions = emptyList(),
                        buildActionDiagnostics = actions.diagnostics,
                    )
                }
            }
        return Result.success(resolved)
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
            realPrefix(Path.of(uri).normalize())
        } catch (_: IllegalArgumentException) {
            null
        } catch (_: java.nio.file.FileSystemNotFoundException) {
            null
        } catch (_: IOException) {
            null
        }

    private fun realPrefix(path: Path): Path =
        try {
            path.toRealPath()
        } catch (_: NoSuchFileException) {
            path.parent?.let { parent -> realPrefix(parent).resolve(path.fileName) } ?: path
        }
}
