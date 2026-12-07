package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CapabilitySet
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DeliveryChannel
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Page
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetModel
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import com.google.gson.JsonObject
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionPlaces
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.DataContext
import com.intellij.openapi.actionSystem.impl.SimpleDataContext
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.service
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.newvfs.impl.VfsRootAccess
import com.intellij.openapi.wm.ToolWindow
import com.intellij.util.ui.UIUtil
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.nio.file.Files
import java.util.concurrent.CompletableFuture

internal class IntellijWorkflowIngressReplyTest : IntellijNativeReplyTestCase() {
    fun testRegisteredWorkflowActionsCannotRunWithoutAnIntelliJProject() {
        val actions =
            listOf("Sarga.Refresh", "Sarga.Results", "Sarga.Storyboard", "Sarga.RunStoryboard", "Sarga.Delivery")
        for (id in actions) {
            val command = checkNotNull(ActionManager.getInstance().getAction(id))
            val noProject =
                AnActionEvent.createFromDataContext(
                    ActionPlaces.PROJECT_VIEW_POPUP,
                    null,
                    DataContext.EMPTY_CONTEXT,
                )
            command.update(noProject)
            assertFalse(id, noProject.presentation.isEnabled)
            assertEquals(id, ActionUpdateThread.BGT, command.actionUpdateThread)
            command.actionPerformed(noProject)
        }
    }

    fun testOnlyRegisteredRefreshRemainsEnabledForAnOwnedProjectThatNeedsImport() =
        withProject(needsImport = true) { fixture ->
            for (id in listOf("Sarga.Refresh", "Sarga.Results", "Sarga.RunStoryboard", "Sarga.Delivery")) {
                val command = checkNotNull(ActionManager.getInstance().getAction(id))
                val event = fixture.event()
                command.update(event)
                assertEquals(id, id == "Sarga.Refresh", event.presentation.isEnabled)
            }
        }

    fun testWorkflowUpdateWithAProjectAndNoFileKeepsProjectWideActionsEnabled() {
        val data = SimpleDataContext.builder().add(CommonDataKeys.PROJECT, project).build()
        for (id in listOf("Sarga.Refresh", "Sarga.Results", "Sarga.Storyboard", "Sarga.Delivery")) {
            val event = AnActionEvent.createFromDataContext(ActionPlaces.PROJECT_VIEW_POPUP, null, data)
            checkNotNull(ActionManager.getInstance().getAction(id)).update(event)
            assertTrue(id, event.presentation.isEnabled)
        }
    }

    fun testRegisteredResultsUsesTheWholeProjectEvenWithAnActiveUnrealTarget() =
        withProject { fixture ->
            withEvidenceWindow { window ->
                nativeReply(
                    "projectResults",
                    IntellijProjectViewPage<ArtefactView>(emptyList(), null, "project-results", emptyList()),
                ) {
                    assertEquals(
                        IntellijProjectViewQuery(fixture.target.workspace),
                        decode<IntellijProjectViewQuery>(it),
                    )
                }
                fixture.fire("Sarga.Results")
                awaitTab(window, "Sarga Project Results")
                assertTrue(
                    evidenceText(
                        window,
                        "Sarga Project Results",
                    ).contains("Sarga returned no results for this selection."),
                )
            }
        }

    fun testRegisteredStoryboardOpensTheProjectGalleryWithoutSelectingTheActiveTarget() =
        withProject { fixture ->
            withEvidenceWindow { window ->
                nativeReply(
                    "projectStoryboards",
                    IntellijProjectViewPage<StoryboardView>(emptyList(), null, "boards", emptyList()),
                ) {
                    assertEquals(
                        IntellijProjectViewQuery(fixture.target.workspace),
                        decode<IntellijProjectViewQuery>(it),
                    )
                }
                fixture.fire("Sarga.Storyboard")
                awaitTab(window, "Sarga Storyboards")
            }
        }

