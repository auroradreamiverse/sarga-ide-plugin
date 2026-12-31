package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Range
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceSpan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import com.intellij.ide.projectView.ProjectView
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionPlaces
import com.intellij.openapi.actionSystem.IdeActions
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.wm.ToolWindowId
import com.intellij.openapi.wm.ToolWindowManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.eclipse.lsp4j.ImplementationParams
import org.eclipse.lsp4j.Location
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat

@Service(Service.Level.PROJECT)
internal class IntellijSourceActions(
    private val project: Project,
) {
    private val requests get() = project.service<IntellijRequests>()

    suspend fun revealAuthoredSource(
        path: Path,
        span: SourceSpan? = null,
    ) {
        val current =
            withContext(Dispatchers.IO) {
                val digest = span?.contentDigest
                digest == null ||
                    HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(path))) ==
                    digest
            }
        withContext(Dispatchers.EDT) {
            val file =
                checkNotNull(LocalFileSystem.getInstance().refreshAndFindFileByNioFile(path)) {
                    "The registered Sarga source could not be located."
                }
            val reveal =
                Runnable {
                    ProjectView.getInstance(project).select(null, file, false)
                }
            val window = ToolWindowManager.getInstance(project).getToolWindow(ToolWindowId.PROJECT_VIEW)
            if (window == null || window.isVisible) reveal.run() else window.show(reveal)
            val documents = FileDocumentManager.getInstance()
            val unsaved = documents.getCachedDocument(file)?.let(documents::isDocumentUnsaved) == true
            val start = span?.range?.start?.takeIf { current && !unsaved }
            if (start == null) {
                OpenFileDescriptor(project, file).navigate(true)
            } else {
                OpenFileDescriptor(project, file, start).navigate(true)
            }
        }
    }

    suspend fun perform(
        action: IntellijSourceAction,
        anchor: IntellijActionAnchor,
        target: TargetRef?,
        preferredTarget: TargetRef?,
    ) {
        val source = withContext(Dispatchers.EDT) { currentSource(anchor) }
        val selected = checkNotNull(target) { "Select the current Sarga target for this document." }
        if (selected != preferredTarget) {
            requests.read { it.selectTarget(selected) }
        }
        when {
            action.nativeId != null -> {
                withContext(Dispatchers.EDT) {
                    currentSource(anchor)
                    val manager = ActionManager.getInstance()
                    val native =
                        checkNotNull(manager.getAction(action.nativeId)) { "IntelliJ cannot open this Sarga action." }
                    manager.tryToExecute(native, null, source.editor.contentComponent, ActionPlaces.EDITOR_POPUP, true)
                }
            }

            action == IntellijSourceAction.IMPLEMENTATION -> {
                implementations(source, anchor)
            }

            else -> {
                IntellijSourceEdits(project, requests).run(action, anchor, source, selected)
            }
        }
    }

    private suspend fun implementations(
        source: IntellijSourceEditor,
        anchor: IntellijActionAnchor,
    ) {
        val client = requests.client()
        val request =
            withContext(Dispatchers.EDT) {
                currentSource(anchor)
                ImplementationParams(client.getDocumentIdentifier(source.file), source.position(source.caret))
            }
        val result = client.sendRequest { it.textDocumentService.implementation(request) }
        val locations =
            if (result?.isLeft == true) {
                result.left.map { Location(it.uri, it.range) }
            } else {
                result?.right.orEmpty().map { Location(it.targetUri, it.targetSelectionRange) }
            }
        if (locations.isEmpty()) {
            requests.inform("Sarga found no implementation at the current selection.")
            return
        }
        val found =
            locations.singleOrNull()
                ?: requests.choose(
                    "Go to Sarga Implementation",
                    locations,
                ) { "${it.uri} · line ${it.range.start.line + 1}" }
                ?: return
        withContext(Dispatchers.EDT) {
            currentSource(anchor)
            val file = client.descriptor.findFileByUri(found.uri)
            checkNotNull(file) { "The implementation source reported by Sarga is unavailable." }
            OpenFileDescriptor(project, file, found.range.start.line, found.range.start.character).navigate(true)
        }
    }

    fun currentSource(anchor: IntellijActionAnchor): IntellijSourceEditor {
        ApplicationManager.getApplication().assertIsDispatchThread()
        val file = anchor.file
        val selection = anchor.source
        val editor = FileEditorManager.getInstance(project).selectedTextEditor
        check(
            file != null && selection != null && editor != null && editor.document === selection.document &&
                anchor.stillCurrent() && editor.selectedRange() == selection.range &&
                (selection.caret == null || selection.caret == editor.caretModel.offset),
        ) { STALE_SARGA_EDIT }
        return IntellijSourceEditor(file, editor, selection.range, editor.caretModel.offset)
    }
}

internal enum class IntellijSourceAction(
    val id: String,
    val nativeId: String? = null,
    val sdkAction: String? = null,
) {
    DEFINITION("source.definition", IdeActions.ACTION_GOTO_DECLARATION),
    TYPE("source.type", IdeActions.ACTION_GOTO_TYPE_DECLARATION),
    IMPLEMENTATION("source.implementation"),
    REFERENCES("source.references", IdeActions.ACTION_FIND_USAGES),
    TYPE_HIERARCHY("source.type-hierarchy", IdeActions.ACTION_TYPE_HIERARCHY),
    CALL_HIERARCHY("source.call-hierarchy", IdeActions.ACTION_CALL_HIERARCHY),
    FORMAT("source.format", IdeActions.ACTION_EDITOR_REFORMAT),
    QUICK_FIX("source.quick-fix", IdeActions.ACTION_SHOW_INTENTION_ACTIONS),
    ORGANIZE_IMPORTS("source.organize-imports", sdkAction = "organizeImports"),
    RENAME("source.rename"),
    EXTRACT("source.extract", sdkAction = "extract"),
    INLINE("source.inline", sdkAction = "inline"),
    MOVE("source.move", sdkAction = "move"),
    GENERATE_MEMBERS("source.generate-members", sdkAction = "generateMembers"),
    ;

    companion object {
        fun forId(id: String): IntellijSourceAction? = entries.firstOrNull { it.id == id }
    }
}

internal data class IntellijSourceEditor(
    val file: VirtualFile,
    val editor: Editor,
    val range: Range,
    val caret: Int,
) {
    fun position(offset: Int): org.eclipse.lsp4j.Position {
        val document = editor.document
        val line = document.getLineNumber(offset)
        return org.eclipse.lsp4j.Position(line, offset - document.getLineStartOffset(line))
    }
}

internal fun Editor.selectedRange(): Range =
    if (selectionModel.hasSelection()) {
        Range(selectionModel.selectionStart, selectionModel.selectionEnd)
    } else {
        Range(caretModel.offset, caretModel.offset)
    }
