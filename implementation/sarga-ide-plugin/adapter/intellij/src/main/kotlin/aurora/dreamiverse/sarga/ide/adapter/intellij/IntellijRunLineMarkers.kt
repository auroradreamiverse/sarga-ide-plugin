package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Range
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import com.intellij.codeInsight.daemon.DaemonCodeAnalyzer
import com.intellij.codeInsight.daemon.LineMarkerInfo
import com.intellij.codeInsight.daemon.LineMarkerProvider
import com.intellij.icons.AllIcons
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.readAction
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.Document
import com.intellij.openapi.editor.markup.GutterIconRenderer
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.TextRange
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.eclipse.lsp4j.DocumentSymbol
import org.eclipse.lsp4j.DocumentSymbolParams
import org.eclipse.lsp4j.Position
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

internal class IntellijRunLineMarkers :
    LineMarkerProvider,
    DumbAware {
    override fun getLineMarkerInfo(element: PsiElement): LineMarkerInfo<*>? = null

    override fun collectSlowLineMarkers(
        elements: List<PsiElement>,
        result: MutableCollection<in LineMarkerInfo<*>>,
    ) {
        val source = elements.firstOrNull()?.containingFile as? SargaPsiFile ?: return
        val file = source.virtualFile ?: return
        val document = FileDocumentManager.getInstance().getCachedDocument(file) ?: return
        val project = source.project
        val stamp = document.modificationStamp
        val choices = project.service<IntellijEntryGutter>().entries(file, document)
        val lines =
            choices.groupBy {
                document.getLineNumber(
                    it.entry.source
                        ?.range
                        ?.start ?: 0,
                )
            }
        for (offered in lines.values) {
            val offset = checkNotNull(offered.first().entry.source).range.start
            val leaf = source.findElementAt(offset) ?: continue
            val label = if (offered.any { it.debug }) "Run or Debug Sarga Entry" else "Run Sarga Entry"
            val marker =
                LineMarkerInfo(
                    leaf,
                    TextRange(offset, offset + 1),
                    AllIcons.Actions.Execute,
                    { label },
                    { _, _ ->
                        val requests = project.service<IntellijRequests>()
                        requests.action {
                            check(
                                document.modificationStamp == stamp,
                            ) { "Select the current Sarga entry in the editor." }
                            val choice =
                                offered.singleOrNull() ?: requests.choose(label, offered, IntellijGutterEntry::label)
                            if (choice !=
                                null
                            ) {
                                project.service<IntellijNativeEntries>().start(choice.entry, choice.debug)
                            }
                        }
                    },
                    GutterIconRenderer.Alignment.CENTER,
                    { label },
                )
            result.add(marker)
        }
    }
}

