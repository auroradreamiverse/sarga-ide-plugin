package aurora.dreamiverse.sarga.ide.adapter.intellij

import com.intellij.openapi.components.service
import com.intellij.platform.lsp.api.Lsp4jServer
import com.intellij.platform.lsp.api.LspServerNotificationsHandler
import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.ide.plugins.PluginManagerCore
import com.intellij.openapi.extensions.PluginId
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.platform.lsp.api.ProjectWideLspClientDescriptor
import com.intellij.util.SystemProperties
import java.nio.file.Path

internal class SargaLspClientDescriptor(project: Project) : ProjectWideLspClientDescriptor(project, "Sarga") {
    override val lsp4jServerClass: Class<out Lsp4jServer> = SargaWorkflowServer::class.java

    override fun createLsp4jClient(handler: LspServerNotificationsHandler) =
        SargaLspClient(handler, project.service(), project.service())

    override fun isSupportedFile(file: VirtualFile): Boolean = file.fileType == SargaFileType
    override fun createCommandLine() = sargaServerCommand(
        "language-server", "aurora.dreamiverse.sarga.ide.adapter.languageserver.LanguageServerMain"
    )
}

internal fun sargaServerCommand(server: String, mainClass: String, vararg args: String): GeneralCommandLine {
    val plugin = checkNotNull(PluginManagerCore.getPlugin(PluginId.getId("aurora.dreamiverse.sarga.ide")))
    val java = Path.of(SystemProperties.getJavaHome(), "bin", if (com.intellij.openapi.util.SystemInfo.isWindows) "java.exe" else "java")
    val libraries = plugin.pluginPath.resolve("servers").resolve(server).resolve("lib").resolve("*")
    return GeneralCommandLine(java.toString(), "-cp", libraries.toString(), mainClass, *args)
}
