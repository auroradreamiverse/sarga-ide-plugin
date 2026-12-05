package aurora.dreamiverse.sarga.ide.adapter.intellij

import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.platform.lsp.api.LspIntegrationProvider

internal class IntellijSourceFeatures : LspIntegrationProvider {
    override fun fileOpened(project: Project, file: VirtualFile, clientStarter: LspIntegrationProvider.LspClientStarter) {
        if (file.fileType == SargaFileType) clientStarter.ensureClientStarted(SargaLspClientDescriptor(project))
    }
}
