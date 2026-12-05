package aurora.dreamiverse.sarga.ide.adapter.languageserver

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Page
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceSpan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import java.util.UUID

/** Pages an editor project through the selected workspace's declared targets. */
internal class ProjectViewPages(
    private val workspaces: SargaWorkspaceService,
    private val sources: SourceLineageReader,
) {
    private val continuations = ProjectViewContinuations()

    fun <T> read(
        query: ProjectViewQuery,
        kind: ProjectViewKind,
        checkpoint: () -> Unit,
        readTarget: (TargetRef, String?) -> Result<Page<T>>,
    ): Result<ProjectViewPage<T>> =
        when (val resolved = resolve(query, kind)) {
            is Result.Failure -> {
                resolved
            }

            is Result.Success -> {
                val selection = resolved.value
                val cursor = query.cursor
                val start = if (cursor == null) ProjectViewPosition() else continuations.position(cursor, selection)
                if (start == null) cursorRejected() else collect(selection, cursor, start, checkpoint, readTarget)
            }
        }

    private fun resolve(
        query: ProjectViewQuery,
        kind: ProjectViewKind,
    ): Result<ProjectViewSelection> {
        val current = workspaces.current(query.workspace)
        if (current is Result.Failure) return current
        val targets =
            (current as Result.Success)
                .value.targets
                .map { it.ref }
                .sortedWith(compareBy(TargetRef::module, TargetRef::target))
        val filter = query.target
        return if (filter != null && filter !in targets) {
            workspaceFailure("workspace.target", "Select an exact target from this project revision.")
        } else {
            when (val source = sourceFingerprint(query, kind)) {
                is Result.Failure -> {
                    source
                }

                is Result.Success -> {
                    Result.success(
                        ProjectViewSelection(
                            kind,
                            query.copy(cursor = null),
                            source.value,
                            targets,
                            filter?.let(::listOf) ?: targets,
                        ),
                    )
                }
            }
        }
    }

    private fun sourceFingerprint(
        query: ProjectViewQuery,
        kind: ProjectViewKind,
    ): Result<String?> {
        val source = query.source
        return when {
            source == null -> {
                Result.success(null)
            }

            kind != ProjectViewKind.RESULTS -> {
                workspaceFailure(
                    "project.view-filter",
                    "Select a source only for project Results.",
                )
            }

            else -> {
                sources.sourceFingerprint(query.workspace, source)
            }
        }
    }

    private fun <T> collect(
        selection: ProjectViewSelection,
        cursor: String?,
        start: ProjectViewPosition,
        checkpoint: () -> Unit,
        readTarget: (TargetRef, String?) -> Result<Page<T>>,
    ): Result<ProjectViewPage<T>> {
        val diagnostics = mutableListOf<ProjectViewDiagnostic>()
        var items = emptyList<T>()
        var position = start
        var reads = 0
        while (position.targetIndex < selection.targets.size && items.isEmpty() && reads < MAX_TARGET_READS) {
            val target = selection.targets[position.targetIndex]
            reads++
            checkpoint()
            val found = workspaces.requireTarget(target)
            val read = if (found is Result.Failure) found else readTarget(target, position.providerCursor)
            checkpoint()
            when (val next = position.advance(read)) {
                is Result.Failure -> return next
                is Result.Success -> position = next.value
            }
            when (read) {
                is Result.Failure -> diagnostics.add(ProjectViewDiagnostic(target, read.diagnostics))
                is Result.Success -> items = read.value.items
            }
        }
        val current = resolve(selection.query, selection.kind)
        checkpoint()
        return when {
            current is Result.Failure -> {
                current
            }

            current != Result.Success(selection) -> {
                cursorRejected()
            }

            else -> {
                continuations.publish(
                    cursor,
                    selection,
                    position.takeIf { it.targetIndex < selection.targets.size },
                ) { next, revision -> ProjectViewPage(items, next, revision, diagnostics) }
            }
        }
    }

    private companion object {
        const val MAX_TARGET_READS = 24
    }
}

