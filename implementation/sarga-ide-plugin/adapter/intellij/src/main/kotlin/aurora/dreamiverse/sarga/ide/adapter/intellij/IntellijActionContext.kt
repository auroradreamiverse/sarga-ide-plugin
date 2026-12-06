package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildAction
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Range
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceSpan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import com.intellij.openapi.actionSystem.ActionPlaces
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.Document
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.vfs.VirtualFile
import java.net.URI

internal data class IntellijActionContext(
    val scope: IntellijActionScope,
    val actions: List<IntellijContextualAction>,
)

internal data class IntellijActionScope(
    val workspace: WorkspaceRef?,
    val resource: URI?,
    val source: SourceSpan?,
    val module: String?,
    val preferredTarget: TargetRef?,
)

internal data class IntellijContextualAction(
    val id: String,
    val label: String,
    val candidates: List<IntellijActionCandidate>,
    val diagnostic: Diagnostic?,
)

internal data class IntellijActionCandidate(
    val label: String,
    val target: TargetRef?,
    val buildAction: BuildAction?,
    val role: String?,
    val requiresGradlePreparation: Boolean,
    val diagnostic: Diagnostic?,
)

internal data class IntellijActionAnchor(
    val file: VirtualFile?,
    val node: IntellijInventoryNode?,
    val workspace: WorkspaceRef?,
    val source: IntellijActionSource? = null,
) {
    fun stillCurrent(): Boolean =
        file?.isValid != false && (source == null || source.document.modificationStamp == source.stamp)

    suspend fun request(requests: IntellijRequests): Map<String, Any>? {
        val subject =
            if (node != null) {
                node.actionSubject()
            } else {
                file?.localPathOrNull()?.toUri()?.let { uri ->
                    if (source == null) {
                        mapOf("resource" to uri)
                    } else {
                        mapOf("source" to requests.actionSource(file, source))
                    }
                }
            } ?: return null
        return buildMap {
            put("subject", subject)
            workspace?.let { put("workspace", it) }
        }
    }

    companion object {
        fun capture(event: AnActionEvent): IntellijActionAnchor? {
            val project = event.project ?: return null
            val node = event.getData(inventoryNodeKey)
            val file = event.getData(CommonDataKeys.VIRTUAL_FILE)
            if (node != null) return IntellijActionAnchor(file, node, node.project.workspace)
            if (file?.localPathOrNull() == null) return null
            val workspace =
                project
                    .service<IntellijAdapter>()
                    .projectFor(file)
                    ?.project
                    ?.workspace
            val editor =
                event.getData(CommonDataKeys.EDITOR)?.takeIf {
                    event.place == ActionPlaces.EDITOR_POPUP && file.fileType == SargaFileType &&
                        FileDocumentManager.getInstance().getFile(it.document) == file
                }
            val source =
                editor?.let {
                    val selection = it.selectionModel
                    val caret = it.caretModel.offset
                    val range =
                        if (selection.hasSelection()) {
                            Range(
                                selection.selectionStart,
                                selection.selectionEnd,
                            )
                        } else {
                            Range(caret, caret)
                        }
                    IntellijActionSource(it.document, it.document.modificationStamp, range)
                }
            return IntellijActionAnchor(file, null, workspace, source)
        }
    }
}

internal data class IntellijActionSource(
    val document: Document,
    val stamp: Long,
    val range: Range,
)

private fun IntellijInventoryNode.actionSubject(): Map<String, Any>? =
    when (val choice = entry?.selection) {
        is IntellijInventorySelection.Storyboard -> {
            mapOf("evidence" to mapOf("storyboard" to mapOf("board" to choice.board)))
        }

        is IntellijInventorySelection.Asset -> {
            mapOf("evidence" to mapOf("asset" to choice.ref))
        }

        is IntellijInventorySelection.Result -> {
            mapOf("evidence" to mapOf("result" to choice.ref))
        }

        is IntellijInventorySelection.Run -> {
            mapOf("workflow" to mapOf("run" to choice.run))
        }

        is IntellijInventorySelection.Test -> {
            mapOf("workflow" to mapOf("test" to choice))
        }

        is IntellijInventorySelection.Pipeline -> {
            val ref = target
            val pipeline = choice.registration.ref
            if (ref == null || pipeline == null) {
                null
            } else {
                val request = PipelineRequest(ref, pipeline, null, emptyList(), null, null, choice.registration)
                mapOf("workflow" to mapOf("pipeline" to mapOf("request" to request)))
            }
        }

        null -> {
            when {
                target != null -> mapOf("target" to target)
                module != null -> project.declaredModules[module]?.let { mapOf("resource" to it) }
                else -> mapOf("resource" to project.workspace.root)
            }
        }
    }
