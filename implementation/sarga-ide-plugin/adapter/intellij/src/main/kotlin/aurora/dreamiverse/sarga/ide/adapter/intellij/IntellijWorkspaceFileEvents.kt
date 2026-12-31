package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceWatchedInputs
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.newvfs.BulkFileListener
import com.intellij.openapi.vfs.newvfs.events.VFileCopyEvent
import com.intellij.openapi.vfs.newvfs.events.VFileCreateEvent
import com.intellij.openapi.vfs.newvfs.events.VFileDeleteEvent
import com.intellij.openapi.vfs.newvfs.events.VFileEvent
import com.intellij.openapi.vfs.newvfs.events.VFileMoveEvent
import com.intellij.openapi.vfs.newvfs.events.VFilePropertyChangeEvent
import com.intellij.platform.lsp.api.LspClient
import org.eclipse.lsp4j.DidChangeWatchedFilesParams
import org.eclipse.lsp4j.FileChangeType
import org.eclipse.lsp4j.FileEvent
import java.nio.file.Path

/** Uses the native VFS only when the running LSP session has no dynamic watcher support. */
internal class IntellijWorkspaceFileEvents(
    private val current: () -> LspClient?,
    private val roots: () -> Set<Path>,
) : BulkFileListener {
    override fun after(events: List<VFileEvent>) {
        val client = current() ?: return
        if ((client.descriptor as? SargaLspClientDescriptor)?.usesDynamicWatcher != false) return
        val folders = roots()
        val changed =
            events
                .filter { it.fileSystem is LocalFileSystem }
                .flatMap { event ->
                    event.addresses().mapNotNull { (address, type) ->
                        val path = Path.of(address).normalize()
                        if (folders.none(path::startsWith) || !WorkspaceWatchedInputs.accepts(path)) {
                            null
                        } else {
                            FileEvent(path.toUri().toString(), type)
                        }
                    }
                }.distinct()
        if (changed.isNotEmpty()) {
            client.sendNotification { it.workspaceService.didChangeWatchedFiles(DidChangeWatchedFilesParams(changed)) }
        }
    }

    private fun VFileEvent.addresses(): List<Pair<String, FileChangeType>> =
        when (this) {
            is VFileMoveEvent -> {
                moved(oldPath, newPath)
            }

            is VFilePropertyChangeEvent -> {
                if (propertyName == VirtualFile.PROP_NAME) {
                    moved(oldPath, newPath)
                } else {
                    emptyList()
                }
            }

            is VFileCreateEvent, is VFileCopyEvent -> {
                listOf(path to FileChangeType.Created)
            }

            is VFileDeleteEvent -> {
                listOf(path to FileChangeType.Deleted)
            }

            else -> {
                listOf(path to FileChangeType.Changed)
            }
        }

    private fun moved(
        from: String,
        to: String,
    ) = listOf(from to FileChangeType.Deleted, to to FileChangeType.Created)
}
