package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import java.net.URI
import java.nio.file.Path

@Service(Service.Level.PROJECT)
internal class IntellijScopedResults(
    private val project: Project,
) {
    private val requests get() = project.service<IntellijRequests>()
    private val views get() = project.service<IntellijEvidenceViews>()
    private val projection get() = IntellijArtefactProjection(requests, views)
    private val media get() = IntellijMediaViews(requests, views)

    suspend fun workspace(
        workspace: WorkspaceRef,
        target: TargetRef?,
    ) {
        if (target != null) {
            scoped("Results for ${target.module} · ${target.target}", ArtefactQuery(target, null, null, null))
        } else {
            val result = projectReceipts(workspace)
            present("Sarga Project Results", result.items, result.diagnostics)
        }
    }

    suspend fun scoped(
        title: String,
        query: ArtefactQuery,
    ) {
        present(title, readScopedArtefacts(requests, query))
    }

    suspend fun present(
        title: String,
        receipts: List<ArtefactView>,
        notes: List<String> = emptyList(),
        openLogs: (suspend () -> Unit)? = null,
    ) {
        val information =
            notes + listOfNotNull("Sarga returned no results for this selection.".takeIf { receipts.isEmpty() })
        views.results(title, receipts, information, openLogs) { command, row ->
            when (command) {
                IntellijResultCommand.OPEN -> open(row.ref, receipts)
                IntellijResultCommand.ACTIONS -> choices(row.ref, receipts)
                IntellijResultCommand.COMPARE -> compare(row.ref, receipts)
            }
        }
    }

    suspend fun contextual(
        action: String,
        scope: IntellijActionScope,
        choice: IntellijActionCandidate?,
    ) {
        if (action == "results.project" || action == "game.results") {
            val workspace =
                choice?.target?.workspace ?: checkNotNull(scope.workspace) { "Select the current Sarga project." }
            workspace(workspace, choice?.target)
            return
        }
        val candidate = checkNotNull(choice) { "Select the exact Sarga result." }
        candidate.diagnostic?.let { error(it.description()) }
        val provenance = candidate.workflow?.sourceReceipts
        if (action == "results.source" && provenance != null) {
            scoped("Results from This Source", provenance)
            return
        }
        dispatch(action, candidate, emptyList())
    }

    suspend fun projectReceipts(workspace: WorkspaceRef): IntellijProjectResults {
        val items = mutableListOf<ArtefactView>()
        val diagnostics = linkedSetOf<String>()
        val visited = mutableSetOf<String>()
        var revision: String? = null
        var cursor: String? = null
        do {
            val page = requests.projectResults(IntellijProjectViewQuery(workspace, cursor = cursor))
            if (revision == null) revision = page.revision
            check(revision == page.revision) { "The Sarga receipt inventory changed. Open Results again." }
            items += page.items
            for (issue in page.targetDiagnostics) {
                for (diagnostic in issue.diagnostics) {
                    diagnostics.add("${issue.target.module} · ${issue.target.target} · ${diagnostic.description()}")
                }
            }
            cursor = page.next
            check(cursor == null || visited.add(cursor)) { "The SDK returned the same Results page twice." }
        } while (cursor != null)
        return IntellijProjectResults(items, diagnostics.toList())
    }

    suspend fun openFromInventory(ref: ArtefactRef) {
        val opened = projection.reopen(ref)
        val title =
            ref.uri.path
                ?.trimEnd('/')
                ?.substringAfterLast('/') ?: ref.format
        views.editorText(title, IntellijEvidenceViews.describeReceipt(opened))
    }

    suspend fun inspectFile(file: VirtualFile) {
        val path = checkNotNull(file.localPathOrNull()) { "Select a local Sarga asset or output." }
        val snapshot =
            checkNotNull(project.service<IntellijAdapter>().projectFor(file)?.project) {
                "Open the Sarga project that owns the selected file."
            }

        fun matches(ref: ArtefactRef) = ref.uri.scheme == "file" && Path.of(ref.uri).normalize() == path.normalize()

        suspend fun choose(refs: List<ArtefactRef>): ArtefactRef? {
            val unique = refs.distinctBy { Triple(it.target, it.receiptId, it.identity) }
            return if (unique.size <= 1) {
                unique.firstOrNull()
            } else {
                requests.choose("Select the exact version", unique) {
                    listOfNotNull(it.target?.target, it.receiptId ?: it.identity).joinToString(" · ")
                }
            }
        }
        val outputs = projectReceipts(snapshot.workspace).items.map(ArtefactView::ref).filter(::matches)
        if (outputs.isNotEmpty()) {
            choose(outputs)?.let { openFromInventory(it) }
            return
        }
        val module =
            snapshot.declaredModules.entries
                .filter { path.startsWith(Path.of(it.value)) }
                .maxByOrNull { Path.of(it.value).nameCount }
                ?.key ?: ":"
        val targets =
            snapshot.targets.filter {
                it.ref.module == module && "assets.search" in it.capabilities.available
            }
        val creative = project.service<IntellijCreativeViews>()
        val assets = creative.assetsAt(targets.map { it.ref }, path)
        if (assets.isEmpty()) {
            views.editorText("Sarga Asset", "Sarga has no asset or saved output for the selected file.\n$path")
        } else {
            choose(assets)?.let { creative.inspectAsset(it) }
        }
    }

    private suspend fun open(
        ref: ArtefactRef,
        inventory: List<ArtefactView>,
    ) {
        val opened = projection.reopen(ref)
        val preview =
            resultContext(ref)
                .actions
                .firstOrNull { it.id == "results.preview" && it.diagnostic == null }
                ?.candidates
                ?.singleOrNull { it.diagnostic == null }
                ?.evidence
                ?.media
        if (preview == null) inspect(opened, inventory) else media.preview(preview)
    }

    private suspend fun inspect(
        view: ArtefactView,
        inventory: List<ArtefactView>,
    ) {
        if (view.ref.format == "sarga-test-matrix" && view.ref.receiptId != null) {
            project.service<IntellijTesting>().matrix(view.ref)
            return
        }
        val title =
            view.metadata["nativeKind"] ?: if (view.reconstructed) "Reconstructed Artefact" else "Saved Artefact"
        views.show(title, IntellijEvidenceViews.describeReceipt(view))
        val refs =
            if (inventory.isEmpty()) {
                view.ref.target
                    ?.let { readSavedArtefacts(requests, it).map(ArtefactView::ref) }
                    .orEmpty()
            } else {
                inventory.map(ArtefactView::ref)
            }
        if (view.ref.receiptId != null) projection.open(view, refs)
    }

    private suspend fun resultContext(ref: ArtefactRef): IntellijActionContext =
        requests.actionContext(
            IntellijActionSelection(
                IntellijActionSubject(evidence = IntellijEvidenceSelection(result = ref)),
                ref.target?.workspace,
            ),
        )

    private suspend fun choices(
        ref: ArtefactRef,
        inventory: List<ArtefactView>,
    ) {
        val opened = projection.reopen(ref)
        val context = resultContext(ref)
        val choices =
            context.actions.filter { it.id in resultActions && it.id != "results.open" }.flatMap { item ->
                val candidates = item.candidates.ifEmpty { listOf(null) }
                candidates.map { candidate ->
                    val issue = item.diagnostic ?: candidate?.diagnostic
                    val detail = if (candidates.size > 1) " · ${candidate?.label}" else ""
                    IntellijResultChoice(item.label + detail, item.id, candidate, issue?.description())
                }
            } +
                listOfNotNull(
                    IntellijResultChoice("View Producing Stage", "stage").takeIf { opened.stageId() != null },
                    IntellijResultChoice("Open Related Input", "related").takeIf {
                        IntellijEvidenceViews.inputReceipts(opened).isNotEmpty()
                    },
                    IntellijResultChoice("Open Recorded Log", "logs").takeIf { logLocations(opened).isNotEmpty() },
                )
        val selected =
            requests.choose("Sarga Result Actions", choices) {
                listOfNotNull(it.label, it.problem).joinToString(" · ")
            } ?: return
        selected.problem?.let(::error)
        when (selected.id) {
            "stage" -> {
                stage(opened)
            }

            "related" -> {
                openInput(opened, inventory)
            }

            "logs" -> {
                openLog(opened)
            }

            else -> {
                val fresh =
                    resultContext(ref)
                        .actions
                        .singleOrNull { it.id == selected.id && it.diagnostic == null }
                        ?.candidates
                        ?.singleOrNull {
                            it.diagnostic == null && selected.candidate?.sameSelection(
                                it,
                            ) == true
                        }
                checkNotNull(fresh) { "The saved result action changed. Open Results again." }
                dispatch(selected.id, fresh, inventory)
            }
        }
    }

    private suspend fun dispatch(
        action: String,
        candidate: IntellijActionCandidate,
        inventory: List<ArtefactView>,
    ) {
        val evidence = checkNotNull(candidate.evidence) { "Select the exact saved result." }
        val ref = evidence.ref
        when (action) {
            "results.open" -> {
                open(ref, inventory)
            }

            "results.inspect" -> {
                inspect(projection.reopen(ref), inventory)
            }

            "results.reveal" -> {
                views.reveal(projection.reopen(ref).ref.uri)
            }

            "results.source" -> {
                producingSource(projection.reopen(ref))
            }

            "results.preview" -> {
                media.preview(checkNotNull(evidence.media))
            }

            "results.render" -> {
                media.render(checkNotNull(evidence.media))
            }

            "results.delivery" -> {
                project.service<IntellijDelivery>().contextual(evidence)
            }

            "results.open-native" -> {
                val pinned = checkNotNull(evidence.nativeMedia) { "Select the verified native media receipt." }
                val target = checkNotNull(pinned.source.target)
                media.openNative(
                    MediaRequest(
                        target,
                        pinned.source,
                        null,
                        null,
                        null,
                        null,
                        null,
                        savedFrame = pinned.frame,
                    ),
                    evidence.nativeTool,
                )
            }
        }
    }

    private suspend fun compare(
        ref: ArtefactRef,
        inventory: List<ArtefactView>,
    ) {
        val current = projection.reopen(ref)
        val choices = inventory.filter { it.ref != ref && it.ref.target == ref.target && it.ref.format == ref.format }
        val selected = requests.choose("Compare Sarga Receipts", choices) { IntellijResultRow(it).toString() } ?: return
        views.compare(current, projection.reopen(selected.ref))
    }

    private suspend fun producingSource(view: ArtefactView) {
        val span = view.ref.source
        val sources = IntellijEvidenceViews.sources(view)
        val uri =
            span?.uri ?: sources.singleOrNull() ?: requests.choose("Producing Source", sources, URI::toString) ?: return
        views.source(uri, span)
    }

    private suspend fun stage(view: ArtefactView) {
        val target = checkNotNull(view.ref.target) { "Select a receipt with its original target." }
        val stage = checkNotNull(view.stageId()) { "Sarga did not report a producing stage." }
        val pipeline = view.metadata["pipelineRef"]
        val revision = view.metadata["workflowGraphRevision"]
        val receipts =
            readScopedArtefacts(
                requests,
                ArtefactQuery(
                    target,
                    null,
                    null,
                    null,
                    producerId = view.metadata["producerId"],
                    stageId = stage,
                ),
            ).filter {
                (pipeline == null || pipeline == it.metadata["pipelineRef"]) &&
                    (revision == null || revision == it.metadata["workflowGraphRevision"])
            }
        present("Results for $stage", receipts, listOfNotNull(pipeline, revision))
    }

    private suspend fun openInput(
        view: ArtefactView,
        inventory: List<ArtefactView>,
    ) {
        val ids = IntellijEvidenceViews.inputReceipts(view).toSet()
        val workspace = checkNotNull(view.ref.target?.workspace)
        val cached = inventory.filter { it.ref.receiptId in ids }
        val rows =
            if (ids.all { id -> cached.any { it.ref.receiptId == id } }) {
                cached
            } else {
                projectReceipts(workspace).items.filter { it.ref.receiptId in ids }
            }
        val unresolved = ids - rows.mapNotNull { it.ref.receiptId }.toSet()
        val notes = unresolved.map { "Related receipt unavailable · $it" }
        present("Inputs for ${view.ref.receiptId ?: view.ref.identity}", rows, notes)
    }

    private suspend fun openLog(view: ArtefactView) {
        val logs = logLocations(view)
        val selected = logs.singleOrNull() ?: requests.choose("Recorded Log", logs, URI::toString) ?: return
        views.open(selected)
    }

    private fun logLocations(view: ArtefactView): List<URI> =
        view.diagnostics
            .flatMap { diagnostic ->
                listOfNotNull(diagnostic.log?.uri) +
                    diagnostic.logReferences.mapNotNull { value ->
                        runCatching {
                            if (value.startsWith("/")) Path.of(value).toUri() else URI(value)
                        }.getOrNull()
                    }
            }.filter { it.scheme == "file" && it.authority == null }
            .distinct()

    private fun ArtefactView.stageId(): String? = metadata["stageId"] ?: ref.buildEvidence?.stageId

    companion object {
        private val resultActions =
            setOf(
                "results.open",
                "results.inspect",
                "results.reveal",
                "results.source",
                "results.preview",
                "results.render",
                "results.delivery",
                "results.open-native",
            )

        fun supports(action: String): Boolean =
            action in resultActions || action == "results.project" || action == "game.results"
    }
}

internal data class IntellijProjectResults(
    val items: List<ArtefactView>,
    val diagnostics: List<String>,
)

private data class IntellijResultChoice(
    val label: String,
    val id: String,
    val candidate: IntellijActionCandidate? = null,
    val problem: String? = null,
)