    fun testRegisteredRunStoryboardWithoutPublishedBoardsStopsAtTheExactTargetCatalogue() =
        withProject { fixture ->
            nativeReply("storyboards", Page<StoryboardView>(emptyList(), null, "board-r9")) {
                assertEquals(BoardList(fixture.target, null), decode<BoardList>(it))
            }
            val message = CompletableDeferred<String>()
            withReview({ note ->
                message.complete(note)
                Messages.OK
            }) {
                fixture.fire("Sarga.RunStoryboard")
                assertEquals("Sarga returned no eligible selections.", interact { message.await() })
            }
        }

    fun testRegisteredRunStoryboardCanCancelTheBoardChoiceBeforeAnyProductionReview() =
        withProject { fixture ->
            val selected = fixture.board("Arrival Beat")
            val alternative = fixture.board("Departure Beat")
            nativeReply("storyboards", Page(listOf(selected, alternative), null, "board-r9")) {
                assertEquals(BoardList(fixture.target, null), decode<BoardList>(it))
            }
            val dismissed = CompletableDeferred<Unit>()
            select("Sarga Storyboard", DialogWrapper.CANCEL_EXIT_CODE) { labels ->
                assertEquals(listOf(selected, alternative).map { "${it.title} · ${it.revision}" }, labels)
                dismissed.complete(Unit)
                labels.last()
            }
            fixture.fire("Sarga.RunStoryboard")
            interact { dismissed.await() }
        }

    fun testRegisteredRunStoryboardKeepsTheExactBoardWhenProductionScopeIsCancelled() =
        withProject { fixture ->
            withEvidenceWindow { window ->
                val selected = fixture.board("Arrival Beat")
                nativeReply("storyboards", Page(listOf(selected), null, "board-r9"))
                select("Sarga Storyboard") { it.single() }
                nativeReply("storyboard", selected) {
                    assertEquals(selected.board, decode<ArtefactRef>(it))
                }
                val dismissed = CompletableDeferred<Unit>()
                select("Storyboard Production Scope", DialogWrapper.CANCEL_EXIT_CODE) { labels ->
                    assertEquals(listOf("Whole board"), labels)
                    dismissed.complete(Unit)
                    labels.single()
                }
                fixture.fire("Sarga.RunStoryboard")
                interact { dismissed.await() }
                awaitTab(window, selected.title)
                assertTrue(evidenceText(window, selected.title).contains(selected.revision))
            }
        }

    fun testRegisteredDeliveryShowsProviderPrerequisitesWithoutLookingForPackages() =
        withProject { fixture ->
            withEvidenceWindow { window ->
                val requirement =
                    Diagnostic("SIGNING_REQUIRED", "error", "Configure a trusted signing identity.", null, null, null)
                val offered = fixture.channel().copy(prerequisites = listOf(requirement))
                nativeReply("channels", listOf(offered)) { assertEquals(fixture.target, decode<TargetRef>(it)) }
                select("Distribution Channel") { labels ->
                    val label = labels.single()
                    assertTrue(label.contains(offered.label))
                    assertTrue(label.contains(requirement.message))
                    label
                }
                fixture.fire("Sarga.Delivery")
                awaitTab(window, offered.label)
                assertEquals(requirement.message, evidenceText(window, offered.label))
            }
        }

    fun testRegisteredDeliveryCanCancelAnAdmittedChannelWithoutPreparingAnUpload() =
        withProject { fixture ->
            val offered = fixture.channel()
            nativeReply("channels", listOf(offered)) { assertEquals(fixture.target, decode<TargetRef>(it)) }
            val dismissed = CompletableDeferred<Unit>()
            select("Distribution Channel", DialogWrapper.CANCEL_EXIT_CODE) { labels ->
                val label = labels.single()
                assertTrue(label.contains("unreal.game.archive"))
                dismissed.complete(Unit)
                label
            }
            fixture.fire("Sarga.Delivery")
            interact { dismissed.await() }
        }

