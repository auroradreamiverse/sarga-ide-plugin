package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CapabilitySet
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Page
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetModel
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import com.intellij.openapi.actionSystem.ActionPlaces
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.DataContext
import com.intellij.openapi.actionSystem.impl.SimpleDataContext
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.EDT
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.openapi.wm.ToolWindow
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.net.URI
import java.nio.file.Files
import java.util.concurrent.CompletableFuture

internal class IntellijMenuReviewReplyTest : IntellijNativeReplyTestCase() {
    private val controls get() = project.service<IntellijMenuContext>()
    private val workspace = WorkspaceRef("course", URI("file:///course/"), 9)
    private val target = TargetRef(workspace, ":course", "course", "sdk", "graph-r9", SourceDialect.KOTLIN)
    private val tablet = target.copy(target = "tablet")
    private val scope = IntellijActionScope(workspace, workspace.root.resolve("products/"), null, target.module, target)
    private val capabilities = CapabilitySet(emptySet(), emptyMap(), "registered")
    private val model =
        ProjectSnapshot(
            workspace,
            target.dialect,
            (listOf(target, tablet)).map {
                TargetModel(it, emptyList(), emptyList(), emptyList(), emptyList(), capabilities)
            },
            target,
            emptyList(),
        )
    private val node = IntellijInventoryNode("Course", model, target = target)
    private val anchor = IntellijActionAnchor(null, node, workspace)
    private val exact = candidate(target)
    private val other = candidate(tablet)
    private val action = IntellijContextualAction("results.project", "Sarga Results", listOf(exact, other), null)
    private val pending = Diagnostic("NOT_READY", "error", "Publish the sdk result first.", null, null, null)
    private val replaced = Diagnostic("TARGET_REPLACED", "error", "Select the existing target.", null, null, null)

    fun testMultiTargetMenuReresolvesAndDispatchesTheChosenExactCandidateOnly() =
        withEvidenceWindow { window ->
            answer(scope, listOf(action))
            answer(scope, listOf(action.copy(candidates = listOf(other, exact))))
            nativeReply("artefacts", Page<ArtefactView>(emptyList(), null, "results-r9")) {
                assertEquals(ArtefactQuery(tablet, null, null, null), decode<ArtefactQuery>(it))
            }
            pick(other)
            interact { controls.invoke(anchor, action.id) }
            assertTrue(
                evidenceText(
                    window,
                    "Results for :course · tablet",
                ).contains("Sarga returned no results for this selection."),
            )
        }

    fun testMenuCancellationAndSelectedBlockedCandidateNeverRequeryOrDispatch() {
        answer(scope, listOf(action))
        select(action.label, DialogWrapper.CANCEL_EXIT_CODE) { labels ->
            assertEquals(action.candidates.map(IntellijActionCandidate::menuLabel), labels)
            labels.last()
        }
        interact { controls.invoke(anchor, action.id) }
        val blocked = other.copy(diagnostic = pending)
        val offered = action.copy(candidates = listOf(exact, blocked))
        answer(scope, listOf(offered))
        pick(blocked, offered)
        assertEquals(pending.description(), failure())
    }

    fun testUnavailableMenuCombinesDistinctCandidateReasonsAndPrioritizesItsOwnSdkDiagnostic() {
        val whole =
            action.copy(
                diagnostic = replaced,
                candidates = listOf(exact.copy(diagnostic = pending), other.copy(diagnostic = pending)),
            )
        answer(scope, listOf(whole))
        assertEquals(replaced.description(), failure())
        val choices =
            whole.copy(
                diagnostic = null,
                candidates =
                    listOf(
                        exact.copy(diagnostic = pending),
                        other.copy(diagnostic = replaced),
                        exact.copy(diagnostic = pending),
                    ),
            )
        answer(scope, listOf(choices))
        assertEquals("${pending.description()}\n${replaced.description()}", failure())
    }

    fun testMenuRecheckRejectsRemovedOrDuplicatedActionsBeforeUsingAnOldChoice() {
        val states =
            listOf(
                emptyList(),
                listOf(action, action),
                listOf(action.copy(id = "storyboard.gallery")),
            )
        for (offered in states) {
            answer(scope, listOf(action))
            answer(scope, offered)
            pick(exact)
            assertEquals("The selected Sarga action is no longer available.", failure())
        }
        for (offered in states) {
            answer(scope, offered)
            assertEquals("The selected Sarga action is no longer available.", failure())
        }
    }

