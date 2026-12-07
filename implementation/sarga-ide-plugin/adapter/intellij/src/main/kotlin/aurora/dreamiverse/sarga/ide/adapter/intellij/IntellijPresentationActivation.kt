package aurora.dreamiverse.sarga.ide.adapter.intellij

import com.intellij.ide.trustedProjects.TrustedProjects
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.project.Project
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.nio.file.Path

/** Ensures Presentation is ready before workspace discovery or an explicit gallery request. */
internal class IntellijPresentationActivation(
    private val project: Project,
) {
    suspend fun provision(root: Path): IntellijPresentationPin? {
        if (project.isDisposed || !TrustedProjects.isProjectTrusted(project)) return null
        val directory = sargaPluginDirectory() ?: return null
        return withContext(Dispatchers.IO) {
            IntellijPresentationProvisioner(directory.resolve("presentation")).ensure(root)
        }
    }

    suspend fun provisionOnStartup(roots: Iterable<Path>) {
        for (root in roots) {
            try {
                provision(root)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                Logger
                    .getInstance(
                        IntellijPresentationActivation::class.java,
                    ).warn(failure.message ?: failure.toString())
            }
        }
    }
}
