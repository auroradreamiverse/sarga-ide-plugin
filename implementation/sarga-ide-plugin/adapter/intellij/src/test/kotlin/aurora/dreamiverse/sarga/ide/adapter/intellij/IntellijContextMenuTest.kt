package aurora.dreamiverse.sarga.ide.adapter.intellij

import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionPlaces
import com.intellij.openapi.actionSystem.ActionUiKind
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.DataContext
import com.intellij.openapi.actionSystem.impl.SimpleDataContext
import com.intellij.openapi.application.EDT
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.roots.ModuleRootModificationUtil
import com.intellij.openapi.vfs.VfsUtil
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.nio.file.Files
import java.nio.file.Path

internal class IntellijContextMenuTest : IntellijSdkPlatformTestCase() {
    fun testOneMenuResolvesTheProjectFolderAndRejectsAnEditedCaretContext() {
        environmentPath("SARGA_SDK_EXECUTABLE")
        val scratch = Files.createTempDirectory("sarga-intellij-context-menu-").toRealPath()
        val workspace = interact { seedPreviewStudio(requests, scratch) }
        val directory = Path.of(workspace.workspace.root)
        val folder = checkNotNull(VfsUtil.findFile(directory, true))
        val source = checkNotNull(VfsUtil.findFile(directory.resolve("src/main/sarga/example/Main.sarga"), true))
        ModuleRootModificationUtil.addContentRoot(module, folder)
        try {
            val menu = ActionManager.getInstance().getAction("Sarga.ProjectActions") as SargaContextMenu
            val rootNode = IntellijInventoryNode(workspace.workspace.id, workspace)
            val projectView =
                SimpleDataContext
                    .builder()
                    .add(CommonDataKeys.PROJECT, project)
                    .add(CommonDataKeys.VIRTUAL_FILE, folder)
                    .add(inventoryNodeKey, rootNode)
                    .build()
            val projectEvent = popup(menu, projectView, ActionPlaces.PROJECT_VIEW_POPUP)
            val projectActions = awaitActions(menu, projectEvent, "New Sarga Module")
            assertTrue(projectActions.any { it.templatePresentation.text == "Inspect Target" })
            assertFalse(projectActions.any { it.templatePresentation.text == "New Sarga Submodule" })

            val files = FileEditorManager.getInstance(project)
            val editor = checkNotNull(files.openTextEditor(OpenFileDescriptor(project, source, 0), true))
            val caret =
                editor.document.text
                    .indexOf("class")
                    .coerceAtLeast(0)
            editor.caretModel.moveToOffset(caret)
            val editorData =
                SimpleDataContext
                    .builder()
                    .add(CommonDataKeys.PROJECT, project)
                    .add(CommonDataKeys.VIRTUAL_FILE, source)
                    .add(CommonDataKeys.EDITOR, editor)
                    .build()
            val editorEvent = popup(menu, editorData, ActionPlaces.EDITOR_POPUP)
            val anchor = checkNotNull(IntellijActionAnchor.capture(editorEvent))
            assertEquals(caret, anchor.source?.range?.start)
            val sourceActions = awaitActions(menu, editorEvent, "Build Owning Target")
            assertFalse(sourceActions.any { it.templatePresentation.text == "New Sarga Module" })
            val build = sourceActions.single { it.templatePresentation.text == "Build Owning Target" }
            val previousStamp = editor.document.modificationStamp
            WriteCommandAction.runWriteCommandAction(
                project,
            ) { editor.document.insertString(0, "// retained editor overlay\n") }
            assertTrue(editor.document.modificationStamp != previousStamp)
            val editedEvent = popup(build, editorData, ActionPlaces.EDITOR_POPUP)
            build.update(editedEvent)
            assertFalse(editedEvent.presentation.isEnabled)
            assertTrue(Files.readString(source.toNioPath()).startsWith("package"))
        } finally {
            FileEditorManager.getInstance(project).closeFile(source)
            ModuleRootModificationUtil.updateModel(module) { model ->
                model.contentEntries.firstOrNull { it.file == folder }?.let(model::removeContentEntry)
            }
            scratch.toFile().deleteRecursively()
        }
    }

    private fun popup(
        action: AnAction,
        data: DataContext,
        place: String,
    ): AnActionEvent =
        AnActionEvent.createEvent(action, data, action.templatePresentation.clone(), place, ActionUiKind.POPUP, null)

    private fun awaitActions(
        menu: SargaContextMenu,
        event: AnActionEvent,
        expected: String,
    ): Array<AnAction> =
        interact {
            withTimeout(20_000) {
                var offered = withContext(Dispatchers.EDT) { menu.getChildren(event) }
                while (offered.none { it.templatePresentation.text == expected }) {
                    delay(30)
                    offered = withContext(Dispatchers.EDT) { menu.getChildren(event) }
                }
                offered
            }
        }
}
