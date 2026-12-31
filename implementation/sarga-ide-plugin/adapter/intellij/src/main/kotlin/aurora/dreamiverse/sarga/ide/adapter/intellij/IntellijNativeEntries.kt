package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Range
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import com.intellij.execution.ProgramRunnerUtil
import com.intellij.execution.RunManager
import com.intellij.execution.executors.DefaultDebugExecutor
import com.intellij.execution.executors.DefaultRunExecutor
import com.intellij.execution.ui.ConsoleView
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.Document
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.openapi.vfs.VirtualFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.net.URI
import java.nio.file.Path

/** Re-resolves a native RunManager configuration through the same contextual SDK actions as the editor. */
@Service(Service.Level.PROJECT)
internal class IntellijNativeEntries(
    private val project: Project,
) {
    private val requests get() = project.service<IntellijRequests>()
    private val adapter get() = project.service<IntellijAdapter>()
    private val execution get() = project.service<IntellijRunDebugViews>()

    suspend fun start(
        entry: IntellijRunEntry,
        debug: Boolean,
        destinationId: String? = null,
    ) {
        requests.requireTrust()
        withContext(Dispatchers.EDT) {
            val manager = RunManager.getInstance(project)
            val settings = manager.createConfiguration("Sarga ${entry.label}", SargaRunConfigurationType::class.java)
            val configuration = settings.configuration as SargaRunConfiguration
            configuration.options.bind(entry)
            if (destinationId != null) configuration.options.destination = destinationId
            val mode =
                if (debug) {
                    DefaultDebugExecutor.getDebugExecutorInstance()
                } else {
                    DefaultRunExecutor
                        .getRunExecutorInstance()
                }
            manager.setTemporaryConfiguration(settings)
            manager.selectedConfiguration = settings
            ProgramRunnerUtil.executeConfiguration(settings, mode)
        }
    }

    suspend fun startFromContext(
        scope: IntellijActionScope,
        action: IntellijExecutionAction,
        candidate: IntellijActionCandidate,
        anchor: IntellijActionAnchor,
    ): Boolean {
        if (candidate.entryId == null) return false
        val source =
            scope.source?.let { span ->
                withContext(Dispatchers.EDT) {
                    val file = anchor.file ?: localFile(span.uri)
                    val document = anchor.source?.document ?: FileDocumentManager.getInstance().getDocument(file)
                    check(document != null && anchor.stillCurrent()) { "Select the current Sarga entry in the editor." }
                    check(!FileDocumentManager.getInstance().isDocumentUnsaved(document)) {
                        "Save the Sarga source before running or recording this entry."
                    }
                    val location = (candidate.nativeEntryLocation ?: candidate.sourceEntry?.declaration)?.range
                    val point = location?.let { Range(it.start, it.start) } ?: span.range
                    IntellijRunSourcePin.from(span.uri, document.text, point)
                }
            }
        val entry = IntellijRunEntry.from(candidate, action.id, source) ?: return false
        start(entry, action.kind == IntellijExecutionAction.Kind.DEBUG, candidate.destination?.id)
        return true
    }

    suspend fun execute(
        configuration: SargaRunConfiguration,
        debug: Boolean,
        console: ConsoleView?,
    ): Boolean {
        val saved = withContext(Dispatchers.EDT) { configuration.options.selection() }
        val reference = saved.binding
        if (reference == null) return execution.configured(saved, checkNotNull(console))
        requests.requireTrust()
        check(saved.module == reference.module && saved.target == reference.target && saved.entry == reference.entry) {
            "Select the current Sarga entry. The saved configuration belongs to a different target or declaration."
        }
        val resolved = resolve(reference, saved, debug) ?: return false
        val choice = checkNotNull(resolved.invocation.candidate)
        val target = checkNotNull(choice.target)
        val selections = IntellijRunSelection(requests)
        val destination = saved.destination.ifBlank { execution.configuredDestination(target) }
        val role = saved.role.takeIf(String::isNotBlank) ?: choice.role
        val prepared = selections.prepareEntry(target, choice.copy(role = role), destination, debug) ?: return false
        check(saved.action.isBlank() || saved.action == prepared.action.id) {
            "The saved SDK build action is no longer available for that entry, role and destination."
        }
        val args = arguments(saved, prepared) ?: return false
        val revisions = IntellijEntryRevision.from(prepared, resolved.reference.source)
        if (!reviewChanges(configuration.name, saved.revisions, revisions, prepared)) return false
        val selection = selections.reviewEntry(prepared, args) ?: return false
        val mode =
            if (debug) {
                saved.debugStartup
                    ?: requests.choose("Sarga Debugger Startup", DebugStartup.entries, DebugStartup::label)
                    ?: return false
            } else {
                null
            }
        val validate =
            suspend {
                requireCurrent(resolved)
                withContext(Dispatchers.EDT) {
                    check(
                        configuration.options.selection() == saved,
                    ) { "The run configuration changed. Review it again." }
                    configuration.options.bind(resolved.reference, prepared)
                    configuration.options.argumentText = wireJson.toJson(args)
                    if (mode != null) configuration.options.debuggerStartup = mode.id
                }
            }
        if (mode != null) {
            return execution.debugEntry(selection, mode, source = choice.reviewedSource(), validate = validate)
        }
        validate()
        return execution.runPrepared(selection, checkNotNull(console))
    }

    private suspend fun resolve(
        entry: IntellijRunEntry,
        saved: ConfiguredRun,
        debug: Boolean,
    ): IntellijResolvedEntry? {
        val root = localFile(entry.root)
        val owner = adapter.projectFor(root)?.project
        check(
            owner?.workspace?.root == entry.root ||
                adapter.descriptor().workspaceRoots.any { Path.of(entry.root).startsWith(it) },
        ) { "Open the IntelliJ project that owns this Sarga configuration." }
        val snapshot = requests.read { it.openProject(OpenProject(entry.root)) }
        val target =
            snapshot.targets
                .singleOrNull { it.ref.module == entry.module && it.ref.target == entry.target }
                ?.ref
        check(
            target != null && target.workspace.root == entry.root,
        ) { "The saved Sarga target is no longer available." }
        val source = entry.source?.let { reopenSource(it, snapshot) }
        val (selection, context) = sourceContext(target, source)
        val route = context.actions.singleOrNull { entry.family.supports(it.id, debug) }
        route?.diagnostic?.let { error(it.description()) }
        route
            ?.candidates
            ?.singleOrNull {
                it.target == target && it.entryId == entry.entry && (saved.role.isBlank() || it.role == saved.role)
            }?.diagnostic
            ?.let { error(it.description()) }
        val debugEligible =
            context.actions.any { action ->
                entry.family.supports(action.id, debug = true) && action.diagnostic == null &&
                    action.candidates.any {
                        val current = IntellijRunEntry.from(it, action.id, source?.pin)
                        current != null && entry.matches(current, saved.role.takeIf(String::isNotBlank))
                    }
            }
        val offered =
            context.actions.filter { entry.family.supports(it.id, debug) && it.diagnostic == null }.flatMap { action ->
                action.candidates.mapNotNull { candidate ->
                    val fresh = IntellijRunEntry.from(candidate, action.id, source?.pin)
                    if (fresh == null || !entry.matches(fresh, saved.role.takeIf(String::isNotBlank))) {
                        null
                    } else {
                        IntellijResolvedEntry(
                            fresh.copy(debugEligible = debugEligible),
                            selection,
                            IntellijContextualInvocation(context.scope, action, candidate),
                            source,
                        )
                    }
                }
            }
        val current =
            checkNotNull(offered.singleOrNull()) {
                "The SDK could not identify the same eligible entry. Select it again in the editor."
            }
        val ready =
            IntellijActionPreparation(
                requests,
            ).prepare(selection, current.invocation) { source?.stillCurrent() != false }
                ?: return null
        val preparedTarget = checkNotNull(ready.candidate?.target)
        val subject = if (source == null) IntellijActionSubject(target = preparedTarget) else selection.subject
        return current.copy(
            invocation = ready,
            selection = IntellijActionSelection(subject, preparedTarget.workspace),
        )
    }

    private suspend fun reopenSource(
        pin: IntellijRunSourcePin,
        snapshot: ProjectSnapshot,
    ): IntellijOpenedRunSource {
        val file = localFile(pin.uri)
        val owner =
            adapter
                .projectFor(file)
                ?.project
                ?.workspace
                ?.root
        check(
            owner == snapshot.workspace.root ||
                (owner == null && Path.of(pin.uri).startsWith(Path.of(snapshot.workspace.root))),
        ) { "The authored entry no longer belongs to the saved Sarga project." }
        return withContext(Dispatchers.EDT) {
            val editor = FileEditorManager.getInstance(project)
            if (!editor.isFileOpen(file)) editor.openFile(file, false)
            val document =
                checkNotNull(
                    FileDocumentManager.getInstance().getCachedDocument(file),
                ) { "Open the authored Sarga source." }
            check(
                !FileDocumentManager.getInstance().isDocumentUnsaved(document),
            ) { "Save the authored Sarga source first." }
            val text = document.text
            val range =
                checkNotNull(
                    pin.restore(text),
                ) { "The authored selection changed. Select the current entry in the editor." }
            IntellijOpenedRunSource(
                file,
                document,
                document.modificationStamp,
                IntellijRunSourcePin.from(pin.uri, text, range),
            )
        }
    }

    private suspend fun sourceContext(
        target: TargetRef,
        source: IntellijOpenedRunSource?,
    ): Pair<IntellijActionSelection, IntellijActionContext> {
        if (source == null) {
            val selection = IntellijActionSelection(IntellijActionSubject(target = target), target.workspace)
            return selection to requests.actionContext(selection)
        }
        return withTimeout(12_000) {
            var result: Pair<IntellijActionSelection, IntellijActionContext>? = null
            while (result == null) {
                check(source.stillCurrent()) { "The authored Sarga entry changed during review." }
                val captured =
                    requests.actionSource(
                        source.file,
                        IntellijActionSource(source.document, source.stamp, source.pin.range),
                    )
                val selection = IntellijActionSelection(IntellijActionSubject(source = captured), target.workspace)
                try {
                    result = selection to requests.actionContext(selection)
                } catch (failure: IllegalStateException) {
                    if (!failure.message.orEmpty().contains("actions.source-stale")) throw failure
                    delay(80)
                }
            }
            result
        }
    }

    private suspend fun requireCurrent(resolved: IntellijResolvedEntry) {
        val source = resolved.opened
        check(source?.stillCurrent() != false) { "The authored Sarga entry changed during review." }
        val result = requests.actionContext(resolved.selection)
        val pinned = resolved.invocation
        val action = result.actions.singleOrNull { it.id == pinned.action.id }
        val choice = checkNotNull(pinned.candidate)
        check(
            source?.stillCurrent() != false && result.scope.source == pinned.scope.source &&
                action != null && action.diagnostic == null &&
                action.candidates.any { it.diagnostic == null && it.sameSelection(choice) },
        ) { "The SDK entry changed during review. Select it again before running." }
    }

    private suspend fun arguments(
        saved: ConfiguredRun,
        prepared: IntellijPreparedEntry,
    ): List<String>? {
        val text =
            if (saved.revisions == null && prepared.destination.acceptsArguments) {
                requests.text("Sarga Launch Arguments", "Enter a JSON array of strings.", saved.argumentText)
                    ?: return null
            } else {
                saved.argumentText
            }
        val arguments = checkNotNull(parseRunArguments(text)) { "Enter a JSON array of Sarga launch arguments." }
        check(arguments.isEmpty() || prepared.destination.acceptsArguments) {
            "This SDK destination does not accept the saved launch arguments."
        }
        return arguments
    }

    private suspend fun reviewChanges(
        name: String,
        saved: IntellijEntryRevision?,
        current: IntellijEntryRevision,
        prepared: IntellijPreparedEntry,
    ): Boolean {
        val changed = saved?.changes(current).orEmpty()
        if (changed.isEmpty()) return true
        val detail =
            (
                listOf("Review changes to the Sarga configuration \"$name\"?") +
                    changed.map { "$it changed" } +
                    listOfNotNull(prepared.inputs.entry, prepared.inputs.role, prepared.destination.id)
            ).joinToString("\n")
        val target = prepared.target
        return requests.review(target.workspace, "run.configuration", target.graphFingerprint, detail) != null
    }

    private suspend fun localFile(uri: URI): VirtualFile =
        withContext(Dispatchers.EDT) {
            check(uri.scheme == "file") { "Select a local Sarga workspace or source file." }
            checkNotNull(VfsUtil.findFile(Path.of(uri), true)) { "The saved Sarga source or workspace is unavailable." }
        }
}

private data class IntellijOpenedRunSource(
    val file: VirtualFile,
    val document: Document,
    val stamp: Long,
    val pin: IntellijRunSourcePin,
) {
    fun stillCurrent() = document.modificationStamp == stamp
}

private data class IntellijResolvedEntry(
    val reference: IntellijRunEntry,
    val selection: IntellijActionSelection,
    val invocation: IntellijContextualInvocation,
    val opened: IntellijOpenedRunSource?,
)
