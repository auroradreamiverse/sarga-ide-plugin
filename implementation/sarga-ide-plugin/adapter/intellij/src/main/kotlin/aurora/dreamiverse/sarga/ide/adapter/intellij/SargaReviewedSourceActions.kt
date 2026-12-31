package aurora.dreamiverse.sarga.ide.adapter.intellij

import com.intellij.codeInsight.intention.IntentionAction
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.DataContext
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.Project
import com.intellij.platform.lsp.api.LspServer
import com.intellij.platform.lsp.api.customization.LspIntentionAction
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.refactoring.rename.RenameHandler
import org.eclipse.lsp4j.CodeAction

internal class SargaReviewedRename : RenameHandler {
    override fun isAvailableOnDataContext(context: DataContext): Boolean {
        val file = CommonDataKeys.PSI_FILE.getData(context)
        val editor = CommonDataKeys.EDITOR.getData(context)
        return file != null && editor != null && sargaSourceAnchor(file, editor) != null
    }

    override fun isRenaming(context: DataContext): Boolean = isAvailableOnDataContext(context)

    override fun invoke(
        project: Project,
        editor: Editor,
        file: PsiFile,
        context: DataContext,
    ) {
        reviewSourceAction(file, editor, IntellijSourceAction.RENAME)
    }

    override fun invoke(
        project: Project,
        elements: Array<out PsiElement>,
        context: DataContext,
    ) {
        val file = CommonDataKeys.PSI_FILE.getData(context) ?: return
        val editor = CommonDataKeys.EDITOR.getData(context) ?: return
        reviewSourceAction(file, editor, IntellijSourceAction.RENAME)
    }
}

internal class SargaReviewedImports(
    server: LspServer,
    action: CodeAction,
) : LspIntentionAction(server, action) {
    override fun invoke(
        project: Project,
        editor: Editor,
        psiFile: PsiFile,
    ) {
        reviewSourceAction(psiFile, editor, IntellijSourceAction.ORGANIZE_IMPORTS)
    }
}

internal class ExtractSargaSource : SargaEditorRefactor(IntellijSourceAction.EXTRACT, "Extract")

internal class InlineSargaSource : SargaEditorRefactor(IntellijSourceAction.INLINE, "Inline")

internal class MoveSargaSource : SargaEditorRefactor(IntellijSourceAction.MOVE, "Move")

internal class GenerateSargaMembers : SargaEditorRefactor(IntellijSourceAction.GENERATE_MEMBERS, "Generate Members")

internal abstract class SargaEditorRefactor(
    private val action: IntellijSourceAction,
    private val label: String,
) : IntentionAction {
    override fun getText() = label

    override fun getFamilyName() = label

    override fun startInWriteAction() = false

    override fun isAvailable(
        project: Project,
        editor: Editor?,
        file: PsiFile?,
    ): Boolean {
        val selected = if (file != null && editor != null) sargaSourceAnchor(file, editor) else null
        val allowed = action != IntellijSourceAction.EXTRACT || editor?.selectionModel?.hasSelection() == true
        val anchor = selected?.file?.takeIf { allowed } ?: return false
        val workspace = project.service<IntellijAdapter>().projectFor(anchor)?.project
        val operation = "editor.edits.preview.${action.sdkAction}"
        return workspace?.targets?.any { operation in it.capabilities.available } == true
    }

    override fun invoke(
        project: Project,
        editor: Editor?,
        file: PsiFile?,
    ) {
        if (file != null && editor != null) reviewSourceAction(file, editor, action)
    }
}

private fun reviewSourceAction(
    file: PsiFile,
    editor: Editor,
    action: IntellijSourceAction,
) {
    val anchor = sargaSourceAnchor(file, editor) ?: return
    val owner = file.project
    owner.service<IntellijRequests>().action {
        owner.service<IntellijMenuContext>().invoke(anchor, action.id)
    }
}

private fun sargaSourceAnchor(
    file: PsiFile,
    editor: Editor,
): IntellijActionAnchor? {
    val document = editor.document
    val source =
        file.virtualFile?.takeIf {
            it.fileType == SargaFileType && FileDocumentManager.getInstance().getFile(document) == it
        }
    val adapter = file.project.service<IntellijAdapter>()
    val workspace = source?.let(adapter::projectFor)?.project?.workspace
    if (source == null || workspace == null) return null
    val selection =
        IntellijActionSource(document, document.modificationStamp, editor.selectedRange(), editor.caretModel.offset)
    return IntellijActionAnchor(source, null, workspace, selection)
}
