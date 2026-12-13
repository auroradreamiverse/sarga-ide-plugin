package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardAction
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardActionQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardGroup
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardProductionRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardShot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap

@Service(Service.Level.PROJECT)
internal class IntellijStoryboards(
    private val project: Project,
) {
    private val requests get() = project.service<IntellijRequests>()
    private val views get() = project.service<IntellijEvidenceViews>()
    private val scoped get() = project.service<IntellijScopedResults>()
    private val presentation get() = project.service<IntellijPresentationGallery>()
    private val outputs = ConcurrentHashMap<IntellijStoryboardOrigin, Set<ArtefactRef>>()

    suspend fun contextual(
        action: String,
        scope: IntellijActionScope,
        choice: IntellijActionCandidate?,
    ) {
        choice?.diagnostic?.let { error(it.description()) }
        val editorial = choice?.workflow?.presentationWorkspace
        if (action == "storyboard.gallery" && editorial != null) {
            presentation.gallery(editorial)
            return
        }
        if (action == "storyboard.open-board") {
            val board = checkNotNull(choice?.workflow?.presentationBoard) { "Select the exact Presentation board." }
            presentation.open(board)
            return
        }
        if (action == "storyboard.gallery") {
            val workspace =
                choice?.target?.workspace ?: checkNotNull(scope.workspace) { "Select the storyboard project." }
            gallery(workspace, choice?.target, scope.source?.uri, scope.source?.contentDigest)
            return
        }
        val evidence = checkNotNull(choice?.evidence) { "Select the exact SDK storyboard or shot." }
        when (action) {
            "storyboard.open" -> open(evidence.ref)
            "storyboard.open-shot" -> open(evidence.ref, checkNotNull(evidence.shotId))
            "storyboard.produce" -> reviewProduction(evidence)
            "storyboard.timeline", "storyboard.saved-media" -> {
                val board = currentBoard(evidence.ref)
                val selected = shot(board, evidence.shotId)
                IntellijStoryboardPlayback(requests, views).open(board, selected, action == "storyboard.saved-media")
            }
        }
    }

    suspend fun gallery(file: VirtualFile?) {
        if (openPresentation(file, run = false)) return
        val workspace = project.service<IntellijProjectActions>().currentProject(file).workspace
        gallery(workspace)
    }

    suspend fun openPresentation(file: VirtualFile?, run: Boolean): Boolean {
        val standalone = presentation.workspace(file) ?: return false
        presentation.gallery(standalone.workspace, run = run, file = file)
        return true
    }

    suspend fun authored(file: VirtualFile) {
        check(!hasUnsavedChanges(file)) { "Save the storyboard source before opening its board." }
        val path = checkNotNull(file.localPathOrNull()) { "Select a saved local storyboard source." }
        val standalone = presentation.workspace(file)
        if (standalone != null) {
            val source = path.toRealPath().toUri().takeUnless { it == standalone.catalogue }
            presentation.gallery(standalone.workspace, source = source, file = file)
            return
        }
        val workspace = project.service<IntellijProjectActions>().currentProject(file).workspace
        val digest = withContext(Dispatchers.IO) { runSourceDigest(Files.readString(path)) }
        gallery(workspace, source = path.toUri(), sourceDigest = digest)
    }

    suspend fun gallery(
        workspace: WorkspaceRef,
        target: TargetRef? = null,
        source: URI? = null,
        sourceDigest: String? = null,
    ) {
        val items = mutableListOf<StoryboardView>()
        val problems = linkedSetOf<String>()
        val visited = mutableSetOf<String>()
        var revision: String? = null
        var cursor: String? = null
        do {
            val page = requests.projectStoryboards(IntellijProjectViewQuery(workspace, target, cursor))
            if (revision == null) revision = page.revision
            check(revision == page.revision) { "The storyboard catalogue changed. Open the gallery again." }
            items += page.items
            for ((owner, diagnostics) in page.targetDiagnostics) {
                for (diagnostic in diagnostics) {
                    problems += "${owner.module} · ${owner.target} · ${diagnostic.description()}"
                }
            }
            cursor = page.next
            check(cursor == null || visited.add(cursor)) { "Sarga repeated a storyboard catalogue page." }
        } while (cursor != null)
        val entries =
            items.distinctBy { it.board }.filter { board ->
                val location = board.sdkIdentity?.source ?: board.board.source?.uri
                val digest = board.sdkIdentity?.sourceDigest ?: board.board.source?.contentDigest
                source == null ||
                    (location == source && (sourceDigest == null || digest == null || digest == sourceDigest))
            }
        if (source != null && entries.size == 1) {
            val entry = entries.single()
            open(entry.board, expectedRevision = entry.revision)
            return
        }
        val rows =
            entries.map { board ->
                val owner = board.board.target
                val label =
                    listOfNotNull(
                        board.title,
                        owner?.module,
                        owner?.target,
                        board.sdkIdentity?.kind,
                    ).joinToString(" · ")
                val open: suspend () -> Unit = { open(board.board, expectedRevision = board.revision) }
                IntellijStoryboardItem(
                    label,
                    storyboardSummary(board),
                    board.thumbnail,
                    actions =
                        mapOf("Open Storyboard" to open),
                )
            }
        val notes =
            listOf(workspace.root.toString()) + problems +
                listOfNotNull(
                    "Sarga reported no storyboards for this selection.".takeIf { rows.isEmpty() },
                )
        val outline = IntellijStoryboardItem("Project Storyboards", notes.joinToString("\n"), children = rows)
        views.storyboard("Sarga Storyboards", outline, rows.firstOrNull())
    }

    suspend fun open(
        ref: ArtefactRef,
        shotId: String? = null,
        expectedRevision: String? = null,
    ) {
        val board = currentBoard(ref)
        check(expectedRevision == null || expectedRevision == board.revision) { "The selected board revision changed." }
        val shot = shot(board, shotId)
        val items = board.shots.associate { it.id to shotItem(board, it) }
        val groups = board.groups.orEmpty()
        val grouped = groups.groupBy(StoryboardGroup::parent)
        val visited = mutableSetOf<String>()

        fun groupItem(group: StoryboardGroup): IntellijStoryboardItem? {
            if (!visited.add(group.id)) return null
            val contains = group.entries.mapNotNull(items::get) + grouped[group.id].orEmpty().mapNotNull(::groupItem)
            val details =
                listOfNotNull(
                    group.description,
                    "Group · ${group.id}",
                    group.parent?.let { "Parent · $it" },
                    "Reading order · ${group.entries.joinToString()}",
                ).joinToString("\n")
            return IntellijStoryboardItem(group.title, details, children = contains)
        }
        val children = groups.filter { it.parent == null }.mapNotNull(::groupItem) + groups.mapNotNull(::groupItem)
        val groupedEntries = groups.flatMap(StoryboardGroup::entries).toSet()
        val topLevel = board.shots.sortedBy(StoryboardShot::position).filterNot { it.id in groupedEntries }
        val outline =
            IntellijStoryboardItem(
                board.title,
                storyboardSummary(board),
                board.thumbnail,
                children + topLevel.map { items.getValue(it.id) } +
                    board.outputs.orEmpty().map { outputItem(board, null, it) },
                actions = boardActions(board, null),
            )
        views.storyboard(shot?.title ?: board.title, outline, items[shotId])
    }

    suspend fun chooseProduction(
        board: StoryboardView,
        shotId: String?,
    ) {
        val current = currentBoard(board.board)
        check(current.revision == board.revision) { "The selected storyboard changed. Open it again." }
        val shot = shot(current, shotId)
        val eligible = storyboardActions(current, shotId)
        val actions = eligible.filter { it.prerequisites.isEmpty() }
        check(actions.isNotEmpty()) {
            eligible
                .flatMap { it.prerequisites }
                .joinToString("\n") { it.description() }
                .ifBlank { "The installed SDK has no production action for this storyboard selection." }
        }
        val action =
            requests.choose("SDK Storyboard Action", actions) {
                "${it.id} · ${it.profile} · ${it.producingTarget}"
            } ?: return
        produce(current, shot, action)
    }

    suspend fun reviewProduction(choice: IntellijEvidenceChoice) {
        val offered = checkNotNull(choice.storyboardAction) { "Select an exact SDK storyboard action." }
        val board = currentBoard(choice.ref)
        val shot = shot(board, choice.shotId)
        check(board.revision == offered.boardRevision && offered.shotId == choice.shotId) {
            "The storyboard or selected shot changed. Open the current storyboard."
        }
        val action =
            checkNotNull(
                storyboardActions(board, choice.shotId).singleOrNull {
                    it == offered && it.prerequisites.isEmpty()
                },
            ) { "The storyboard production action changed. Review the current SDK action." }
        produce(board, shot, action)
    }

    private suspend fun currentBoard(ref: ArtefactRef): StoryboardView =
        requests.query<StoryboardView>(ref, SargaWorkflowServer::storyboard).also {
            check(it.board == ref) { "Sarga returned a different storyboard. Open the current gallery." }
        }

    private fun shot(
        board: StoryboardView,
        id: String?,
    ): StoryboardShot? =
        id?.let {
            checkNotNull(
                board.shots.singleOrNull { it.id == id },
            ) { "The selected shot is no longer in this board." }
        }

    private fun boardActions(
        board: StoryboardView,
        shot: StoryboardShot?,
    ): Map<String, suspend () -> Unit> =
        buildMap {
            if (shot != null) put("Open Selected Shot") { open(board.board, shot.id, board.revision) }
            val source = shot?.source ?: board.board.source
            val location = shot?.source?.uri ?: board.sdkIdentity?.source ?: source?.uri
            if (location?.scheme == "file" && location.authority == null) {
                put("Open Source") { views.source(location, source) }
            }
            if (board.timing != null) {
                put("View Timeline") { openPlayback(board, shot, chooseMedia = false) }
            }
            if (IntellijStoryboardPlayback.attachments(board, shot).isNotEmpty()) {
                put("Preview Saved Media") { openPlayback(board, shot, chooseMedia = true) }
            }
            put("Storyboard Production") { chooseProduction(board, shot?.id) }
            put("View Results") { results(board, shot?.id) }
        }

    private suspend fun openPlayback(board: StoryboardView, shot: StoryboardShot?, chooseMedia: Boolean) {
        val current = currentBoard(board.board)
        check(current.revision == board.revision) { "The storyboard changed. Open the current revision." }
        val selected = shot(current, shot?.id)
        IntellijStoryboardPlayback(requests, views).open(current, selected, chooseMedia)
    }

    private fun shotItem(
        board: StoryboardView,
        shot: StoryboardShot,
    ): IntellijStoryboardItem =
        IntellijStoryboardItem(
            listOfNotNull(shot.title, shot.id, shot.panelId).joinToString(" · "),
            shotSummary(shot),
            shot.media.orEmpty().firstOrNull(::isStoryboardImage),
            shot.media.orEmpty().map { outputItem(board, shot, it) },
            boardActions(board, shot),
        )

    private fun outputItem(
        board: StoryboardView,
        shot: StoryboardShot?,
        ref: ArtefactRef,
    ): IntellijStoryboardItem {
        val name =
            ref.uri.path
                ?.trimEnd('/')
                ?.substringAfterLast('/')
                ?.takeIf(String::isNotBlank) ?: ref.format
        val actions = mapOf<String, suspend () -> Unit>("Open Linked Media" to { linkedMedia(board, shot, ref) })
        return IntellijStoryboardItem(
            name,
            IntellijEvidenceViews.describe(ref, mapOf("Entry" to (shot?.id ?: "Whole board"))),
            ref.takeIf(::isStoryboardImage),
            actions = actions,
        )
    }

    private suspend fun linkedMedia(
        board: StoryboardView,
        shot: StoryboardShot?,
        ref: ArtefactRef,
    ) {
        if (ref.receiptId != null) {
            val receipt = IntellijArtefactProjection(requests, views).reopen(ref)
            scoped.present("Storyboard Linked Result", listOf(receipt), listOf(board.title, shot?.id ?: "Whole board"))
        } else if (shot != null) {
            val query = ShotPreview(board.board, shot.id, shot.start ?: Duration.ZERO, ref)
            val media = requests.query<MediaView>(query, SargaWorkflowServer::shotPreview)
            views.media(shot.title, media)
        } else {
            val target = checkNotNull(ref.target ?: board.board.target)
            IntellijMediaViews(requests, views).preview(MediaRequest(target, ref, null, null, null, null, null))
        }
    }

    private suspend fun storyboardActions(
        board: StoryboardView,
        shotId: String?,
    ): List<StoryboardAction> =
        requests.query(StoryboardActionQuery(board.board, shotId), SargaWorkflowServer::storyboardActions)

    private suspend fun produce(
        board: StoryboardView,
        shot: StoryboardShot?,
        action: StoryboardAction,
    ) {
        val target = checkNotNull(board.board.target) { "Select a storyboard owned by a Sarga target." }
        check(action.boardRevision == board.revision && action.shotId == shot?.id) {
            "The selected storyboard action belongs to a different board or shot."
        }
        val details =
            listOfNotNull(
                board.title,
                board.revision,
                shot?.title ?: "Whole board",
                action.id,
                action.revision,
                action.profile,
                action.producingTarget,
                action.review?.sequenceId?.let { "Sequence $it" },
            ) +
                action.review
                    ?.entryIds
                    .orEmpty()
                    .map { "Entry · $it" }
        val grant =
            requests.review(target.workspace, "storyboard.run", target.graphFingerprint, details.joinToString("\n"))
                ?: return
        val retained = ConcurrentHashMap.newKeySet<ArtefactRef>()
        val issues = ConcurrentHashMap.newKeySet<Diagnostic>()
        try {
            val result =
                requests.run<List<ArtefactRef>>(
                    "Produce Storyboard",
                    StoryboardProductionRequest(board.board, action, grant),
                    observe = { event ->
                        retained += event.outputs
                        issues += event.diagnostics
                    },
                    send = SargaWorkflowServer::produceBoard,
                )
            retained += result
        } finally {
            if (retained.isNotEmpty() || issues.isNotEmpty()) {
                val origin = IntellijStoryboardOrigin(board.board, board.revision, shot?.id)
                outputs.merge(origin, retained.toSet()) { previous, fresh -> previous + fresh }
                val note =
                    IntellijEvidenceViews.describe(
                        board.board,
                        mapOf(
                            "Revision" to board.revision,
                            "Entry" to (shot?.id ?: "Whole board"),
                            "Action" to action.id,
                        ),
                        issues.toList(),
                        retained.toList(),
                    )
                withContext(NonCancellable) {
                    scoped.present("Storyboard Outputs", retained.map(::storyboardReceipt), listOf(note) + details)
                }
            }
        }
    }

    private suspend fun results(
        board: StoryboardView,
        shotId: String?,
    ) {
        val current = currentBoard(board.board)
        check(current.revision == board.revision) { "The storyboard changed. Open the current revision." }
        val shot = shot(current, shotId)
        val refs = if (shot != null) shot.media.orEmpty() else current.outputs.orEmpty()
        val known = refs.filter { it.receiptId != null }.toMutableSet()
        outputs.forEach { (origin, values) ->
            if (origin.reference == current.board && origin.revision == current.revision &&
                (shotId == null || origin.shotId == shotId)
            ) {
                known += values
            }
        }
        val entries = if (shot == null) current.shots else listOf(shot)
        val previews =
            entries.flatMap { it.savedPreviews.orEmpty() } +
                current.savedPreviews.orEmpty().filter {
                    shotId == null || it.shotId == shotId || it.entryId == shotId
                }
        val pointers =
            previews
                .mapNotNull { item ->
                    item.content.receiptId?.let { it to item.content.digest }
                }.toSet()
        val selectedEntry = shotId ?: "Whole board"
        val notes = mutableListOf(current.title, "Revision · ${current.revision}", "Entry · $selectedEntry")
        if (pointers.any { (id, digest) -> known.none { it.receiptId == id && it.identity == digest } }) {
            val workspace = checkNotNull(current.board.target?.workspace)
            val inventory = scoped.projectReceipts(workspace)
            known += inventory.items.map(ArtefactView::ref).filter { (it.receiptId to it.identity) in pointers }
            notes += inventory.diagnostics
        }
        for (preview in previews.distinct()) {
            notes +=
                "${preview.entryId} · ${preview.availability} · ${preview.content.receiptId ?: preview.content.uri}"
        }
        scoped.present("Storyboard Results", known.map(::storyboardReceipt), notes)
    }

    companion object {
        fun supports(action: String): Boolean = action in actions

        fun supportsSource(file: VirtualFile): Boolean {
            val path = file.localPathOrNull() ?: return false
            return !file.isDirectory && file.extension?.lowercase() in sourceExtensions &&
                path.parent?.any { it.toString().equals("storyboards", ignoreCase = true) } == true
        }

        private val actions =
            setOf(
                "storyboard.gallery", "storyboard.open-board", "storyboard.open", "storyboard.open-shot", "storyboard.produce",
                "storyboard.timeline", "storyboard.saved-media",
            )
        private val sourceExtensions = setOf("sarga", "json", "yaml", "yml")
    }
}

