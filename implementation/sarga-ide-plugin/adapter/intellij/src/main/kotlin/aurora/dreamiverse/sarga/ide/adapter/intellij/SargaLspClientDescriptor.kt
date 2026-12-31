package aurora.dreamiverse.sarga.ide.adapter.intellij

import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.openapi.application.PathManager
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.platform.lsp.api.Lsp4jServer
import com.intellij.platform.lsp.api.LspClientDescriptor
import com.intellij.platform.lsp.api.LspServer
import com.intellij.platform.lsp.api.LspServerListener
import com.intellij.platform.lsp.api.LspServerNotificationsHandler
import com.intellij.platform.lsp.api.customization.LspCodeActionsSupport
import com.intellij.platform.lsp.api.customization.LspCustomization
import com.intellij.platform.lsp.api.customization.LspIntentionAction
import com.intellij.platform.lsp.api.customization.LspOptimizeImportsDisabled
import com.intellij.platform.lsp.api.customization.LspRenameDisabled
import com.intellij.util.SystemProperties
import org.eclipse.lsp4j.CodeAction
import org.eclipse.lsp4j.CodeActionKind
import org.eclipse.lsp4j.InitializeResult
import java.nio.file.Path

internal class SargaLspClientDescriptor(
    project: Project,
    val workspaceRoots: Set<Path>,
) : LspClientDescriptor(project, "Sarga") {
    override val lsp4jServerClass: Class<out Lsp4jServer> = SargaRuntimeServer::class.java
    override val lspCustomization: LspCustomization = SargaLspCustomization()

    @Volatile
    var usesDynamicWatcher = false
        private set

    override val lspServerListener =
        object : LspServerListener {
            override fun serverInitialized(result: InitializeResult) {
                project.service<IntellijAdapter>().refreshProjectRoots()
            }
        }

    override fun createLsp4jClient(handler: LspServerNotificationsHandler) =
        SargaLspClient(handler, project.service(), project.service())

    override fun isSupportedFile(file: VirtualFile): Boolean = file.fileType == SargaFileType

    override fun createInitializeParams() =
        super.createInitializeParams().apply {
            workspaceFolders = workspaceRoots.map(::workspaceFolder)
            usesDynamicWatcher = capabilities.workspace?.didChangeWatchedFiles?.dynamicRegistration == true
        }

    override fun createCommandLine() =
        sargaServerCommand(
            "language-server",
            "aurora.dreamiverse.sarga.ide.adapter.languageserver.LanguageServerMain",
        )
}

private class SargaLspCustomization : LspCustomization() {
    override val optimizeImportsCustomizer = LspOptimizeImportsDisabled
    override val renameCustomizer = LspRenameDisabled
    override val codeActionsCustomizer = object : LspCodeActionsSupport() {
        override fun createIntentionAction(server: LspServer, codeAction: CodeAction): LspIntentionAction? =
            when (codeAction.kind) {
                CodeActionKind.SourceOrganizeImports -> SargaReviewedImports(server, codeAction)
                CodeActionKind.RefactorRewrite -> null
                else -> super.createIntentionAction(server, codeAction)
            }
    }
}

internal fun sargaServerCommand(
    server: String,
    mainClass: String,
    vararg args: String,
): GeneralCommandLine {
    val plugin = checkNotNull(sargaPluginDirectory()) {
        "Could not locate the installed Sarga IntelliJ adapter."
    }
    val java =
        Path.of(
            SystemProperties.getJavaHome(),
            "bin",
            if (com.intellij.openapi.util.SystemInfo.isWindows) "java.exe" else "java",
        )
    val libraries =
        plugin
            .resolve("servers")
            .resolve(server)
            .resolve("lib")
            .resolve("*")
    return GeneralCommandLine(java.toString(), "-cp", libraries.toString(), mainClass, *args)
}

internal fun sargaPluginDirectory(): Path? =
    PathManager.getJarForClass(SargaLspClientDescriptor::class.java)?.parent?.parent
