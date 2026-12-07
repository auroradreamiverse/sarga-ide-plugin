package aurora.dreamiverse.sarga.ide.adapter.languageserver

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.AuthoringClientApi
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetModel
import org.eclipse.lsp4j.SymbolInformation
import org.eclipse.lsp4j.SymbolKind
import org.eclipse.lsp4j.WorkspaceSymbol
import org.eclipse.lsp4j.jsonrpc.CancelChecker
import org.eclipse.lsp4j.jsonrpc.CompletableFutures
import org.eclipse.lsp4j.jsonrpc.messages.Either
import org.eclipse.lsp4j.jsonrpc.messages.ResponseErrorCode
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.util.HexFormat
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executor

internal typealias WorkspaceSymbols = Either<List<SymbolInformation>, List<WorkspaceSymbol>>

/** Projects SDK workspace symbol results across the current target selections. */
internal class LspWorkspaceSymbols(
    private val authoring: AuthoringClientApi,
    private val workspaces: SargaWorkspaceService,
    private val mapping: LspSourceMapping,
    private val executor: Executor,
) {
    fun search(
        query: String,
        openSources: () -> List<SourceSnapshot>,
    ): CompletableFuture<WorkspaceSymbols> =
        CompletableFutures.computeAsync(executor) { cancelled ->
            val targets = workspaces.navigationTargets()
            cancelled.checkCanceled()
            val opened = openSources().groupBy(SourceSnapshot::target)
            val hits =
                targets.flatMap { target ->
                    cancelled.checkCanceled()
                    val anchor = opened[target.ref]?.firstOrNull()
                    val sourceQuery =
                        if (anchor == null) {
                            savedQuery(target, query, cancelled)
                        } else {
                            SourceQuery(anchor, "workspaceSymbols", null, null, query, null)
                        }
                    sourceQuery?.let { searchTarget(it, cancelled) }.orEmpty()
                }
            cancelled.checkCanceled()
            if (targets.map(TargetModel::ref) != workspaces.navigationTargets().map(TargetModel::ref)) {
                throw protocolError(
                    ResponseErrorCode.ContentModified,
                    "The project changed during the workspace symbol search.",
                )
            }
            Either.forLeft(hits.distinctBy { Triple(it.name, it.kind, it.location) })
        }

    private fun searchTarget(
        query: SourceQuery,
        cancelled: CancelChecker,
    ): List<SymbolInformation> =
        buildList {
            val root = query.source.target.workspace.root
            val visited = mutableSetOf<String>()
            var next: String? = null
            var revision: String? = null
            do {
                cancelled.checkCanceled()
                val page = authoring.navigate(query.copy(cursor = next)).value() ?: break
                if (revision != null && revision != page.revision) {
                    throw protocolError(
                        ResponseErrorCode.ContentModified,
                        "The workspace symbol results changed during the search.",
                    )
                }
                revision = page.revision
                val matches =
                    page.items.mapNotNull { match ->
                        val location = mapping.location(match.source, root)
                        location?.let {
                            SymbolInformation().apply {
                                name = match.label
                                kind = sdkSymbolKind(match.kind)
                                this.location = location
                            }
                        }
                    }
                addAll(matches)
                next = page.next
                if (next != null && !visited.add(next)) {
                    throw protocolError(ResponseErrorCode.ContentModified, "Restart the workspace symbol search.")
                }
            } while (next != null)
        }

    private fun savedQuery(
        target: TargetModel,
        query: String,
        cancelled: CancelChecker,
    ): SourceQuery? {
        val root = workspacePath(target.ref.workspace.root) ?: return null
        return target.sources.firstNotNullOfOrNull { uri ->
            val sourceRoot = workspacePath(uri)
            if (sourceRoot != null && Files.isDirectory(sourceRoot) && WorkspaceDiscovery.contained(root, sourceRoot)) {
                savedSource(sourceRoot, target, cancelled)?.let { anchor -> readSavedQuery(anchor, target, query) }
            } else {
                null
            }
        }
    }

    private fun readSavedQuery(
        anchor: Path,
        target: TargetModel,
        query: String,
    ): SourceQuery? {
        val bytes = runCatching { Files.readAllBytes(anchor) }.getOrNull() ?: return null
        val digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))
        val source = SourceSnapshot(target.ref, anchor.toUri(), 0, bytes.toString(Charsets.UTF_8))
        return SourceQuery(source, "workspaceSymbols", null, null, query, null, savedSourceDigest = digest)
    }

    private fun savedSource(
        root: Path,
        target: TargetModel,
        cancelled: CancelChecker,
    ): Path? {
        var anchor: Path? = null
        try {
            Files.walkFileTree(
                root,
                object : SimpleFileVisitor<Path>() {
                    override fun preVisitDirectory(
                        dir: Path,
                        attrs: BasicFileAttributes,
                    ): FileVisitResult {
                        cancelled.checkCanceled()
                        return if (WorkspaceDiscovery.contained(
                                root,
                                dir,
                            )
                        ) {
                            FileVisitResult.CONTINUE
                        } else {
                            FileVisitResult.SKIP_SUBTREE
                        }
                    }

                    override fun visitFile(
                        file: Path,
                        attrs: BasicFileAttributes,
                    ): FileVisitResult {
                        cancelled.checkCanceled()
                        if (attrs.isRegularFile && file.fileName.toString().endsWith(".sarga") &&
                            workspaces.targetsFor(file.toUri()).any { it.ref == target.ref }
                        ) {
                            anchor = file
                            return FileVisitResult.TERMINATE
                        }
                        return FileVisitResult.CONTINUE
                    }

                    override fun visitFileFailed(
                        file: Path,
                        exc: IOException,
                    ): FileVisitResult = FileVisitResult.CONTINUE
                },
            )
        } catch (_: IOException) {
            return null
        }
        return anchor
    }
}

internal fun sdkSymbolKind(kind: String): SymbolKind =
    when (kind) {
        "type" -> SymbolKind.Class
        "callable" -> SymbolKind.Function
        else -> SymbolKind.entries.firstOrNull { it.name.equals(kind, ignoreCase = true) } ?: SymbolKind.Object
    }