private data class IntellijStoryboardOrigin(
    val reference: ArtefactRef,
    val revision: String,
    val shotId: String?,
)

private fun storyboardReceipt(ref: ArtefactRef) =
    ArtefactView(ref, emptyMap(), emptyList(), emptyList(), null, false, emptyList())

private fun isStoryboardImage(ref: ArtefactRef) = ref.format.lowercase() in setOf("png", "jpg", "jpeg", "gif", "bmp")

internal fun storyboardSummary(board: StoryboardView): String =
    buildString {
        val identity = board.sdkIdentity
        val owner = board.board.target
        append(
            IntellijEvidenceViews.describe(
                board.board,
                mapOf("Revision" to board.revision),
                board.diagnostics.orEmpty(),
                board.outputs.orEmpty(),
            ),
        )
        board.description?.let(::appendLine)
        listOfNotNull(
            owner?.workspace?.let { "Project · ${it.root}" },
            owner?.let { "Owner · ${it.module} · ${it.target}" },
            identity?.id?.let { "Board · $it" },
            identity?.kind?.let { "Type · $it" },
            identity?.subject?.let { "Subject · $it" },
            identity?.library?.let { "Library · $it" },
            identity?.sourceKind?.let { "Origin · $it" },
            identity?.source?.let { "Source · $it" },
            board.timing?.clock?.let { "Clock · ${it.ticksPerSecond} ticks per second · origin ${it.originTick}" },
        ).forEach(::appendLine)
        for (group in board.groups.orEmpty()) {
            appendLine("${group.title} · ${group.id} · ${group.entries.joinToString()}")
            appendLine(group.description.orEmpty())
        }
        board.shots.sortedBy(StoryboardShot::position).forEach { appendLine(shotSummary(it)) }
    }

