package aurora.dreamiverse.sarga.ide.adapter.intellij

import com.intellij.icons.AllIcons
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceSpan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.requirePresentationViewUri
import com.intellij.diff.DiffContentFactory
import com.intellij.diff.DiffManager
import com.intellij.diff.requests.SimpleDiffRequest
import com.intellij.execution.executors.DefaultRunExecutor
import com.intellij.execution.filters.HyperlinkInfo
import com.intellij.execution.filters.TextConsoleBuilderFactory
import com.intellij.execution.ui.ConsoleView
import com.intellij.execution.ui.ConsoleViewContentType
import com.intellij.execution.ui.RunContentDescriptor
import com.intellij.execution.ui.RunContentManager
import com.intellij.ide.BrowserUtil
import com.intellij.ide.actions.RevealFileAction
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.project.Project
import com.intellij.openapi.Disposable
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
import com.intellij.ui.jcef.JBCefApp
import com.intellij.ui.jcef.JBCefBrowser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.awt.BorderLayout
import java.awt.FlowLayout
import java.awt.Image
import java.io.OutputStream
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.security.DigestInputStream
import java.util.HexFormat
import java.awt.event.ActionEvent
import java.awt.event.KeyEvent
import javax.swing.AbstractAction
import javax.swing.ImageIcon
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.KeyStroke