    fun testContextualNewProjectKeepsTheExplicitWorkspaceWhenDialectChoiceIsCancelled() =
        withProject { fixture ->
            val owner = fixture.target.workspace
            nativeRead("currentProject", fixture.snapshot) { assertEquals(owner, decode<WorkspaceRef>(it)) }
            val scope = IntellijActionScope(owner, owner.root, null, null, null)
            val node = IntellijInventoryNode(owner.id, fixture.snapshot)
            val anchor = IntellijActionAnchor(fixture.file, node, owner)
            select("Sarga Project Dialect", DialogWrapper.CANCEL_EXIT_CODE) { labels ->
                assertEquals(listOf("KOTLIN", "JAVA"), labels)
                labels.last()
            }
            interact { SargaWorkflowAction.dispatchContextual(project, anchor, "project.new", scope, null) }
            Files.list(fixture.file.toNioPath()).use { assertEquals(0L, it.count()) }
        }

    fun testContextualStoryboardGalleryKeepsTheExplicitOwnerBeforeAnyBoardIsOpened() =
        withProject { fixture ->
            withEvidenceWindow { window ->
                val owner = fixture.target.workspace
                val scope = IntellijActionScope(owner, owner.root, null, fixture.target.module, fixture.target)
                val node = IntellijInventoryNode(owner.id, fixture.snapshot, target = fixture.target)
                val anchor = IntellijActionAnchor(fixture.file, node, owner)
                val choice =
                    IntellijActionCandidate(
                        "Course",
                        fixture.target,
                        null,
                        null,
                        null,
                        null,
                        null,
                        false,
                        null,
                        null,
                        null,
                        null,
                        null,
                    )
                nativeReply(
                    "projectStoryboards",
                    IntellijProjectViewPage<StoryboardView>(emptyList(), null, "boards", emptyList()),
                ) {
                    assertEquals(IntellijProjectViewQuery(owner, fixture.target), decode<IntellijProjectViewQuery>(it))
                }
                interact {
                    SargaWorkflowAction.dispatchContextual(
                        project,
                        anchor,
                        "storyboard.gallery",
                        scope,
                        choice,
                    )
                }
                awaitTab(window, "Sarga Storyboards")
            }
        }

    fun testRegisteredImportReopensTheClickedDirectoryAndSelectsTheReportedActiveTarget() =
        withProject(needsImport = true) { fixture ->
            val owner = fixture.target.workspace
            nativeRead(
                "openProject",
                fixture.snapshot,
            ) { assertEquals(OpenProject(owner.root), decode<OpenProject>(it)) }
            val selected = CompletableDeferred<TargetRef>()
            nativeRead("selectTarget", fixture.snapshot.targets.single()) { selected.complete(decode<TargetRef>(it)) }
            fixture.fire("Sarga.ImportProject")
            assertEquals(fixture.target, interact { withTimeout(8_000) { selected.await() } })
            interact {
                withTimeout(8_000) {
                    val adapter = project.service<IntellijAdapter>()
                    while (adapter.projectFor(fixture.file)?.needsImport == true) delay(15)
                }
            }
            assertEquals(fixture.snapshot, project.service<IntellijAdapter>().projectFor(fixture.file)?.project)
        }

    fun testRegisteredImportKeepsTheDiscoveredProjectWhenItsTargetPickerIsDismissed() =
        withProject(needsImport = true) { fixture ->
            val owner = fixture.target.workspace
            val noSelection = fixture.snapshot.copy(active = null)
            nativeRead("openProject", noSelection) { assertEquals(OpenProject(owner.root), decode<OpenProject>(it)) }
            val dismissed = CompletableDeferred<Unit>()
            select("Sarga Target", DialogWrapper.CANCEL_EXIT_CODE) { labels ->
                assertEquals(listOf(":course · course · sdk"), labels)
                dismissed.complete(Unit)
                labels.single()
            }
            fixture.fire("Sarga.ImportProject")
            interact { withTimeout(8_000) { dismissed.await() } }
            UIUtil.dispatchAllInvocationEvents()
            assertEquals(noSelection, project.service<IntellijAdapter>().projectFor(fixture.file)?.project)
        }