/** Daemon and RunManager lookups use cached answers from the live IntelliJ LSP connection. */
@Service(Service.Level.PROJECT)
internal class IntellijEntryGutter(
    private val project: Project,
    private val scope: CoroutineScope,
) {
    private val cache = ConcurrentHashMap<VirtualFile, CachedEntries>()
    private val requests get() = project.service<IntellijRequests>()

    fun entries(
        file: VirtualFile,
        document: Document,
    ): List<IntellijGutterEntry> {
        val snapshot = project.service<IntellijAdapter>().projectFor(file)?.project ?: return emptyList()
        val stamp = document.modificationStamp
        val now = System.nanoTime()
        val cached = cache[file]
        if (cached != null && cached.stamp == stamp && cached.workspace == snapshot.workspace &&
            (cached.completeAt == null || now - cached.completeAt < TimeUnit.SECONDS.toNanos(10))
        ) {
            return cached.entries
        }
        val pending = CachedEntries(stamp, snapshot.workspace, null, emptyList())
        val accepted =
            if (cached ==
                null
            ) {
                cache.putIfAbsent(file, pending) == null
            } else {
                cache.replace(file, cached, pending)
            }
        if (accepted) scope.launch { discover(file, document, snapshot, pending) }
        return emptyList()
    }

    private suspend fun discover(
        file: VirtualFile,
        document: Document,
        snapshot: ProjectSnapshot,
        pending: CachedEntries,
    ) {
        val offered =
            try {
                read(file, document, snapshot, pending.stamp)
            } catch (cancelled: CancellationException) {
                cache.remove(file, pending)
                throw cancelled
            } catch (_: Exception) {
                emptyList()
            }
        if (!file.isValid || document.modificationStamp != pending.stamp) {
            cache.remove(file, pending)
            return
        }
        if (cache.replace(file, pending, pending.copy(completeAt = System.nanoTime(), entries = offered)) &&
            offered.isNotEmpty()
        ) {
            withContext(Dispatchers.EDT) {
                if (!project.isDisposed && file.isValid) {
                    PsiManager
                        .getInstance(
                            project,
                        ).findFile(file)
                        ?.let(DaemonCodeAnalyzer.getInstance(project)::restart)
                }
            }
        }
    }

    private suspend fun read(
        file: VirtualFile,
        document: Document,
        snapshot: ProjectSnapshot,
        stamp: Long,
    ): List<IntellijGutterEntry> {
        val text = readAction { document.text }
        if (text.isEmpty() || document.modificationStamp != stamp) return emptyList()
        val full = Range(0, text.length)
        val selection = requests.actionSource(file, IntellijActionSource(document, stamp, full))
        val result = resolve(selection, snapshot.workspace, text)
        if (snapshot.targets.none { it.gameTarget != null } ||
            result.any { it.entry.family == IntellijEntryFamily.GAME }
        ) {
            return result
        }

        val client = requests.client()
        val id = client.getDocumentIdentifier(file)
        val symbols = client.sendRequest { it.textDocumentService.documentSymbol(DocumentSymbolParams(id)) }.orEmpty()
        val regions =
            readAction {
                symbols
                    .flatMap { symbol ->
                        if (symbol.isRight) {
                            symbol.right.sourceRegions()
                        } else {
                            listOfNotNull(
                                symbol.left.location
                                    .takeIf { it.uri == id.uri }
                                    ?.range,
                            )
                        }
                    }.mapNotNull { range ->
                        val start = document.offset(range.start)
                        val end = document.offset(range.end)
                        if (start != null && end != null && start < end &&
                            end <= text.length
                        ) {
                            Range(start, end)
                        } else {
                            null
                        }
                    }.distinct()
            }
        val native = mutableListOf<IntellijGutterEntry>()
        for (region in regions) {
            if (document.modificationStamp != stamp) return emptyList()
            native +=
                resolve(selection.copy(range = region), snapshot.workspace, text)
                    .filter { it.entry.family == IntellijEntryFamily.GAME }
        }
        return (result + native).distinctBy { Triple(it.entry, it.debug, it.title) }
    }

    private suspend fun resolve(
        selection: IntellijSourceSelection,
        workspace: WorkspaceRef,
        text: String,
    ): List<IntellijGutterEntry> {
        val context =
            requests.actionContext(
                IntellijActionSelection(IntellijActionSubject(source = selection), workspace),
            )
        val source = context.scope.source ?: return emptyList()
        return context.actions.filter { it.diagnostic == null }.flatMap { action ->
            val family = IntellijEntryFamily.forAction(action.id) ?: return@flatMap emptyList()
            action.candidates.mapNotNull { choice ->
                val location = choice.nativeEntryLocation ?: choice.sourceEntry?.declaration
                val range = location?.takeIf { it.uri == source.uri }?.range ?: return@mapNotNull null
                if (range.start !in text.indices) return@mapNotNull null
                val pin = IntellijRunSourcePin.from(source.uri, text, Range(range.start, range.start))
                IntellijRunEntry.from(choice, action.id, pin)?.let { entry ->
                    IntellijGutterEntry(entry, family.debugAction == action.id, action.label)
                }
            }
        }
    }

    private fun DocumentSymbol.sourceRegions(): List<org.eclipse.lsp4j.Range> =
        listOf(range) + children.orEmpty().flatMap { it.sourceRegions() }

    private fun Document.offset(position: Position): Int? {
        if (position.line !in 0 until lineCount || position.character < 0) return null
        val start = getLineStartOffset(position.line)
        return (start + position.character).takeIf { it <= getLineEndOffset(position.line) }
    }

    private data class CachedEntries(
        val stamp: Long,
        val workspace: WorkspaceRef,
        val completeAt: Long?,
        val entries: List<IntellijGutterEntry>,
    )
}

internal data class IntellijGutterEntry(
    val entry: IntellijRunEntry,
    val debug: Boolean,
    val title: String,
) {
    val label: String get() = "$title · ${entry.label}"
}
