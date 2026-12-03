package aurora.dreamiverse.sarga.ide.service.authoring.analysis

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Range
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceSpan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Uri
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef

internal class DocumentSnapshots {
    private val current = mutableMapOf<Pair<WorkspaceRef, Uri>, SourceSnapshot>()
    private val bindings = mutableMapOf<WorkspaceRef, Pair<Long, SourceDialect>>()

    @Synchronized
    fun replace(source: SourceSnapshot): Result<Unit> {
        val scope = scope(source.target.workspace)
        val revision = source.target.workspace.revision
        val dialect = source.target.dialect
        val latest = bindings[scope]
        val staleContext = latest != null && (revision < latest.first || revision == latest.first && dialect != latest.second)
        if (source.version < 0 || !source.uri.isAbsolute || staleContext) {
            return stale()
        }
        val key = scope to source.uri
        val previous = current[key]
        if (previous != null && (source.version < previous.version ||
                source.version == previous.version && source.text != previous.text)) {
            return stale()
        }
        bindings[scope] = revision to dialect
        current[key] = source
        return Result.success(Unit)
    }

    @Synchronized
    fun accepts(source: SourceSnapshot): Boolean =
        read(source.target.workspace, source.uri) == source

    @Synchronized
    fun read(workspace: WorkspaceRef, uri: Uri): SourceSnapshot? {
        val scope = scope(workspace)
        return current[scope to uri]?.takeIf { bindings[scope]?.first == workspace.revision && it.target.workspace == workspace }
    }

    @Synchronized
    fun relatedTo(source: SourceSnapshot): List<SourceSnapshot> =
        current.values
            .filter { snapshot ->
                snapshot.uri != source.uri &&
                    snapshot.target.workspace == source.target.workspace &&
                    snapshot.target.graphFingerprint == source.target.graphFingerprint &&
                    snapshot.target.sdk == source.target.sdk &&
                    snapshot.target.dialect == source.target.dialect
            }.sortedBy { it.uri.toASCIIString() }

    @Synchronized
    fun remove(source: SourceSnapshot) {
        val workspace = scope(source.target.workspace)
        val key = workspace to source.uri
        if (current.remove(key, source) && current.keys.none { it.first == workspace }) {
            bindings.remove(workspace)
        }
    }

    @Synchronized
    fun matches(workspace: WorkspaceRef, span: SourceSpan): Boolean {
        val tracked = current[scope(workspace) to span.uri] ?: return true
        return tracked == read(workspace, span.uri) && tracked.version == span.revision &&
            tracked.text.containsRange(span.range)
    }

    private fun scope(workspace: WorkspaceRef): WorkspaceRef = workspace.copy(revision = 0)
}

internal fun String.containsOffset(offset: Int): Boolean =
    offset in 0..length && (offset == 0 || offset == length ||
        !(this[offset - 1].isHighSurrogate() && this[offset].isLowSurrogate()))

internal fun String.containsRange(range: Range): Boolean = containsOffset(range.start) && containsOffset(range.end)

internal fun analysisFailure(code: String, message: String): Result.Failure =
    Result.Failure(listOf(Diagnostic(code, "error", message, null, null, null)))

internal fun stale(): Result.Failure =
    analysisFailure("analysis.stale", "The document or project changed. Request language results for its current revision.")
