package aurora.dreamiverse.sarga.ide.adapter.intellij

import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.openapi.startup.ProjectActivity
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.platform.lsp.api.LspIntegrationProvider

internal class IntellijSourceFeatures : LspIntegrationProvider {
    override fun fileOpened(
        project: Project,
        file: VirtualFile,
        clientStarter: LspIntegrationProvider.LspClientStarter,
    ) {
        if (file.fileType ==
            SargaFileType
        ) {
            clientStarter.ensureClientStarted(project.service<IntellijAdapter>().descriptor())
        }
    }
}

internal class SargaProjectStartup : ProjectActivity {
    override suspend fun execute(project: Project) {
        val adapter = project.service<IntellijAdapter>()
        IntellijPresentationActivation(project).provisionOnStartup(adapter.descriptor().workspaceRoots)
        adapter.observeProjectRoots()
    }
}
