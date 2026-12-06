package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Range
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardActionQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import com.intellij.openapi.actionSystem.ActionPlaces
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.Document
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.vfs.VirtualFile

internal data class IntellijActionAnchor(
    val file: VirtualFile?,
    val node: IntellijInventoryNode?,
    val workspace: WorkspaceRef?,
    val source: IntellijActionSource? = null,
) {
    fun stillCurrent(): Boolean =
        file?.isValid != false && (source == null || source.document.modificationStamp == source.stamp)

    suspend fun request(requests: IntellijRequests): IntellijActionSelection? {
        val subject =
            if (node != null) {
                node.actionSubject()
            } else {
                file?.localPathOrNull()?.toUri()?.let { uri ->
                    if (source == null) {
                        IntellijActionSubject(resource = uri)
                    } else {
                        IntellijActionSubject(source = requests.actionSource(file, source))
                    }
                }
            } ?: return null
        return IntellijActionSelection(subject, workspace)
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

private fun IntellijInventoryNode.actionSubject(): IntellijActionSubject? =
    when (val choice = entry?.selection) {
        is IntellijInventorySelection.Storyboard -> {
            IntellijActionSubject(
                evidence = IntellijEvidenceSelection(storyboard = StoryboardActionQuery(choice.board)),
            )
        }

        is IntellijInventorySelection.Asset -> {
            IntellijActionSubject(evidence = IntellijEvidenceSelection(asset = choice.ref))
        }

        is IntellijInventorySelection.Result -> {
            IntellijActionSubject(evidence = IntellijEvidenceSelection(result = choice.ref))
        }

        is IntellijInventorySelection.Run -> {
            IntellijActionSubject(workflow = IntellijWorkflowSelection(run = choice.run))
        }

        is IntellijInventorySelection.Test -> {
            val test = IntellijContextTestSelection(choice.test, suite = choice.suite)
            IntellijActionSubject(workflow = IntellijWorkflowSelection(test = test))
        }

        is IntellijInventorySelection.Pipeline -> {
            val ref = target
            val pipeline = choice.registration.ref
            if (ref == null || pipeline == null) {
                null
            } else {
                val request = PipelineRequest(ref, pipeline, null, emptyList(), null, null, choice.registration)
                IntellijActionSubject(
                    workflow = IntellijWorkflowSelection(pipeline = IntellijPipelineSelection(request)),
                )
            }
        }

        null -> {
            when {
                target != null -> IntellijActionSubject(target = target)
                module != null -> project.declaredModules[module]?.let { IntellijActionSubject(resource = it) }
                else -> IntellijActionSubject(resource = project.workspace.root)
            }
        }
    }