    fun testRegisteredNewSubmoduleRequestsOnlyStartersForItsOwnerAndPreservesTheProjectOnDismissal() =
        withProject { fixture ->
            val owner = fixture.target.workspace
            val dismissed = CompletableDeferred<Unit>()
            val starter =
                aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldStarter(
                    "empty",
                    1,
                    "installed",
                    "preserve",
                    listOf(":course"),
                    emptyList(),
                    emptyList(),
                )
            nativeRead("projectStarters", listOf(starter)) {
                val query = decode<aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldStarterQuery>(it)
                assertEquals(owner, query.workspace)
                assertEquals(owner.root, query.parent)
                assertEquals("submodule", query.kind)
                assertEquals(fixture.target.sdk, query.sdk)
                assertEquals(fixture.target.dialect, query.dialect)
            }
            select("Sarga Starter", DialogWrapper.CANCEL_EXIT_CODE) { labels ->
                assertEquals(listOf("Empty submodule"), labels)
                dismissed.complete(Unit)
                labels.single()
            }
            fixture.fire("Sarga.NewSubmodule")
            interact { withTimeout(8_000) { dismissed.await() } }
            Files.list(fixture.file.toNioPath()).use { assertEquals(0L, it.count()) }
        }

    fun testContextualRunResultsKeepsItsRetainedClientBuildAndNeverOpensTheActiveTargetInventory() =
        withProject { fixture ->
            withEvidenceWindow { window ->
                val owner = fixture.target.workspace
                val build =
                    ArtefactRef(
                        owner.root.resolve("retained/Course.app"),
                        "unreal.game.archive",
                        "course-build",
                        fixture.target,
                        null,
                        null,
                        "course-package",
                    )
                val run =
                    aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunRef(
                        "saved-course",
                        build,
                        "desktop-packaged",
                        "client",
                        "37",
                    )
                val result =
                    IntellijContextRunResults(
                        null,
                        aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase.COMPLETED,
                        listOf(build),
                        emptyList(),
                        emptyList(),
                        false,
                    )
                val workflow =
                    decode<IntellijWorkflowChoice>(
                        wireJson.toJsonTree(
                            mapOf(
                                "run" to run,
                                "runResults" to result,
                            ),
                        ),
                    )
                val choice =
                    IntellijActionCandidate(
                        "Run Results",
                        fixture.target,
                        null,
                        null,
                        null,
                        null,
                        run.role,
                        false,
                        null,
                        null,
                        null,
                        workflow,
                        null,
                    )
                val node = IntellijInventoryNode(owner.id, fixture.snapshot, target = fixture.target)
                val scope = IntellijActionScope(owner, owner.root, null, fixture.target.module, fixture.target)
                val anchor = IntellijActionAnchor(fixture.file, node, owner)
                interact { SargaWorkflowAction.dispatchContextual(project, anchor, "run.results", scope, choice) }
                val report = evidenceText(window, "Sarga Run Results · client")
                assertTrue(report.contains("saved-course · client · desktop-packaged"))
                assertTrue(report.contains("Status · completed"))
            }
        }

    fun testCancelledWorkflowWithdrawsItsProgressObserverAndProviderRequest() {
        val selected = "course-packaging-review"
        val token = CompletableDeferred<String>()
        val pending = CompletableFuture<JsonObject>()
        val reported = mutableListOf<SargaProgress>()
        val change =
            SargaProgress(
                "review",
                25,
                emptyList(),
                emptyList(),
                null,
                OperationPhase.RUNNING,
                "course-package",
            )
        interact {
            withTimeout(8_000) {
                val job =
                    async {
                        requests.execute("Review Course package", selected, reported::add) { _, payload ->
                            val request = decode<WorkflowInput<String>>(payload)
                            assertEquals(selected, request.input)
                            token.complete(request.progressToken)
                            // A controlled outstanding reply lets the adapter cancel before a native operation finishes.
                            pending
                        }
                    }
                val id = token.await()
                assertTrue(requests.progress(id, change))
                assertEquals(listOf(change), reported)
                job.cancelAndJoin()
                while (!pending.isCancelled) delay(10)
                assertFalse(requests.progress(id, change))
            }
        }
        assertEquals(listOf(change), reported)
    }