private fun shotSummary(shot: StoryboardShot): String =
    buildString {
        appendLine("${shot.title} · ${shot.id} · Reading order ${shot.position}")
        shot.panelId?.let { appendLine("Panel · $it") }
        shot.source?.let { appendLine("Source · ${it.uri}") }
        shot.start?.let { appendLine("Start · $it") }
        shot.length?.let { appendLine("Hold · $it") }
        shot.resolvedRange?.let { appendLine("Ticks ${it.start} to ${it.endExclusive} (exclusive)") }
        shot.notes.orEmpty().forEach { (key, value) -> appendLine("$key · $value") }
        shot.annotations.orEmpty().forEach(::appendLine)
        shot.dialogueLinkIds.orEmpty().forEach { appendLine("Dialogue · $it") }
        shot.cues.orEmpty().forEach { appendLine("Cue · $it") }
        shot.cueTiming.orEmpty().forEach(::appendLine)
        shot.resolvedCues.orEmpty().forEach { appendLine("${it.cueId} · ${it.trackId} · tick ${it.tick}") }
        shot.media.orEmpty().forEach { appendLine("Linked media · ${it.format} · ${it.receiptId ?: it.uri}") }
        shot.savedPreviews.orEmpty().forEach { appendLine("Saved preview · ${it.entryId} · ${it.availability}") }
    }