    fun testMenuRecheckRejectsChangedScopeOrCandidateBeforeDispatch() {
        val differentScopes =
            listOf(
                scope.copy(workspace = workspace.copy(revision = 10)),
                scope.copy(resource = workspace.root.resolve("another/assets/")),
                scope.copy(module = ":other"),
                scope.copy(preferredTarget = tablet),
            )
        for (changed in differentScopes) {
            answer(scope, listOf(action))
            answer(changed, listOf(action))
            pick(exact)
            assertEquals("The Sarga selection changed. Open the menu again.", failure())
        }
        for (candidates in listOf(
            emptyList(),
            listOf(other),
            listOf(exact, exact),
            listOf(exact.copy(label = "Changed label"), other),
            listOf(exact.copy(target = target.copy(graphFingerprint = "graph-r10")), other),
        )) {
            answer(scope, listOf(action))
            answer(scope, listOf(action.copy(candidates = candidates)))
            pick(exact)
            assertEquals("The Sarga selection changed. Open the menu again.", failure())
        }
    }

    fun testFreshMenuReportsTheCurrentWholeActionAndExactCandidateDiagnostics() {
        val diagnosticCases =
            listOf(
                action.copy(diagnostic = replaced),
                action.copy(candidates = listOf(exact.copy(diagnostic = replaced), other)),
                action.copy(candidates = listOf(exact.copy(diagnostic = replaced), other.copy(diagnostic = replaced))),
            )
        for (fresh in diagnosticCases) {
            answer(scope, listOf(action))
            answer(scope, listOf(fresh))
            pick(exact)
            assertEquals(replaced.description(), failure())
        }
    }

    fun testExplicitTargetAtWorkspaceRootDoesNotUseTheWholeProjectResultsShortcut() {
        val root = scope.copy(resource = workspace.root)
        answer(root, listOf(action.copy(candidates = listOf(exact), diagnostic = pending)))
        assertEquals(pending.description(), failure())
    }

    fun testUnboundAnchorDoesNotReadTheSdkOrInferTheCurrentProject() {
        val missing = IntellijActionAnchor(null, null, workspace)
        assertEquals(
            "The Sarga selection changed. Open the menu again.",
            interact { runCatching { controls.invoke(missing, action.id) }.exceptionOrNull()?.message },
        )
    }

    fun testAdapterRoutesOnlyImplementedContextActionsAndRequiresTheirEvidence() {
        val targetRequired = listOf("build.target", "game.run", "run.stop", "operation.cancel")
        val evidenceRequired =
            listOf(
                "pipeline.open-definition" to "Select the current Sarga workflow.",
                "asset.reimport" to "Select the current Sarga workflow.",
                "pipeline.results" to "Select the registered Sarga pipeline.",
                "run.results" to "Select the exact Sarga run role.",
                "run.inspect" to "Select the exact Sarga runtime action.",
                "run.capture" to "Select the exact Sarga runtime action.",
                "test.run-suite" to "Select the exact Sarga test action.",
                "storyboard.open" to "Select the exact SDK storyboard or shot.",
                "results.inspect" to "Select the exact Sarga result.",
            )
        for ((id, note) in targetRequired.map {
            it to "Choose the current Sarga execution action."
        } + evidenceRequired) {
            assertTrue(id, SargaWorkflowAction.supportsContextual(id))
            val failure =
                interact {
                    runCatching {
                        SargaWorkflowAction.dispatchContextual(
                            project,
                            anchor,
                            id,
                            scope,
                            null,
                        )
                    }.exceptionOrNull()?.message
                }
            assertEquals(id, note, failure)
        }
        for (unknown in listOf("", "game.preview-platform", "project.release", "test.deploy", "sarga.run.raw")) {
            assertFalse(unknown, SargaWorkflowAction.supportsContextual(unknown))
        }
    }

    fun testNativeMenuShowsSdkFailureOnTheBackgroundUpdateThread() {
        val menu = SargaContextMenu()
        assertEquals(ActionUpdateThread.BGT, menu.actionUpdateThread)
        val event = popup()
        nativeReject("actionContext", replaced) {
            assertEquals(
                IntellijActionSelection(IntellijActionSubject(target = target), workspace),
                decode<IntellijActionSelection>(it),
            )
        }
        val failed =
            awaitMenu(
                menu,
                event,
            ) {
                it.templatePresentation.text
                    .orEmpty()
                    .contains(replaced.message)
            }.single()
        assertEquals(IntellijMenuState.Failure(replaced.description()), controls.cached(anchor))
        val update = menuEvent(event.dataContext)
        failed.update(update)
        assertFalse(update.presentation.isEnabled)
        assertEquals(ActionUpdateThread.BGT, failed.actionUpdateThread)
        failed.actionPerformed(update)
    }