    fun testRejectedWorkflowSubmissionLeavesNoActiveProgressObserver() {
        val received = CompletableDeferred<String>()
        val issue = IllegalStateException("Course plan changed before submission.")
        val failure =
            interact {
                runCatching {
                    requests.execute("Review Course package", "course-packaging-review", {}) { _, payload ->
                        received.complete(decode<WorkflowInput<String>>(payload).progressToken)
                        throw issue
                    }
                }.exceptionOrNull()
            }
        assertTrue(failure is IllegalStateException)
        assertEquals(issue.message, failure?.message)
        val progress = SargaProgress("review", 10, emptyList(), emptyList(), null)
        assertFalse(requests.progress(interact { received.await() }, progress))
    }

    private fun awaitTab(
        window: ToolWindow,
        title: String,
    ) {
        interact(10_000) {
            withTimeout(8_000) {
                while (withContext(Dispatchers.EDT) { window.contentManager.selectedContent?.displayName } !=
                    title
                ) {
                    delay(15)
                }
            }
        }
    }

    private fun withProject(
        needsImport: Boolean = false,
        exercise: (Fixture) -> Unit,
    ) {
        val root = Files.createTempDirectory("sarga-workflow-ingress-").toRealPath()
        val adapter = project.service<IntellijAdapter>()
        try {
            VfsRootAccess.allowRootAccess(testRootDisposable, root.toString())
            val file = checkNotNull(VfsUtil.findFile(root, true))
            val workspace = WorkspaceRef("course", root.toUri(), 9)
            val target = TargetRef(workspace, ":course", "course", "sdk", "graph-r9", SourceDialect.KOTLIN)
            val capabilities = CapabilitySet(emptySet(), emptyMap(), "registered")
            val model = TargetModel(target, emptyList(), emptyList(), emptyList(), emptyList(), capabilities)
            val snapshot = ProjectSnapshot(workspace, target.dialect, listOf(model), target, emptyList())
            adapter.projectChanged(ProjectChange(workspace.root, snapshot, needsImport))
            UIUtil.dispatchAllInvocationEvents()
            exercise(Fixture(file, target, capabilities, snapshot))
        } finally {
            adapter.projectChanged(ProjectChange(root.toUri(), null, false))
            UIUtil.dispatchAllInvocationEvents()
            Files.delete(root)
        }
    }

    private inner class Fixture(
        val file: VirtualFile,
        val target: TargetRef,
        val capabilities: CapabilitySet,
        val snapshot: ProjectSnapshot,
    ) {
        fun fire(id: String) {
            val action = checkNotNull(ActionManager.getInstance().getAction(id))
            val event = event()
            action.update(event)
            assertTrue(id, event.presentation.isEnabled)
            action.actionPerformed(event)
        }

        fun event(): AnActionEvent {
            val data =
                SimpleDataContext
                    .builder()
                    .add(
                        CommonDataKeys.PROJECT,
                        project,
                    ).add(CommonDataKeys.VIRTUAL_FILE, file)
                    .build()
            return AnActionEvent.createFromDataContext(ActionPlaces.PROJECT_VIEW_POPUP, null, data)
        }

        fun board(title: String): StoryboardView {
            val uri = target.workspace.root.resolve(title.lowercase().replace(' ', '-') + ".board")
            val ref = ArtefactRef(uri, "storyboard", uri.toString(), target, null, null)
            return StoryboardView(ref, title, "board-r9", emptyList(), emptyList())
        }

        fun channel() =
            DeliveryChannel(
                "private-desktop",
                "local",
                "Private Desktop Review",
                target,
                capabilities,
                setOf("unreal.game.archive"),
            )
    }
}
