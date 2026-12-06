package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaView
import com.intellij.execution.executors.DefaultRunExecutor
import com.intellij.execution.filters.HyperlinkInfo
import com.intellij.execution.filters.TextConsoleBuilderFactory
import com.intellij.execution.ui.ConsoleView
import com.intellij.execution.ui.ConsoleViewContentType
import com.intellij.execution.ui.RunContentDescriptor
import com.intellij.execution.ui.RunContentManager
import com.intellij.ide.BrowserUtil
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.JarFileSystem
import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowFactory
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.content.ContentFactory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.awt.BorderLayout
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import javax.swing.ImageIcon
import javax.swing.JComponent
import javax.swing.JPanel

@Service(Service.Level.PROJECT)
internal class IntellijEvidenceViews(private val project: Project) {
    suspend fun show(title: String, text: String) = withContext(Dispatchers.EDT) {
        tab(title, JBScrollPane(textArea(text)))
    }

    suspend fun console(title: String): ConsoleView = withContext(Dispatchers.EDT) {
        val console = TextConsoleBuilderFactory.getInstance().createBuilder(project).console
        val descriptor = RunContentDescriptor(console, null, console.component, title)
        Disposer.register(descriptor, console)
        RunContentManager.getInstance(project).showRunContent(DefaultRunExecutor.getRunExecutorInstance(), descriptor)
        console
    }

    fun receipt(
        console: ConsoleView,
        ref: ArtefactRef,
    ) {
        console.print("${ref.format} · ${ref.identity} · ", ConsoleViewContentType.NORMAL_OUTPUT)
        location(console, ref.uri)
    }

    fun location(
        console: ConsoleView,
        uri: URI,
    ) {
        if (uri.scheme == "file" && uri.authority == null) {
            console.printHyperlink(uri.toString(), HyperlinkInfo { openFile(uri) })
        } else {
            console.print(uri.toString(), ConsoleViewContentType.NORMAL_OUTPUT)
        }
        console.print("\n", ConsoleViewContentType.NORMAL_OUTPUT)
    }

    suspend fun open(uri: URI) = withContext(Dispatchers.EDT) {
        check(uri.scheme == "file") { "The Sarga SDK did not return a local file." }
        openFile(uri)
    }

    suspend fun openDependencySource(uri: URI) {
        require(uri.scheme == "file" && uri.authority == null) { "The Sarga SDK did not return a local source." }
        if (!uri.path.endsWith(".jar", ignoreCase = true) && !uri.path.endsWith(".zip", ignoreCase = true)) {
            open(uri)
            return
        }
        val sources = withContext(Dispatchers.IO) {
            val local = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(Path.of(uri))
            val archive = local?.let(JarFileSystem.getInstance()::getJarRootForLocalFile)
            checkNotNull(archive) { "The selected source archive is no longer available." }
            val entries = mutableListOf<VirtualFile>()
            val sourceTypes = setOf("kt", "java", "sarga")
            VfsUtilCore.iterateChildrenRecursively(archive, null) { entry ->
                if (!entry.isDirectory && entry.extension in sourceTypes) entries.add(entry)
                true
            }
            entries.sortedBy { it.path }
        }
        val source = project.service<IntellijRequests>().choose("Open Attached Source", sources) {
            it.path.substringAfter("!/")
        } ?: return
        withContext(Dispatchers.EDT) {
            if (!project.isDisposed && source.isValid) FileEditorManager.getInstance(project).openFile(source, true)
        }
    }

    suspend fun media(title: String, view: MediaView) {
        val resource = view.resource?.takeIf { it.scheme == "file" }?.let(Path::of)
        val isImage = view.kind.startsWith("image") || view.preview?.format in imageFormats
        val image =
            if (resource != null && Files.isRegularFile(resource) && isImage) {
                withContext(Dispatchers.IO) { ImageIcon(resource.toString()) }
            } else {
                null
            }
        withContext(Dispatchers.EDT) {
            val text = describe(view.source, view.metadata + view.settings, view.diagnostics, view.variants)
            val layout = JPanel(BorderLayout())
            layout.add(JBScrollPane(textArea(text)), BorderLayout.SOUTH)
            if (image != null && image.iconWidth > 0) {
                val label = JBLabel(image).apply { accessibleContext.accessibleName = title }
                layout.add(JBScrollPane(label), BorderLayout.CENTER)
            } else if (resource != null && Files.isRegularFile(resource)) {
                val open = javax.swing.JButton("Play saved media").apply {
                    addActionListener { BrowserUtil.browse(resource.toUri()) }
                }
                layout.add(open, BorderLayout.NORTH)
            }
            tab(title, layout)
        }
    }

    private fun openFile(uri: URI) {
        if (project.isDisposed) return
        val file = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(Path.of(uri))
        checkNotNull(file) { "The selected Sarga output is no longer available." }
        if (file.isDirectory) return
        FileEditorManager.getInstance(project).openFile(file, true)
    }

    private fun tab(title: String, component: JComponent) {
        val window = checkNotNull(ToolWindowManager.getInstance(project).getToolWindow("Sarga")) {
            "The Sarga tool window is unavailable."
        }
        val content = ContentFactory.getInstance().createContent(component, title, false)
        window.contentManager.addContent(content)
        window.contentManager.setSelectedContent(content)
        window.show()
    }

    private fun textArea(value: String) = JBTextArea(value).apply {
        isEditable = false
        caretPosition = 0
    }

    companion object {
        private val imageFormats = setOf("png", "jpg", "jpeg", "gif", "bmp")

        fun describe(
            ref: ArtefactRef,
            fields: Map<String, String> = emptyMap(),
            diagnostics: List<Diagnostic> = emptyList(),
            related: List<ArtefactRef> = emptyList(),
        ): String = buildString {
            appendLine("${ref.format} · ${ref.identity}")
            appendLine(ref.uri)
            fields.entries.forEach { appendLine("${it.key}  ${it.value}") }
            related.forEach { appendLine("${it.format} · ${it.identity} · ${it.uri}") }
            diagnostics.forEach { diagnostic ->
                appendLine("${diagnostic.severity} · ${diagnostic.code} · ${diagnostic.message}")
                diagnostic.sourceLocation?.let { source ->
                    appendLine("At " + listOfNotNull(source.file, source.line, source.column).joinToString(":"))
                }
                diagnostic.logReferences.forEach { appendLine("Native log · $it") }
            }
        }
    }
}

internal class SargaToolWindow : ToolWindowFactory {
    override fun createToolWindowContent(project: Project, toolWindow: ToolWindow) {
        val inventory = IntellijInventoryTree(project)
        val content = ContentFactory.getInstance().createContent(inventory.component, "Projects", false)
        content.isCloseable = false
        content.setDisposer(inventory)
        toolWindow.contentManager.addContent(content)
    }
}