    fun testNativeTargetMenuKeepsExactCandidateDiagnosticAndIgnoresUnimplementedCommands() {
        val menu = SargaContextMenu()
        val event = popup()
        val blocked = action.copy(candidates = listOf(exact.copy(diagnostic = pending)))
        val unavailable = action.copy(id = "game.preview-platform", label = "Unregistered launch")
        answer(scope, listOf(blocked, unavailable))
        val displayed = awaitMenu(menu, event) { it.templatePresentation.text == blocked.label }
        assertEquals(listOf(blocked.label), displayed.map { it.templatePresentation.text })
        val update = menuEvent(event.dataContext)
        displayed.single().update(update)
        assertFalse(update.presentation.isEnabled)
        assertEquals(pending.description(), update.presentation.description)
        assertEquals(ActionUpdateThread.BGT, displayed.single().actionUpdateThread)
    }

    fun testNativeWorkspaceMenuCanOpenOverallResultsDespiteOneTargetsDiagnostic() =
        withEvidenceWindow { window ->
            val menu = SargaContextMenu()
            val root = node.copy(target = null)
            val rootScope = scope.copy(resource = workspace.root)
            val event = popup(root)
            val partlyBlocked = action.copy(diagnostic = pending)
            repeat(2) {
                nativeReply("actionContext", IntellijActionContext(rootScope, listOf(partlyBlocked))) {
                    val selection = decode<IntellijActionSelection>(it)
                    assertEquals(workspace, selection.workspace)
                    assertNull(selection.subject.target)
                }
            }
            nativeReply(
                "projectResults",
                IntellijProjectViewPage<ArtefactView>(emptyList(), null, "project-results", emptyList()),
            ) {
                assertEquals(IntellijProjectViewQuery(workspace), decode<IntellijProjectViewQuery>(it))
            }
            val results = awaitMenu(menu, event) { it.templatePresentation.text == action.label }.single()
            val state = menuEvent(event.dataContext)
            results.update(state)
            assertTrue(state.presentation.isEnabled)
            assertNull(state.presentation.description)
            val noProject = menuEvent(DataContext.EMPTY_CONTEXT)
            results.actionPerformed(noProject)
            results.actionPerformed(state)
            awaitResults(window, "Sarga Project Results")
        }

    fun testWorkspaceStoryboardMenuPreservesThePresentationSelectionAndItsDiagnostic() =
        withEvidenceWindow { window ->
            val root = node.copy(target = null)
            val rootScope = scope.copy(resource = workspace.root)
            val rootAnchor = IntellijActionAnchor(null, root, workspace)
            val workflow =
                decode<IntellijWorkflowChoice>(
                    wireJson.toJsonTree(
                        mapOf(
                            "presentationWorkspace" to workspace,
                            "artefacts" to emptyList<ArtefactRef>(),
                            "logUris" to emptyList<URI>(),
                        ),
                    ),
                )
            val selection = exact.copy(label = "Presentation", target = null, workflow = workflow)
            val offered = IntellijContextualAction("storyboard.gallery", "View Storyboards", listOf(selection), null)
            val blocked = offered.copy(diagnostic = pending)
            val menu = SargaContextMenu()
            val event = popup(root)
            nativeReply("actionContext", IntellijActionContext(rootScope, listOf(blocked)))
            val item = awaitMenu(menu, event) { it.templatePresentation.text == offered.label }.single()
            val state = menuEvent(event.dataContext)
            item.update(state)
            assertFalse(state.presentation.isEnabled)
            assertEquals(pending.description(), state.presentation.description)

            nativeReply("actionContext", IntellijActionContext(rootScope, listOf(offered))) {
                val query = decode<IntellijActionSelection>(it)
                assertEquals(workspace, query.workspace)
                assertNull(query.subject.target)
            }
            nativeReply(
                "projectStoryboards",
                IntellijProjectViewPage<StoryboardView>(emptyList(), null, "presentation-r9", emptyList()),
            ) {
                assertEquals(IntellijProjectViewQuery(workspace), decode<IntellijProjectViewQuery>(it))
            }
            interact { controls.invoke(rootAnchor, offered.id) }
            awaitResults(window, "Sarga Storyboards")
        }

