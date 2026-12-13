package aurora.dreamiverse.sarga.ide.adapter.intellij

import com.intellij.openapi.Disposable
import com.intellij.openapi.fileEditor.FileEditor
import com.intellij.openapi.fileEditor.FileEditorPolicy
import com.intellij.openapi.fileEditor.FileEditorProvider
import com.intellij.openapi.fileEditor.FileEditorState
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.UserDataHolderBase
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.testFramework.LightVirtualFile
import java.beans.PropertyChangeListener
import javax.swing.JComponent

internal class SargaEditorFile(
    title: String,
    val view: JComponent,
    val owner: Disposable?,
) : LightVirtualFile(title)

internal class SargaEditorProvider : FileEditorProvider {
    override fun accept(
        project: Project,
        file: VirtualFile,
    ): Boolean = file is SargaEditorFile

    override fun getEditorTypeId(): String = "sarga.evidence.editor"

    override fun getPolicy(): FileEditorPolicy = FileEditorPolicy.HIDE_DEFAULT_EDITOR

    override fun createEditor(
        project: Project,
        file: VirtualFile,
    ): FileEditor = SargaEditor(file as SargaEditorFile)
}

private class SargaEditor(
    private val input: SargaEditorFile,
) : UserDataHolderBase(),
    FileEditor {
    init {
        input.owner?.let { Disposer.register(this, it) }
    }

    override fun getFile(): VirtualFile = input

    override fun getName(): String = "Sarga"

    override fun getComponent(): JComponent = input.view

    override fun getPreferredFocusedComponent(): JComponent = input.view

    override fun setState(state: FileEditorState) = Unit

    override fun isModified(): Boolean = false

    override fun isValid(): Boolean = input.isValid

    override fun addPropertyChangeListener(listener: PropertyChangeListener) = Unit

    override fun removePropertyChangeListener(listener: PropertyChangeListener) = Unit

    override fun dispose() = Unit
}