internal data class ProjectViewQuery(
    val workspace: WorkspaceRef,
    val target: TargetRef? = null,
    val cursor: String? = null,
    val source: SourceSpan? = null,
)

internal enum class ProjectViewKind {
    STORYBOARDS,
    RESULTS,
}

internal data class ProjectViewPage<T>(
    val items: List<T>,
    val next: String?,
    val revision: String,
    val targetDiagnostics: List<ProjectViewDiagnostic>,
)

internal data class ProjectViewDiagnostic(
    val target: TargetRef,
    val diagnostics: List<Diagnostic>,
)

internal data class ProjectViewSelection(
    val kind: ProjectViewKind,
    val query: ProjectViewQuery,
    val sourceFingerprint: String?,
    val projectTargets: List<TargetRef>,
    val targets: List<TargetRef>,
)

internal data class ProjectViewPosition(
    val targetIndex: Int = 0,
    val providerCursor: String? = null,
    val providerRevision: String? = null,
    val issued: Set<String> = emptySet(),
) {
    fun advance(read: Result<Page<*>>): Result<ProjectViewPosition> =
        when (read) {
            is Result.Failure -> {
                if (providerCursor != null && read.diagnostics.any { it.code in expiredProviderSelection }) {
                    read
                } else {
                    Result.success(nextTarget())
                }
            }

            is Result.Success -> {
                val page = read.value
                val next = page.next
                when {
                    providerRevision != null && providerRevision != page.revision -> {
                        cursorRejected()
                    }

                    next == null -> {
                        Result.success(nextTarget())
                    }

                    next.isBlank() || next in issued -> {
                        cursorRejected()
                    }

                    else -> {
                        Result.success(
                            copy(
                                providerCursor = next,
                                providerRevision = page.revision,
                                issued =
                                    issued + next,
                            ),
                        )
                    }
                }
            }
        }

    private fun nextTarget(): ProjectViewPosition = ProjectViewPosition(targetIndex + 1)

    private companion object {
        val expiredProviderSelection =
            setOf(
                "CURSOR_EXPIRED",
                "STORYBOARD_ENTRY_NOT_FOUND",
                "sdk.ide-stale",
                "storyboard.cursor",
                "artefact.cursor",
                "artefact.source-cursor",
            )
    }
}

/** Holds bounded, session-local cursors. The same token can advance only once. */
internal class ProjectViewContinuations {
    private val issued = linkedMapOf<String, ProjectViewContinuation>()

    @Synchronized
    fun position(
        token: String,
        selection: ProjectViewSelection,
    ): ProjectViewPosition? = issued[token]?.takeIf { it.selection == selection }?.position

    @Synchronized
    fun <T> publish(
        token: String?,
        selection: ProjectViewSelection,
        next: ProjectViewPosition?,
        result: (String?, String) -> T,
    ): Result<T> {
        val previous = token?.let(issued::get)
        if (token != null && (previous == null || previous.selection != selection)) return cursorRejected()
        val revision = previous?.revision ?: UUID.randomUUID().toString()
        if (token != null) issued.remove(token)
        val nextToken =
            next?.let {
                UUID.randomUUID().toString().also { id ->
                    issued[id] = ProjectViewContinuation(selection, it, revision)
                    if (issued.size > MAX_CONTINUATIONS) issued.remove(issued.keys.first())
                }
            }
        return Result.success(result(nextToken, revision))
    }

    private companion object {
        const val MAX_CONTINUATIONS = 128
    }
}

internal data class ProjectViewContinuation(
    val selection: ProjectViewSelection,
    val position: ProjectViewPosition,
    val revision: String,
)

private fun cursorRejected() =
    workspaceFailure(
        "project.view-cursor",
        "Refresh the project view. The continuation is expired or has already been used.",
    )
