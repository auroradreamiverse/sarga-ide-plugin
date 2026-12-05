package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.editor.ex.EditorEx
import com.intellij.openapi.editor.highlighter.EditorHighlighterFactory
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap

@Service(Service.Level.PROJECT)
internal class IntellijAdapter(private val project: Project) {
    private val projects = ConcurrentHashMap<Path, ProjectChange>()

    fun projectFor(file: VirtualFile): ProjectChange? {
        val path = file.localPathOrNull() ?: return null
        val normalized = path.toAbsolutePath().normalize()
        return projects.entries
            .filter { normalized.startsWith(it.key) }
            .maxByOrNull { it.key.nameCount }
            ?.value
    }

    fun dialect(file: VirtualFile): SourceDialect? = projectFor(file)?.project?.dialect

    fun projectChanged(change: ProjectChange) {
        val path = runCatching { Path.of(change.root).toAbsolutePath().normalize() }.getOrNull() ?: return
        ApplicationManager.getApplication().invokeLater {
            if (project.isDisposed) return@invokeLater
            val previous = projects.put(path, change)
            if (previous?.project?.dialect != change.project?.dialect) refreshHighlighting(path)
        }
    }

    private fun refreshHighlighting(root: Path) {
        for (editor in EditorFactory.getInstance().allEditors.filterIsInstance<EditorEx>()) {
            if (editor.project != project) continue
            val file = FileDocumentManager.getInstance().getFile(editor.document) ?: continue
            if (file.fileType != SargaFileType) continue
            val path = file.localPathOrNull() ?: continue
            if (path.toAbsolutePath().normalize().startsWith(root)) {
                editor.highlighter = EditorHighlighterFactory.getInstance()
                    .createEditorHighlighter(file, editor.colorsScheme, project)
            }
        }
    }
}

internal fun VirtualFile.localPathOrNull(): Path? {
    if (!isInLocalFileSystem) return null
    return try {
        toNioPath()
    } catch (_: UnsupportedOperationException) {
        null
    }
}