@Service(Service.Level.PROJECT)
internal class IntellijEvidenceViews(
    private val project: Project,
) {
    suspend fun editorText(
        title: String,
        text: String,
    ) = withContext(Dispatchers.EDT) {
        openEditor(title, JBScrollPane(textArea(text)))
    }

    private val galleries = mutableMapOf<URI, SargaEditorFile>()

    internal fun openEditor(
        title: String,
        component: JComponent,
        owner: Disposable? = null,
    ): SargaEditorFile? {
        if (project.isDisposed) {
            owner?.let(Disposer::dispose)
            return null
        }
        try {
            val editors = FileEditorManager.getInstance(project)
            val file = SargaEditorFile(title, component, owner)
            check(editors.openFile(file, true).isNotEmpty()) { "The Sarga editor view could not be opened." }
            return file
        } catch (failure: Exception) {
            owner?.let(Disposer::dispose)
            throw failure
        }
    }

    suspend fun show(
        title: String,
        text: String,
    ) = withContext(Dispatchers.EDT) {
        tab(title, JBScrollPane(textArea(text)))
    }

    suspend fun show(title: String, text: String, actions: Map<String, suspend () -> Unit>) =
        withContext(Dispatchers.EDT) {
            val requests = project.service<IntellijRequests>()
            val content = JPanel(BorderLayout())
            content.add(JBScrollPane(textArea(text)), BorderLayout.CENTER)
            val controls = JPanel(FlowLayout(FlowLayout.LEADING))
            for ((label, perform) in actions) {
                controls.add(JButton(label).apply { addActionListener { requests.action { perform() } } })
            }
            content.add(controls, BorderLayout.SOUTH)
            tab(title, content)
        }

    suspend fun results(
        title: String,
        receipts: List<ArtefactView>,
        notes: List<String> = emptyList(),
        openLogs: (suspend () -> Unit)? = null,
        action: suspend (IntellijResultCommand, ArtefactView) -> Unit,
    ) = withContext(Dispatchers.EDT) {
        if (project.isDisposed) return@withContext
        val requests = project.service<IntellijRequests>()
        val logs =
            openLogs?.let { showLogs ->
                { requests.action { showLogs() } }
            }
        val panel =
            IntellijResultsPanel(receipts, notes, logs, { component, event, row ->
                showArtefactContextMenu(project, component, event, row.ref)
            }) { command, row -> requests.action { action(command, row) } }
        tab(title, panel)
    }

    suspend fun renderEvidence(evidence: IntellijRenderResults) {
        project.service<IntellijScopedResults>().present("Render Evidence", evidence.receipts, listOf(evidence.summary))
    }

    suspend fun storyboard(
        title: String,
        outline: IntellijStoryboardItem,
        initial: IntellijStoryboardItem? = null,
        galleryRoot: URI? = null,
        reveal: Boolean = galleryRoot == null,
    ) = withContext(Dispatchers.EDT) {
        val requests = project.service<IntellijRequests>()
        val panel =
            IntellijStoryboardPanel(outline = outline, initial = initial, open = requests::action) { ref, accept ->
                requests.action {
                    val thumbnail = storyboardImage(ref)
                    withContext(Dispatchers.EDT) { accept(thumbnail) }
                }
            }
        if (galleryRoot == null) {
            tab(title, panel)
        } else {
            galleryEditor(title, galleryRoot, panel, reveal)
        }
    }

    private fun galleryEditor(
        title: String,
        root: URI,
        component: JComponent,
        reveal: Boolean,
    ) {
        if (project.isDisposed) return
        val editors = FileEditorManager.getInstance(project)
        val current = galleries[root]
        if (current != null && editors.isFileOpen(current)) {
            current.view.removeAll()
            current.view.add(component, BorderLayout.CENTER)
            current.view.revalidate()
            current.view.repaint()
            if (reveal) editors.openFile(current, true)
            return
        }
        if (!reveal) return
        val container = JPanel(BorderLayout()).apply { add(component, BorderLayout.CENTER) }
        openEditor(title, container)?.let { galleries[root] = it }
    }

    private val storyboardEditors = mutableMapOf<URI, Pair<SargaEditorFile, IntellijStoryboardWorkspace>>()

    suspend fun storyboardWorkspace(root: URI, reveal: Boolean): IntellijStoryboardWorkspace? = withContext(Dispatchers.EDT) {
        if (project.isDisposed) return@withContext null
        val manager = FileEditorManager.getInstance(project)
        val current = storyboardEditors[root]
        if (current != null && manager.isFileOpen(current.first)) {
            if (reveal) manager.openFile(current.first, true)
            return@withContext current.second
        }
        if (!reveal) return@withContext null
        val player = IntellijStoryboardWorkspace()
        val file = openEditor("Storyboard Player", player.component, player) ?: return@withContext null
        storyboardEditors[root] = file to player
        Disposer.register(player, Disposable {
            if (storyboardEditors[root]?.first === file) storyboardEditors.remove(root)
        })
        player.status("Select a storyboard in the Sarga sidebar.")
        player
    }

    fun presentationPanels(
        title: String,
        panels: List<Pair<String, URI?>>,
        first: Int,
    ): Pair<JComponent, Disposable?> {
        check(panels.isNotEmpty()) { "The storyboard has no authored panels." }
        panels.mapNotNull { it.second }.forEach(::requirePresentationViewUri)
        val browser = if (JBCefApp.isSupported()) JBCefBrowser() else null
        val image = IntellijStoryboardImage(browser)
        val preview = JBLabel("Embedded panel image unavailable", javax.swing.SwingConstants.CENTER)
        val caption = JBLabel("", javax.swing.SwingConstants.CENTER)
        val counter = JBLabel()
        val previous = JButton("‹").apply { accessibleContext.accessibleName = "Previous panel" }
        val next = JButton("›").apply { accessibleContext.accessibleName = "Next panel" }
        var index = first.coerceIn(panels.indices)
        val fit = JButton().apply {
            setStoryboardIcon(AllIcons.Graph.ActualZoom, "Fit to viewer")
            addActionListener { image.fit() }
        }

        fun select(position: Int) {
            if (position !in panels.indices) return
            index = position
            val (label, uri) = panels[index]
            caption.text = label
            counter.text = "${index + 1} / ${panels.size}"
            previous.isEnabled = index > 0
            next.isEnabled = index < panels.lastIndex
            image.show(uri)
            fit.isEnabled = uri != null
            preview.text = if (uri == null) "No image for this panel." else "Embedded panel image unavailable"
        }
        previous.addActionListener { select(index - 1) }
        next.addActionListener { select(index + 1) }
        val controls =
            JPanel(BorderLayout()).apply {
                val magnification = JPanel().apply {
                    add(fit)
                }
                val navigation = JPanel().apply {
                    add(previous)
                    add(counter)
                    add(next)
                }
                add(magnification, BorderLayout.WEST)
                add(navigation, BorderLayout.CENTER)
            }
        val surface = browser?.component ?: preview
        val content = object : JPanel(null) {
            init {
                add(caption)
                add(surface)
                add(controls)
            }

            override fun doLayout() {
                val fullScreen = isStoryboardFullScreen()
                val heading = if (fullScreen) 0 else caption.preferredSize.height
                val navigation = if (fullScreen) storyboardNavigationHeight(height) else controls.preferredSize.height
                caption.isVisible = !fullScreen
                caption.setBounds(0, 0, width, heading)
                surface.setBounds(0, heading, width, (height - heading - navigation).coerceAtLeast(0))
                controls.setBounds(0, height - navigation, width, navigation)
            }
        }
        fun key(action: String) {
            when (action) {
                "ArrowLeft" -> select(index - 1)
                "ArrowRight" -> select(index + 1)
                "Escape" -> content.exitStoryboardFullScreen()
            }
        }
        val gestures = mapOf(KeyEvent.VK_LEFT to "ArrowLeft", KeyEvent.VK_RIGHT to "ArrowRight", KeyEvent.VK_ESCAPE to "Escape")
        for ((code, action) in gestures) {
            content.getInputMap(JComponent.WHEN_ANCESTOR_OF_FOCUSED_COMPONENT).put(KeyStroke.getKeyStroke(code, 0), action)
            content.actionMap.put(action, object : AbstractAction() {
                override fun actionPerformed(event: ActionEvent?) = key(action)
            })
        }
        image.bindKeys(::key)
        select(index)
        content.accessibleContext.accessibleName = title
        return content to browser
    }

    suspend fun storyboardImage(ref: ArtefactRef, thumbnail: Boolean = true): ImageIcon? =
        withContext(Dispatchers.IO) {
            val format = ref.format.lowercase().removePrefix("image/")
            if (format !in imageFormats || ref.uri.scheme != "file" || ref.uri.authority != null) {
                return@withContext null
            }
            val path = Path.of(ref.uri)
            val bytes = try {
                Files.readAllBytes(path)
            } catch (_: java.io.IOException) {
                return@withContext null
            }
            val digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))
            if (digest != ref.identity) return@withContext null
            val image = ImageIcon(bytes, path.toString())
            if (image.iconWidth <= 0 || image.iconHeight <= 0) return@withContext null
            if (!thumbnail) return@withContext image
            val ratio = minOf(1.0, 340.0 / image.iconWidth, 190.0 / image.iconHeight)
            if (ratio == 1.0) image else ImageIcon(
                image.image.getScaledInstance(
                    (image.iconWidth * ratio).toInt().coerceAtLeast(1),
                    (image.iconHeight * ratio).toInt().coerceAtLeast(1),
                    Image.SCALE_SMOOTH,
                ),
                path.toString(),
            )
        }

    suspend fun storyboardPlayback(
        title: String,
        clock: IntellijPlaybackClock,
        initial: Long,
        notes: String,
        shots: List<IntellijPlaybackMarker> = emptyList(),
        handoff: (suspend (Long) -> Unit)? = null,
        load: suspend (Long) -> IntellijPlaybackFrame,
    ) = withContext(Dispatchers.EDT) {
        if (project.isDisposed) return@withContext
        val player = IntellijStoryboardPlayer(clock, initial, notes, shots, load, handoff)
        tab(title, player, player)
    }

    suspend fun storyboardStream(
        title: String,
        file: Path,
        notes: String,
        handoff: (suspend () -> Unit)?,
    ) = withContext(Dispatchers.EDT) {
        if (project.isDisposed) return@withContext
        val requests = project.service<IntellijRequests>()
        val content = JPanel(BorderLayout())
        val evidence = textArea(notes).apply { rows = 8 }
        content.add(JBScrollPane(evidence), BorderLayout.SOUTH)
        handoff?.let { open ->
            content.add(
                JButton("Open in Native Tool").apply {
                    addActionListener { requests.action { open() } }
                },
                BorderLayout.NORTH,
            )
        }
        val browser = if (JBCefApp.isSupported()) JBCefBrowser(file.toUri().toASCIIString()) else null
        if (browser == null) {
            content.add(JBLabel("Embedded playback is unavailable in this IDE session."), BorderLayout.CENTER)
        } else {
            browser.component.accessibleContext.accessibleName = "Saved storyboard audio or video"
            content.add(browser.component, BorderLayout.CENTER)
        }
        tab(title, content, browser)
    }

    suspend fun presentation(
        title: String,
        uri: URI,
        editor: Boolean = false,
        closed: () -> Unit = {},
    ) = withContext(Dispatchers.EDT) {
        if (project.isDisposed) {
            closed()
            return@withContext
        }
        val (panel, owner) = presentationComponent(title, uri, closed)
        if (editor) openEditor(title, panel, owner) else tab(title, panel, owner)
        Unit
    }

    fun presentationComponent(title: String, uri: URI, closed: () -> Unit): Pair<JComponent, Disposable> {
        requirePresentationViewUri(uri)
        val owner = Disposer.newDisposable("Sarga Presentation view")
        Disposer.register(owner, Disposable { closed() })
        try {
            val browser = if (JBCefApp.isSupported()) JBCefBrowser(uri.toASCIIString()) else null
            val panel = JPanel(BorderLayout())
            if (browser == null) {
                val open = JButton("Open Presentation in Browser").apply { addActionListener { BrowserUtil.browse(uri) } }
                panel.add(open, BorderLayout.CENTER)
            } else {
                Disposer.register(owner, browser)
                browser.component.accessibleContext.accessibleName = title
                panel.add(browser.component, BorderLayout.CENTER)
            }
            return panel to owner
        } catch (failure: Exception) {
            Disposer.dispose(owner)
            throw failure
        }
    }

    suspend fun compare(before: ArtefactView, after: ArtefactView) = withContext(Dispatchers.EDT) {
        val texts = DiffContentFactory.getInstance()
        val comparison = SimpleDiffRequest(
            "Compare Sarga Receipts",
            texts.create(project, describeReceipt(before)),
            texts.create(project, describeReceipt(after)),
            before.ref.receiptId ?: before.ref.identity,
            after.ref.receiptId ?: after.ref.identity,
        )
        DiffManager.getInstance().showDiff(project, comparison)
    }

    suspend fun reveal(uri: URI) = withContext(Dispatchers.EDT) {
        check(uri.scheme == "file" && uri.authority == null) { "The Sarga SDK did not return a local file." }
        val path = Path.of(uri)
        check(Files.exists(path)) { "The selected Sarga output is no longer available." }
        RevealFileAction.openFile(path)
    }

    suspend fun source(uri: URI, span: SourceSpan?) {
        val offset = span?.takeIf { it.uri == uri }?.contentDigest?.let { digest ->
            val matches = withContext(Dispatchers.IO) {
                uri.scheme == "file" && uri.authority == null && Files.isRegularFile(Path.of(uri)) &&
                    runSourceDigest(Files.readString(Path.of(uri))) == digest
            }
            if (matches) span.range.start else null
        }
        withContext(Dispatchers.EDT) {
            check(uri.scheme == "file" && uri.authority == null) { "The Sarga SDK did not return a local source." }
            val file = checkNotNull(LocalFileSystem.getInstance().refreshAndFindFileByNioFile(Path.of(uri))) {
                "The producing source is no longer available."
            }
            val documents = FileDocumentManager.getInstance()
            val dirty = documents.getCachedDocument(file)?.let(documents::isDocumentUnsaved) == true
            val position = offset?.takeUnless { dirty }?.let { OpenFileDescriptor(project, file, it) }
                ?: OpenFileDescriptor(project, file)
            position.navigate(true)
        }
    }

    suspend fun console(title: String): ConsoleView =
        withContext(Dispatchers.EDT) {
            val console = TextConsoleBuilderFactory.getInstance().createBuilder(project).console
            val descriptor = RunContentDescriptor(console, null, console.component, title)
            Disposer.register(descriptor, console)
            RunContentManager
                .getInstance(
                    project,
                ).showRunContent(DefaultRunExecutor.getRunExecutorInstance(), descriptor)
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
            } else if (resource != null && resource.extension() in embeddedMediaFormats &&
                Files.isRegularFile(resource) && JBCefApp.isSupported()
            ) {
                val player = JBCefBrowser(resource.toUri().toASCIIString())
                layout.add(player.component, BorderLayout.CENTER)
                tab(title, layout, player)
                return@withContext
            } else if (resource != null && resource.extension() in embeddedMediaFormats &&
                Files.isRegularFile(resource)
            ) {
                val open =
                    javax.swing.JButton("Play saved media").apply {
                        addActionListener { BrowserUtil.browse(resource.toUri()) }
                    }
                layout.add(open, BorderLayout.NORTH)
            }
            tab(title, layout)
        }
    }

    private fun openFile(uri: URI) {
        if (project.isDisposed) return
        val path = Path.of(uri)
        check(Files.exists(path)) { "The selected Sarga output is no longer available." }
        val file = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(path)
        checkNotNull(file) { "The selected Sarga output is no longer available." }
        if (file.isDirectory) return
        FileEditorManager.getInstance(project).openFile(file, true)
    }

    private fun tab(
        title: String,
        component: JComponent,
        owner: Disposable? = null,
    ) {
        val window =
            checkNotNull(ToolWindowManager.getInstance(project).getToolWindow("Sarga")) {
                "The Sarga tool window is unavailable."
            }
        val manager = window.contentManager
        val content = ContentFactory.getInstance().createContent(component, title, false)
        owner?.let(content::setDisposer)
        manager.addContent(content)
        manager.setSelectedContent(content)
        window.show()
    }

    private fun textArea(value: String) = JBTextArea(value).apply {
        isEditable = false
        caretPosition = 0
    }

    companion object {
        private val imageFormats = setOf("png", "jpg", "jpeg", "gif", "bmp")
        private val embeddedMediaFormats = setOf("mp4", "webm", "mov", "mp3", "wav", "flac", "ogg", "m4a")

        fun describeReceipt(view: ArtefactView): String = buildString {
            append(describe(view.ref, view.metadata, view.diagnostics, view.entries))
            view.ref.receiptId?.let { appendLine("Receipt · $it") }
            view.ref.nativeOperationId?.let { appendLine("Operation · $it") }
            view.ref.launch?.let { launch ->
                launch.platform?.let { appendLine("Platform · $it") }
                if (launch.roles.isNotEmpty()) appendLine("Roles · ${launch.roles.joinToString(", ")}")
                appendLine("Variant · ${launch.variant}")
            }
            view.ref.buildEvidence?.let {
                appendLine("Stage · ${it.stageId}")
                appendLine("Toolchain · ${it.toolchain}")
            }
            sources(view).forEach { appendLine("Source · $it") }
            inputReceipts(view).forEach { appendLine("Input receipt · $it") }
            view.representation?.let { appendLine(it) }
        }

        fun sources(view: ArtefactView): List<URI> =
            (listOfNotNull(view.ref.source?.uri) + view.sources + view.ref.buildEvidence?.sources.orEmpty()).distinct()

        fun inputReceipts(view: ArtefactView): List<String> =
            (view.dependencyReceiptIds + view.ref.buildEvidence?.inputReceiptIds.orEmpty()).distinct()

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
                diagnostic.log?.let { appendLine("Log receipt · ${it.uri}") }
            }
        }
    }
}

private fun Path.extension(): String = fileName.toString().substringAfterLast('.', "").lowercase()

internal fun storyboardFileDigest(path: Path): String {
    val digest = MessageDigest.getInstance("SHA-256")
    Files.newInputStream(path).use { input ->
        DigestInputStream(input, digest).transferTo(OutputStream.nullOutputStream())
    }
    return HexFormat.of().formatHex(digest.digest())
}

internal class SargaToolWindow : ToolWindowFactory {
    override fun createToolWindowContent(project: Project, toolWindow: ToolWindow) {
        val inventory = IntellijInventoryTree(project)
        val content = ContentFactory.getInstance().createContent(inventory.component, "Projects", false)
        content.isCloseable = false
        content.setDisposer(inventory)
        toolWindow.contentManager.addContent(content)
        toolWindow.setTitleActions(listOf(NewSargaProjectFormAction()))
    }
}
