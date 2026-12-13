package aurora.dreamiverse.sarga.ide.adapter.languageserver

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationCreativeClientApi
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationSessionRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import java.util.UUID

/** Pages a single workspace catalogue and binds its continuation to the observed host and revision. */
internal class PresentationProjectPages(
    private val workspaces: SargaWorkspaceService,
    private val creative: PresentationCreativeClientApi,
) {
    private data class Continuation(
        val workspace: WorkspaceRef,
        val session: PresentationSessionRef,
        val revision: String,
        val cursor: String,
        val visited: Set<String>,
        val boardIds: Set<String>,
    )

    private val issued = linkedMapOf<String, Continuation>()

    fun read(query: ProjectViewQuery, checkpoint: () -> Unit): Result<ProjectViewPage<StoryboardView>> {
        if (query.target != null || query.source != null) {
            return workspaceFailure("project.view-filter", "Choose a workspace for the Presentation catalogue.")
        }
        val workspace = when (val current = workspaces.currentPresentation(query.workspace)) {
            is Result.Failure -> return current
            is Result.Success -> current.value.workspace
        }
        val current = query.cursor?.let { continuation(it, workspace) ?: return stale() }
        checkpoint()
        return when (val page = creative.boards(workspace, current?.cursor)) {
            is Result.Failure -> page
            is Result.Success -> {
                checkpoint()
                val fresh = workspaces.currentPresentation(query.workspace)
                if (fresh is Result.Failure) return fresh
                val contents = page.value
                val refs = contents.items.map { it.presentationBoard ?: return stale() }
                val session = refs.firstOrNull()?.session
                val boardIds = refs.map { it.boardId }.toSet()
                if (refs.any { it.session != session || it.session.workspace != workspace ||
                        it.catalogueRevision != contents.revision } ||
                    boardIds.size != refs.size ||
                    current != null && boardIds.any { it in current.boardIds } ||
                    current != null && (session != current.session || current.revision != contents.revision)) return stale()
                val next = contents.next?.let {
                    val seen = current?.visited.orEmpty()
                    if (session == null || it in seen) return stale()
                    remember(
                        Continuation(workspace, session, contents.revision, it, seen + it, current?.boardIds.orEmpty() + boardIds),
                    )
                }
                Result.success(ProjectViewPage(contents.items, next, contents.revision, emptyList()))
            }
        }
    }

    @Synchronized
    private fun continuation(token: String, workspace: WorkspaceRef): Continuation? =
        issued[token]?.takeIf { it.workspace == workspace }

    @Synchronized
    private fun remember(continuation: Continuation): String = UUID.randomUUID().toString().also { key ->
        issued[key] = continuation
        if (issued.size > 512) issued.remove(issued.keys.first())
    }

    private fun stale() =
        workspaceFailure("project.view-cursor", "Refresh the storyboard catalogue in its current Presentation session.")
}
