package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationBoardRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationPlaybackRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationPlaybackSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationViewRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.requirePresentationViewUri
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/** Opens a view issued by the selected Presentation session and releases its live playback. */
internal class IntellijPresentationView(private val project: Project) {
    private val requests get() = project.service<IntellijRequests>()
    private val views get() = project.service<IntellijEvidenceViews>()

    suspend fun open(
        title: String,
        workspace: WorkspaceRef,
        lease: PresentationViewRef,
        editor: Boolean = false,
    ) {
        validatePresentationLease(workspace, lease)
        views.presentation(title, lease.viewUri, editor) {
            lease.playback?.let { active ->
                requests.launchOperation { runCatching { close(active.ref) } }
            }
        }
    }

    suspend fun replace(
        player: IntellijStoryboardWorkspace,
        selection: IntellijStoryboardWorkspace.Selection,
        title: String,
        board: PresentationBoardRef,
        lease: PresentationViewRef,
    ) {
        var attached = false
        try {
            validatePresentationLease(board.session.workspace, lease)
            require(lease.board == board) { "Presentation returned a playback view for a different storyboard." }
            attached = withContext(Dispatchers.EDT + NonCancellable) {
                player.replace(selection) {
                    val separator = if (lease.viewUri.rawQuery == null) "?" else "&"
                    val uri = java.net.URI.create(lease.viewUri.toASCIIString() + separator + "layout=standalone&surface=immersive")
                    views.presentationComponent(title, uri) { release(lease) }
                }
            }
        } finally {
            if (!attached) release(lease)
        }
    }

    private fun release(lease: PresentationViewRef) {
        lease.playback?.let { active -> requests.launchOperation { runCatching { close(active.ref) } } }
    }

    private suspend fun close(ref: PresentationPlaybackRef) {
        repeat(2) {
            val current = requests.query<PresentationPlaybackSnapshot>(
                IntellijPresentationPlayback(ref, "snapshot"), SargaWorkflowServer::presentationPlayback,
            )
            try {
                requests.query<PresentationPlaybackSnapshot>(
                    IntellijPresentationPlayback(ref, "close", current.stateRevision), SargaWorkflowServer::presentationPlayback,
                )
                return
            } catch (failure: Exception) {
                if (failure.message?.contains("PLAYBACK_STATE_STALE") != true) throw failure
            }
        }
    }
}

internal fun validatePresentationLease(
    workspace: WorkspaceRef,
    lease: PresentationViewRef,
) {
    require(
        lease.board.session.workspace == workspace,
    ) { "The Presentation view belongs to another workspace revision." }
    requirePresentationViewUri(lease.viewUri)
    require(lease.playback?.ref?.board?.let { it == lease.board } != false) {
        "The playback lease belongs to another board."
    }
}

private data class IntellijPresentationPlayback(
    val ref: PresentationPlaybackRef,
    val kind: String,
    val expectedStateRevision: String? = null,
)