    fun testMenuCacheCannotPublishAnOldTargetReplyAfterMovingToAnotherNode() {
        val menu = SargaContextMenu()
        val waiting = CompletableDeferred<IntellijActionSelection>()
        val pending = CompletableFuture<com.google.gson.JsonObject>()
        nativeExchange("actionContext") {
            waiting.complete(decode<IntellijActionSelection>(it))
            pending
        }
        controls.cached(anchor)
        val old = interact(15_000) { withTimeout(12_000) { waiting.await() } }
        assertEquals(IntellijActionSelection(IntellijActionSubject(target = target), workspace), old)
        val next = node.copy(title = "Tablet", target = tablet)
        val current = action.copy(label = "View Tablet Results", candidates = listOf(other))
        nativeReply("actionContext", IntellijActionContext(scope.copy(preferredTarget = tablet), listOf(current))) {
            assertEquals(tablet, decode<IntellijActionSelection>(it).subject.target)
        }
        val second = popup(next)
        val newSelection = checkNotNull(IntellijActionAnchor.capture(second))
        assertEquals(tablet, newSelection.node?.target)
        assertSame(IntellijMenuState.Loading, controls.cached(newSelection))
        pending.complete(reply(IntellijActionContext(scope, listOf(action))))
        val latest =
            awaitMenu(menu, second) { row ->
                assertFalse(
                    "The previous target must never be shown for the current node.",
                    row.templatePresentation.text == action.label,
                )
                row.templatePresentation.text == current.label
            }
        assertEquals(listOf(current.label), latest.map { it.templatePresentation.text })
        assertEquals(listOf(current.label), menu.getChildren(second).map { it.templatePresentation.text })
    }

    fun testMenuInvocationRejectsAnEditedBufferBeforeItCanDispatchTheSdkReply() {
        val root = Files.createTempDirectory("sarga-menu-authoring-").toRealPath()
        val path = Files.writeString(root.resolve("Course.sarga"), "fun lighting() = 8\n")
        val file = checkNotNull(VfsUtil.findFile(path, true))
        val document = EditorFactory.getInstance().createDocument(Files.readString(path))
        val source =
            IntellijActionSource(
                document,
                document.modificationStamp,
                aurora.dreamiverse.sarga.ide.contract.shared.contracts
                    .Range(0, 3),
            )
        val selected = IntellijActionAnchor(file, null, workspace, source)
        try {
            nativeExchange("actionContext") {
                assertEquals(
                    path,
                    java.nio.file.Path
                        .of(checkNotNull(decode<IntellijActionSelection>(it).subject.source).uri),
                )
                val deferred = CompletableFuture<com.google.gson.JsonObject>()
                ApplicationManager.getApplication().invokeLater {
                    WriteCommandAction.runWriteCommandAction(project) { document.insertString(0, "// edited\n") }
                    deferred.complete(reply(IntellijActionContext(scope, listOf(action))))
                }
                deferred
            }
            assertEquals(
                "The Sarga selection changed. Open the menu again.",
                interact { runCatching { controls.invoke(selected, action.id) }.exceptionOrNull()?.message },
            )
            assertEquals("fun lighting() = 8\n", Files.readString(path))
        } finally {
            Files.delete(path)
            Files.delete(root)
        }
    }

    fun testSavedPipelineDefinitionMenuPreservesTheDigestAndFiltersUnknownSdkActions() {
        val content = "schema: sarga.pipeline/v1\nid: arrival\n"
        withMenuFile("arrival.yaml", content) { file ->
            val expected =
                aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineSourceSelection(
                    file.toNioPath().toUri(),
                    runSourceDigest(content),
                )
            val inspect = IntellijContextualAction("pipeline.open-definition", "Open definition", emptyList(), null)
            val unsupported = inspect.copy(id = "pipeline.legacy-private", label = "Legacy private action")
            nativeReply("actionContext", IntellijActionContext(scope, listOf(unsupported, inspect))) {
                val selection = decode<IntellijActionSelection>(it)
                assertEquals(expected, selection.subject.workflow?.pipelineSource)
                assertNull(selection.workspace)
            }
            select("Saved Pipeline Definition", DialogWrapper.CANCEL_EXIT_CODE) { labels ->
                assertEquals(listOf(inspect.label), labels)
                labels.single()
            }
            interact { controls.definition(file) }
            assertEquals(content, Files.readString(file.toNioPath()))
        }
    }

