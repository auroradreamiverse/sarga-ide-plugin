package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationBoardRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationExportEncoding
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationExportPlan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationExportReview
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationExportSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationReceiptRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationReceiptView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationTimeline
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationTimelineQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationViewRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationWorkspaceSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardReceiptOwner
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardReceiptQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.ui.components.JBLabel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap

/** Opens one workspace catalogue and delegates the hosted views to Presentation. */
@Service(Service.Level.PROJECT)
internal class IntellijPresentationGallery(
    private val project: Project,
) {
    private val requests get() = project.service<IntellijRequests>()
    private val views get() = project.service<IntellijEvidenceViews>()
    private val hosted = IntellijPresentationView(project)
    private val activation = IntellijPresentationActivation(project)
    private val loading = ConcurrentHashMap.newKeySet<URI>()

    suspend fun workspace(file: VirtualFile?): PresentationWorkspaceSnapshot? {
        val root =
            withContext(Dispatchers.IO) {
                file?.localPathOrNull()?.let { path ->
                    generateSequence(if (Files.isDirectory(path)) path else path.parent, Path::getParent)
                        .firstOrNull {
                            Files.isRegularFile(it.resolve("src/main/storyboards/library.yaml")) ||
                                Files.isRegularFile(it.resolve("gradle/presentation.lock.json"))
                        }
                        ?.toUri()
                }
            } ?: file?.let(project.service<IntellijAdapter>()::projectFor)?.let {
                it.presentation?.workspace?.root ?: it.project?.workspace?.root
            } ?: project.basePath?.let { Path.of(it).toUri() } ?: return null
        return workspaceAt(root)
    }

    suspend fun openWorkspace(root: URI) {
        loadGallery(root) {
            checkNotNull(workspaceAt(root)) { "The selected workspace has no Presentation catalogue." }.workspace
        }
    }

    private suspend fun workspaceAt(root: URI): PresentationWorkspaceSnapshot? {
        if (root.scheme == "file" && root.authority.isNullOrEmpty()) activation.provision(Path.of(root))
        return try {
            requests.query(OpenProject(root), SargaWorkflowServer::openPresentationProject)
        } catch (failure: Exception) {
            if (failure.message?.contains("PRESENTATION_PROJECT_UNAVAILABLE") == true) null else throw failure
        }
    }

    suspend fun gallery(
        workspace: WorkspaceRef,
        source: URI? = null,
        run: Boolean = false,
        file: VirtualFile? = null,
    ) {
        if (source != null || run) {
            browse(workspace, source, run, file)
            return
        }
        loadGallery(workspace.root) {
            val root = workspace.root
            if (root.scheme == "file" && root.authority.isNullOrEmpty()) activation.provision(Path.of(root))
            workspace
        }
    }

    private suspend fun loadGallery(root: URI, resolve: suspend () -> WorkspaceRef) {
        val player = views.storyboardWorkspace(root, reveal = true) ?: return
        if (!loading.add(root)) return
        try {
            withContext(Dispatchers.EDT) { player.status("Loading storyboards…") }
            catalogue(resolve()) { boards, more ->
                withContext(Dispatchers.EDT) {
                    val status = when {
                        more -> "${boards.size} boards loaded · Loading…"
                        boards.isEmpty() -> "No storyboards match this project."
                        else -> "${boards.size} boards · Select a storyboard in the Sarga sidebar."
                    }
                    player.status(status)
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            withContext(Dispatchers.EDT) { player.status(failure.message ?: "Presentation could not open this catalogue.") }
        } finally {
            loading.remove(root)
        }
    }

    private suspend fun browse(
        workspace: WorkspaceRef,
        source: URI?,
        run: Boolean,
        file: VirtualFile?,
        showPage: (suspend (List<StoryboardView>, Boolean) -> Unit)? = null,
    ) {
        val boards = catalogue(workspace, showPage).filter { source == null || it.board.uri == source }

        if (run) {
            val selected = requests.choose("Choose a storyboard to export", boards, StoryboardView::title) ?: return
            export(board(checkNotNull(selected.presentationBoard)))
            return
        }
        if (source != null && boards.size == 1) {
            open(checkNotNull(boards.single().presentationBoard), file)
            return
        }
        if (showPage == null) showGallery(workspace, file, boards, more = false, galleryRoot = null)
    }

    suspend fun catalogue(
        workspace: WorkspaceRef,
        showPage: (suspend (List<StoryboardView>, Boolean) -> Unit)? = null,
    ): List<StoryboardView> {
        val boards = mutableListOf<StoryboardView>()
        val seen = mutableSetOf<String>()
        val ids = mutableSetOf<String>()
        var revision: String? = null
        var cursor: String? = null
        do {
            val page = requests.projectStoryboards(IntellijProjectViewQuery(workspace, target = null, cursor = cursor))
            if (revision == null) revision = page.revision
            check(revision == page.revision) { "The Presentation catalogue changed. Open the gallery again." }
            for (board in page.items) {
                val ref = checkNotNull(board.presentationBoard)
                check(ref.session.workspace == workspace && ids.add(ref.boardId)) {
                    "Presentation returned an inconsistent storyboard identity."
                }
                boards += board
            }
            cursor = page.next
            check(cursor == null || seen.add(cursor)) { "Presentation repeated a catalogue page." }
            showPage?.invoke(boards, cursor != null)
        } while (cursor != null)

        return boards
    }

    suspend fun openPlayer(ref: PresentationBoardRef) {
        val player = views.storyboardWorkspace(ref.session.workspace.root, reveal = true) ?: return
        val selection = withContext(Dispatchers.EDT) { player.begin() }
        try {
            val board = board(ref)
            val exact = checkNotNull(board.presentationBoard)
            if (board.presentationTiming == null) {
                val panels = board.shots.map { it.title to it.media.firstOrNull()?.uri }
                withContext(Dispatchers.EDT) {
                    player.replace(selection) {
                        views.presentationPanels(board.title, panels, board.shots.indexOfFirst { it.id == ref.entryId })
                    }
                }
                return
            }
            val lease = requests.query<PresentationViewRef>(
                IntellijPresentationViewQuery(exact, ref.entryId, true),
                SargaWorkflowServer::presentationView,
            )
            hosted.replace(player, selection, board.title, exact.copy(entryId = null, entryRevision = null), lease)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            withContext(Dispatchers.EDT) {
                player.replace(selection) { JBLabel(failure.message ?: "Presentation could not open the storyboard.") to null }
            }
        }
    }

    private suspend fun showGallery(
        workspace: WorkspaceRef,
        file: VirtualFile?,
        boards: List<StoryboardView>,
        more: Boolean,
        galleryRoot: URI?,
    ) {
        val items =
            boards.map { snapshot ->
                val selected = checkNotNull(snapshot.presentationBoard)
                IntellijStoryboardItem(
                    snapshot.title,
                    selected.boardId,
                    actions =
                        mapOf(
                            "Open Storyboard" to
                                suspend { if (galleryRoot != null) openPlayer(selected) else open(selected, file) },
                        ),
                )
            }
        val outline =
            IntellijStoryboardItem(
                "Project Storyboards",
                when {
                    more -> "${items.size} boards loaded · Loading…"
                    items.isEmpty() -> "No storyboards match this workspace selection."
                    else -> "${items.size} boards · ${workspace.root}"
                },
                children = items,
            )
        views.storyboard(
            "Sarga Storyboards",
            outline,
            if (galleryRoot ==
                null
            ) {
                items.firstOrNull()
            } else {
                null
            },
            galleryRoot,
        )
    }

    suspend fun open(ref: PresentationBoardRef, file: VirtualFile? = null) {
        val board = board(ref)
        val exact = checkNotNull(board.presentationBoard)
        val rows =
            board.shots.map { shot ->
                val actions =
                    buildMap<String, suspend () -> Unit> {
                        if (shot.media.isNotEmpty()) {
                            put(
                                "Open Panel Image",
                            ) { hosted(board.title, exact, shot.id, false) }
                        }
                        if (board.presentationTiming !=
                            null
                        ) {
                            put("Play from Entry") { hosted(board.title, exact, shot.id, true) }
                        }
                    }
                IntellijStoryboardItem(
                    shot.title,
                    (listOf(shot.id) + shot.notes.values).joinToString("\n"),
                    actions = actions,
                )
            }
        val linked =
            board.presentationPreviews.map { item ->
                IntellijStoryboardItem(
                    item.entryId?.let { "Saved output · $it" } ?: "Saved output",
                    item.receipt.receiptId,
                    actions =
                        mapOf("Open Saved Output" to suspend { reopen(exact.session.workspace, item.receipt, file) }),
                )
            }
        val actions =
            buildMap<String, suspend () -> Unit> {
                if (board.thumbnail != null) put("Open Cover") { hosted(board.title, exact, null, false) }
                if (board.presentationTiming != null) {
                    put("Play Storyboard") { hosted(board.title, exact, null, true) }
                    put("Export Animatic") { export(board) }
                }
            }
        val outline =
            IntellijStoryboardItem(board.title, storyboardSummary(board), children = rows + linked, actions = actions)
        views.storyboard(
            board.title,
            outline,
            rows.singleOrNull {
                it.label ==
                    board.shots.singleOrNull { shot -> shot.id == exact.entryId }?.title
            },
        )
    }

    private suspend fun board(ref: PresentationBoardRef): StoryboardView =
        requests.query<StoryboardView>(ref, SargaWorkflowServer::presentationBoard).also {
            val current = checkNotNull(it.presentationBoard)
            val expected =
                ref.copy(
                    boardRevision = ref.boardRevision ?: current.boardRevision,
                    sourceDigest = ref.sourceDigest ?: current.sourceDigest,
                    entryRevision = ref.entryRevision ?: current.entryRevision,
                )
            check(current == expected) {
                "Presentation returned a different storyboard selection."
            }
        }

    private suspend fun hosted(
        title: String,
        board: PresentationBoardRef,
        entry: String?,
        playback: Boolean,
        editor: Boolean = false,
    ) {
        val lease =
            requests.query<PresentationViewRef>(
                IntellijPresentationViewQuery(board, entry, playback),
                SargaWorkflowServer::presentationView,
            )
        hosted.open(title, board.session.workspace, lease, editor)
    }

    private suspend fun export(board: StoryboardView) {
        val timing = checkNotNull(board.presentationTiming) { "The selected board has no timed animatic export." }
        val timeline =
            requests.query<PresentationTimeline>(
                PresentationTimelineQuery(timing),
                SargaWorkflowServer::presentationTimeline,
            )
        val options =
            listOf(
                PresentationExportEncoding("mp4", "av1", 1920, 1080, 24, 1, "aac", 48_000),
                PresentationExportEncoding("webm", "vp9", 1920, 1080, 24, 1, "opus", 48_000),
            )
        val format =
            requests.choose(
                "Animatic format",
                options,
            ) { "${it.container.uppercase()} · ${it.videoCodec} / ${it.audioCodec}" }
                ?: return
        val destination = "build/presentation/animatics/${timing.board.boardId}.${format.container}"
        val selected = PresentationExportSelection(timing, timeline.timelineDigest, timeline.range, format, destination)
        val plan = requests.query<PresentationExportPlan>(selected, SargaWorkflowServer::presentationExportPlan)
        val detail = buildString {
            appendLine(board.title)
            appendLine(plan.destination)
            appendLine("${format.width} × ${format.height} · ${format.rateNumerator} fps")
            appendLine("Ticks ${timeline.range.start}–${timeline.range.endExclusive}")
            plan.previousOutputDigest?.let { appendLine("Replace output $it") }
        }
        val workspace = timing.board.session.workspace
        val grant = requests.review(workspace, "export-animatic", plan.planRevision, detail) ?: return
        val receipt =
            requests.run<PresentationReceiptRef>(
                "Exporting animatic",
                PresentationExportReview(plan, grant),
                send = SargaWorkflowServer::presentationExport,
            )
        check(
            receipt.ownerKind == StoryboardReceiptOwner.PRESENTATION,
        ) { "The animatic receipt has a different issuer." }
        reopen(workspace, receipt, null)
    }

    private suspend fun reopen(workspace: WorkspaceRef, receipt: PresentationReceiptRef, file: VirtualFile?) {
        val target = if (receipt.ownerKind == StoryboardReceiptOwner.SDK) {
            project.service<IntellijProjectActions>().activeTarget(file) ?: return
        } else null
        val output = requests.query<IntellijPresentationReceiptOutput>(
            StoryboardReceiptQuery(workspace, receipt, target), SargaWorkflowServer::storyboardReceipt,
        )
        if (receipt.ownerKind == StoryboardReceiptOwner.SDK) {
            val ref = checkNotNull(output.artefact) { "The SDK returned no retained artifact." }
            val saved = requests.query<ArtefactView>(ref, SargaWorkflowServer::artefact)
            views.show("Sarga storyboard output", IntellijEvidenceViews.describeReceipt(saved))
        } else {
            val current = checkNotNull(output.view)
            check(current.receipt == receipt && current.availability == "current") {
                "The Presentation export is ${current.availability}."
            }
            views.presentation("Sarga animatic", checkNotNull(current.viewUri))
        }
    }
}

private data class IntellijPresentationViewQuery(
    val board: PresentationBoardRef,
    val entryId: String?,
    val playback: Boolean,
)

private data class IntellijPresentationReceiptOutput(
    val view: PresentationReceiptView?,
    val artefact: ArtefactRef?,
)