    fun testSavedPipelineDefinitionMenuCannotDispatchAfterItsEditorBufferChanges() {
        val content = "schema: sarga.pipeline/v1\nid: arrival\n"
        withMenuFile("arrival.yaml", content) { file ->
            val docs =
                com.intellij.openapi.fileEditor.FileDocumentManager
                    .getInstance()
            val document = checkNotNull(docs.getDocument(file))
            val selected = IntellijContextualAction("pipeline.open-definition", "Open definition", emptyList(), null)
            nativeReply("actionContext", IntellijActionContext(scope, listOf(selected)))
            select("Saved Pipeline Definition") { labels ->
                WriteCommandAction.runWriteCommandAction(project) { document.insertString(0, "# changed\n") }
                labels.single()
            }
            val error = interact { runCatching { controls.definition(file) }.exceptionOrNull() }
            assertEquals("The Sarga selection changed. Open the menu again.", error?.message)
            assertTrue(document.text.startsWith("# changed\n"))
            assertEquals(content, Files.readString(file.toNioPath()))
            WriteCommandAction.runWriteCommandAction(project) { document.setText(content) }
        }
    }

    fun testRemovedSelectedResourceCannotInvokeAnAlreadyCachedContextAction() =
        withMenuFile("Course.sarga", "val arrival = 8") { file ->
            val resource = IntellijActionAnchor(file, node, workspace)
            val ready = IntellijActionContext(scope, listOf(action))
            answer(scope, listOf(action))
            controls.cached(resource)
            interact {
                withTimeout(8_000) {
                    while (controls.cached(resource) != IntellijMenuState.Ready(ready)) delay(20)
                }
            }
            WriteCommandAction.runWriteCommandAction(project) { file.delete(this) }
            val failure = interact { runCatching { controls.invoke(resource, action.id) }.exceptionOrNull() }
            assertEquals("The Sarga selection changed. Open the menu again.", failure?.message)
        }

    private fun withMenuFile(
        name: String,
        text: String,
        exercise: (com.intellij.openapi.vfs.VirtualFile) -> Unit,
    ) {
        val root = Files.createTempDirectory("sarga-menu-resources-").toRealPath()
        val path = Files.writeString(root.resolve(name), text)
        try {
            com.intellij.openapi.vfs.newvfs.impl.VfsRootAccess
                .allowRootAccess(testRootDisposable, root.toString())
            exercise(checkNotNull(VfsUtil.findFile(path, true)))
        } finally {
            Files.deleteIfExists(path)
            Files.delete(root)
        }
    }

    private fun popup(selection: IntellijInventoryNode = node): AnActionEvent =
        menuEvent(
            SimpleDataContext
                .builder()
                .add(CommonDataKeys.PROJECT, project)
                .add(inventoryNodeKey, selection)
                .build(),
        )

    private fun menuEvent(data: DataContext) =
        AnActionEvent.createFromDataContext(ActionPlaces.TOOLWINDOW_POPUP, null, data)

    private fun awaitMenu(
        menu: SargaContextMenu,
        event: AnActionEvent,
        match: (AnAction) -> Boolean,
    ): List<AnAction> =
        interact {
            withTimeout(8_000) {
                var options = withContext(Dispatchers.EDT) { menu.getChildren(event).toList() }
                while (options.none(match)) {
                    delay(20)
                    options = withContext(Dispatchers.EDT) { menu.getChildren(event).toList() }
                }
                options
            }
        }

    private fun awaitResults(
        window: ToolWindow,
        title: String,
    ) {
        interact {
            withTimeout(8_000) {
                while (window.contentManager.selectedContent?.displayName != title) delay(20)
            }
        }
    }

    private fun answer(
        scope: IntellijActionScope,
        actions: List<IntellijContextualAction>,
    ) {
        nativeReply("actionContext", IntellijActionContext(scope, actions)) {
            assertEquals(
                IntellijActionSelection(IntellijActionSubject(target = target), workspace),
                decode<IntellijActionSelection>(it),
            )
        }
    }

    private fun candidate(owner: TargetRef) =
        IntellijActionCandidate(owner.target, owner, null, null, null, null, null, false, null, null, null, null, null)

    private fun pick(
        selected: IntellijActionCandidate,
        offered: IntellijContextualAction = action,
    ) = select(offered.label) { labels ->
        assertEquals(offered.candidates.map(IntellijActionCandidate::menuLabel), labels)
        selected.menuLabel()
    }

    private fun failure(): String? =
        interact {
            runCatching { controls.invoke(anchor, action.id) }.exceptionOrNull()?.message
        }
}
