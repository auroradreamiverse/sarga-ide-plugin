package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineSourceFormat
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardView
import com.google.gson.JsonParser
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionPlaces
import com.intellij.openapi.actionSystem.ActionUiKind
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.DataContext
import com.intellij.openapi.actionSystem.impl.SimpleDataContext
import com.intellij.openapi.application.EDT
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.roots.ModuleRootModificationUtil
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.TestDialogManager
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.newvfs.impl.VfsRootAccess
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.testFramework.LightVirtualFile
import com.intellij.ui.components.JBTextArea
import com.intellij.util.ui.UIUtil
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.nio.file.Files
import java.nio.file.Path

internal class IntellijContextMenuTest : IntellijSdkPlatformTestCase() {
    fun testOneMenuResolvesTheProjectFolderAndRejectsAnEditedCaretContext() {
        environmentPath("SARGA_SDK_EXECUTABLE")
        val scratch = Files.createTempDirectory("sarga-intellij-context-menu-").toRealPath()
        val workspace = interact { seedPreviewStudio(requests, scratch) }
        val directory = Path.of(workspace.workspace.root)
        val folder = checkNotNull(VfsUtil.findFile(directory, true))
        val source = checkNotNull(VfsUtil.findFile(directory.resolve("src/main/sarga/example/Main.sarga"), true))
        ModuleRootModificationUtil.addContentRoot(module, folder)
        try {
            val menu = ActionManager.getInstance().getAction("Sarga.ProjectActions") as SargaContextMenu
            val rootNode = IntellijInventoryNode(workspace.workspace.id, workspace)
            val projectView =
                SimpleDataContext
                    .builder()
                    .add(CommonDataKeys.PROJECT, project)
                    .add(CommonDataKeys.VIRTUAL_FILE, folder)
                    .add(inventoryNodeKey, rootNode)
                    .build()
            val projectEvent = popup(menu, projectView, ActionPlaces.PROJECT_VIEW_POPUP)
            val projectActions = awaitActions(menu, projectEvent, "New Sarga Module")
            assertTrue(projectActions.any { it.templatePresentation.text == "Inspect Target" })
            assertFalse(projectActions.any { it.templatePresentation.text == "New Sarga Submodule" })

            val files = FileEditorManager.getInstance(project)
            val editor = checkNotNull(files.openTextEditor(OpenFileDescriptor(project, source, 0), true))
            val caret =
                editor.document.text
                    .indexOf("class")
                    .coerceAtLeast(0)
            editor.caretModel.moveToOffset(caret)
            val editorData =
                SimpleDataContext
                    .builder()
                    .add(CommonDataKeys.PROJECT, project)
                    .add(CommonDataKeys.VIRTUAL_FILE, source)
                    .add(CommonDataKeys.EDITOR, editor)
                    .build()
            val editorEvent = popup(menu, editorData, ActionPlaces.EDITOR_POPUP)
            val anchor = checkNotNull(IntellijActionAnchor.capture(editorEvent))
            assertEquals(caret, anchor.source?.range?.start)
            val sourceActions = awaitActions(menu, editorEvent, "Build Owning Target")
            assertFalse(sourceActions.any { it.templatePresentation.text == "New Sarga Module" })
            val build = sourceActions.single { it.templatePresentation.text == "Build Owning Target" }
            val previousStamp = editor.document.modificationStamp
            WriteCommandAction.runWriteCommandAction(
                project,
            ) { editor.document.insertString(0, "// retained editor overlay\n") }
            assertTrue(editor.document.modificationStamp != previousStamp)
            val editedEvent = popup(build, editorData, ActionPlaces.EDITOR_POPUP)
            build.update(editedEvent)
            assertFalse(editedEvent.presentation.isEnabled)
            assertTrue(Files.readString(source.toNioPath()).startsWith("package"))
        } finally {
            FileEditorManager.getInstance(project).closeFile(source)
            ModuleRootModificationUtil.updateModel(module) { model ->
                model.contentEntries.firstOrNull { it.file == folder }?.let(model::removeContentEntry)
            }
            scratch.toFile().deleteRecursively()
        }
    }

    fun testNativeFileMenusUseDirectActionsForTheSelectedFileType() {
        val scratch = Files.createTempDirectory("sarga-file-actions-").toRealPath()
        VfsRootAccess.allowRootAccess(testRootDisposable, scratch.toString())
        val menu = ActionManager.getInstance().getAction("Sarga.FileActions") as IntellijFileActions

        fun offered(relative: String): List<String> {
            val path = scratch.resolve(relative)
            Files.createDirectories(path.parent)
            Files.writeString(path, "")
            val file = checkNotNull(VfsUtil.findFile(path, true))
            val items = menu.getChildren(popup(menu, data(file), ActionPlaces.PROJECT_VIEW_POPUP))
            assertTrue(items.all { it.templatePresentation.icon != null })
            return items.mapNotNull { it.templatePresentation.text }
        }
        try {
            assertEquals(listOf("Run", "Debug", "Build", "Results"), offered("components/Beacon.sarga"))
            assertEquals(listOf("Open Board"), offered("src/main/storyboards/scene/arrival.yaml"))
            assertEquals(listOf("View Definition", "Validate"), offered("pipelines/scene.yaml"))
            assertEquals(listOf("View Definition", "Validate"), offered("scene.pipeline.sarga"))
            assertEquals(listOf("Inspect"), offered("out/floor.blend"))
            assertEquals(emptyList<String>(), offered("config/settings.yaml"))
            assertEquals(emptyList<String>(), offered("notes.txt"))
        } finally {
            scratch.toFile().deleteRecursively()
        }
    }

    fun testProjectMenuWithoutAProjectOrAnEligibleResourceHasNoSargaActions() {
        val menu = menu()
        assertTrue(menu.getChildren(null).isEmpty())
        val noProject =
            SimpleDataContext
                .builder()
                .add(
                    CommonDataKeys.VIRTUAL_FILE,
                    LightVirtualFile("Preview.sarga"),
                ).build()
        assertTrue(menu.getChildren(popup(menu, noProject, ActionPlaces.EDITOR_POPUP)).isEmpty())
        assertTrue(menu.getChildren(popup(menu, data(), ActionPlaces.PROJECT_VIEW_POPUP)).isEmpty())
        val remote = data(LightVirtualFile("preview.yaml"))
        assertTrue(menu.getChildren(popup(menu, remote, ActionPlaces.PROJECT_VIEW_POPUP)).isEmpty())
    }

    fun testFirstNativeMenuOpeningShowsDisabledLoadingStatusThenTheRealProjectActions() =
        withMenuStudio { studio, folder ->
            val menu = menu()
            val event =
                popup(
                    menu,
                    data(folder, IntellijInventoryNode(studio.workspace.id, studio)),
                    ActionPlaces.PROJECT_VIEW_POPUP,
                )
            val loading = menu.getChildren(event).single()
            assertEquals("Checking Sarga actions…", loading.templatePresentation.text)
            val status = popup(loading, event.dataContext, event.place)
            loading.update(status)
            assertFalse(status.presentation.isEnabled)
            loading.actionPerformed(status)
            val items = awaitActions(menu, event, "View Results")
            assertFalse(items.any { it.templatePresentation.text == loading.templatePresentation.text })
            assertTrue(items.any { it.templatePresentation.text == "View Storyboards" })
        }

    fun testProjectRootResultsOpenTheWholeStudioWithoutAskingForOneOfItsTwoTargets() =
        withMenuStudio { studio, folder ->
            val data = data(folder, IntellijInventoryNode(studio.workspace.id, studio))
            val action = awaitAction(data, "View Results")
            withWindow { window ->
                fire(action, data)
                val report = details(window, "Sarga Project Results")
                assertTrue(report.contains("Sarga returned no results for this selection."))
                assertEquals(2, studio.targets.size)
            }
        }

    fun testProjectRootStoryboardActionOpensAnEmptyWorkspaceGalleryWithoutChoosingATarget() =
        withMenuStudio { studio, folder ->
            val data = data(folder, IntellijInventoryNode(studio.workspace.id, studio))
            val action = awaitAction(data, "View Storyboards")
            withWindow { window ->
                fire(action, data)
                val report = details(window, "Sarga Storyboards")
                assertTrue(report.contains(studio.workspace.root.toASCIIString()))
                assertTrue(report.contains("Sarga reported no storyboards for this selection."))
            }
        }

    fun testInvokingAnActionRemovedFromTheCurrentMenuKeepsTheWorkspaceUntouched() =
        withMenuStudio { studio, folder ->
            val selection =
                IntellijActionAnchor(folder, IntellijInventoryNode(studio.workspace.id, studio), studio.workspace)
            val failure =
                interact {
                    runCatching {
                        project.service<IntellijMenuContext>().invoke(selection, "project.retired-menu-command")
                    }.exceptionOrNull()
                }
            assertEquals("The selected Sarga action is no longer available.", failure?.message)
            assertEquals(studio, interact { requests.read { it.currentProject(studio.workspace) } })
        }

    fun testMultiTargetInspectionUsesTheSelectedSdkTargetAndCanDeclineEvidenceOpening() =
        withMenuStudio { studio, folder ->
            val smoke = studio.targets.single { it.ref.target == "smoke" }.ref
            val data = data(folder, IntellijInventoryNode(studio.workspace.id, studio))
            val action = awaitAction(data, "Inspect Target")
            select("Inspect Target") { options -> options.single { it.contains("${smoke.module} · ${smoke.target}") } }
            select("Open Sarga Target Evidence", exit = DialogWrapper.CANCEL_EXIT_CODE) { options ->
                options.single { it == "Project declaration" }
            }
            withWindow { window ->
                fire(action, data)
                val report = details(window, "Sarga target · smoke")
                assertTrue(report.contains("${smoke.module} · ${smoke.target}"))
                assertTrue(report.contains("SDK · ${smoke.sdk}"))
                assertFalse(report.lines().any { it == "${smoke.module} · main" })
            }
        }

    fun testCancellingTheMultiTargetInspectionPreservesTheCurrentToolWindowSelection() =
        withMenuStudio { studio, folder ->
            val data = data(folder, IntellijInventoryNode(studio.workspace.id, studio))
            val action = awaitAction(data, "Inspect Target")
            val reviewed = CompletableDeferred<List<String>>()
            select("Inspect Target", exit = DialogWrapper.CANCEL_EXIT_CODE) { options ->
                options.first().also { reviewed.complete(options) }
            }
            withWindow { window ->
                val views = project.service<IntellijEvidenceViews>()
                interact { views.show("Previous Sarga Report", "Previous project selection") }
                val previous = window.contentManager.selectedContent
                fire(action, data)
                val options = interact { reviewed.await() }
                assertEquals(2, options.size)
                assertTrue(options.any { it.contains(" · main") })
                assertTrue(options.any { it.contains(" · smoke") })
                assertSame(previous, window.contentManager.selectedContent)
            }
        }

    fun testRegisteredInspectTargetActionUsesTheExplicitInventoryTargetOverTheFolder() =
        withMenuStudio { studio, folder ->
            val smoke = studio.targets.single { it.ref.target == "smoke" }.ref
            val data = data(folder, IntellijInventoryNode(smoke.target, studio, target = smoke))
            val inspect = checkNotNull(ActionManager.getInstance().getAction("Sarga.InspectTarget"))
            select("Open Sarga Target Evidence", exit = DialogWrapper.CANCEL_EXIT_CODE) { options ->
                options.single { it == "Project declaration" }
            }
            withWindow { window ->
                fire(inspect, data)
                val report = details(window, "Sarga target · smoke")
                assertTrue(report.contains("${smoke.module} · smoke"))
                assertFalse(report.lines().any { it == "${smoke.module} · main" })
            }
        }

    fun testPipelineDefinitionMenuInspectsTheExactSavedYamlFromTheNativeAction() =
        withDefinition { file, original ->
            val data = data(file)
            val action = awaitAction(data, "Pipeline Definition Actions")
            select("Saved Pipeline Definition") { options -> options.single { it == "Inspect Definition" } }
            withWindow { window ->
                fire(action, data)
                assertEquals(original, details(window, "Sarga Pipeline Definition"))
                assertEquals(original, Files.readString(file.toNioPath()))
            }
        }

    fun testPipelineDefinitionMenuValidatesTheExactSavedYamlWithoutRunningThePipeline() =
        withDefinition { file, original ->
            val data = data(file)
            val action = awaitAction(data, "Pipeline Definition Actions")
            select("Saved Pipeline Definition") { options -> options.single { it == "Validate Definition" } }
            withWindow { window ->
                fire(action, data)
                val report = details(window, "Sarga Pipeline Validation")
                assertTrue(report.contains(file.toNioPath().toUri().toString()))
                assertTrue(report.contains("Definition valid."))
                assertEquals(original, Files.readString(file.toNioPath()))
                assertFalse(Files.exists(file.toNioPath().parent.resolve(".sarga-local")))
            }
        }

    fun testCancelledPipelineDefinitionPickerLeavesTheSavedDefinitionAndExistingViewUntouched() =
        withDefinition { file, original ->
            val data = data(file)
            val action = awaitAction(data, "Pipeline Definition Actions")
            val offered = CompletableDeferred<List<String>>()
            select("Saved Pipeline Definition", exit = DialogWrapper.CANCEL_EXIT_CODE) { options ->
                options.single { it == "Inspect Definition" }.also { offered.complete(options) }
            }
            withWindow { window ->
                interact {
                    project.service<IntellijEvidenceViews>().show(
                        "Previous Pipeline",
                        "Previously verified definition",
                    )
                }
                val before = window.contentManager.selectedContent
                fire(action, data)
                val actions = interact { offered.await() }
                assertTrue(actions.containsAll(listOf("Inspect Definition", "Validate Definition", "Convert Pipeline")))
                assertSame(before, window.contentManager.selectedContent)
                assertEquals(original, Files.readString(file.toNioPath()))
            }
        }

    fun testUnsavedPipelineDefinitionIsReportedByTheNativeMenuWithoutConvertingIt() =
        withDefinition { file, original ->
            val document = checkNotNull(FileDocumentManager.getInstance().getDocument(file))
            val data = data(file)
            val action = awaitAction(data, "Pipeline Definition Actions")
            WriteCommandAction.runWriteCommandAction(project) { document.insertString(0, "# local unsaved review\n") }
            try {
                assertEquals("Save the pipeline definition before opening its actions.", dialogFrom(action, data))
                assertEquals(original, Files.readString(file.toNioPath()))
            } finally {
                FileDocumentManager.getInstance().reloadFromDisk(document)
            }
        }

    fun testSavedStoryboardFileActionOpensItsExactAuthoredBoardFromTheProjectMenu() =
        withArrivalSource { board, file ->
            val data = data(file)
            val menu = menu()
            val action =
                menu
                    .getChildren(popup(menu, data, ActionPlaces.PROJECT_VIEW_POPUP))
                    .first { it.templatePresentation.text == "Open This Storyboard" }
            withWindow { window ->
                fire(action, data)
                val report = details(window, board.title)
                assertTrue(report.contains(board.revision))
                assertTrue(report.contains(board.title))
            }
        }

    fun testUnsavedStoryboardFileActionReportsTheEditAndPreservesTheSourceReceipt() =
        withArrivalSource { board, file ->
            val original = Files.readString(file.toNioPath())
            val document = checkNotNull(FileDocumentManager.getInstance().getDocument(file))
            val data = data(file)
            val menu = menu()
            val action =
                menu
                    .getChildren(popup(menu, data, ActionPlaces.PROJECT_VIEW_POPUP))
                    .first { it.templatePresentation.text == "Open This Storyboard" }
            WriteCommandAction.runWriteCommandAction(project) { document.insertString(0, " ") }
            try {
                assertEquals("Save the storyboard source before opening its board.", dialogFrom(action, data))
                assertEquals(original, Files.readString(file.toNioPath()))
                assertEquals(board.sdkIdentity?.sourceDigest, runSourceDigest(original))
            } finally {
                FileDocumentManager.getInstance().reloadFromDisk(document)
            }
        }

    fun testInvalidSavedYamlShowsTheNativeValidationDiagnosticInsteadOfInspectingABuild() =
        withDefinition { file, _ ->
            val broken = Files.writeString(file.toNioPath().resolveSibling("invalid.yaml"), "pipeline: [broken\n")
            val local = checkNotNull(VfsUtil.findFile(broken, true))
            withWindow { window ->
                val data = data(local)
                val run = awaitAction(data, "Pipeline Definition Actions")
                select("Saved Pipeline Definition") { options -> options.single { it == "Validate Definition" } }
                fire(run, data)
                val report = details(window, "Sarga Pipeline Validation")
                assertTrue(report.contains(broken.toUri().toString()))
                assertFalse(report.contains("Definition valid."))
                assertTrue(
                    report.lines().any {
                        it.contains("PIPELINE", ignoreCase = true) ||
                            it.contains("YAML", ignoreCase = true)
                    },
                )
                assertEquals("pipeline: [broken\n", Files.readString(broken))
            }
        }

    fun testPipelineConversionCanCancelBeforeSelectingAnOutputPath() =
        withDefinition { file, original ->
            val data = data(file)
            val action = awaitAction(data, "Pipeline Definition Actions")
            val asked = CompletableDeferred<String>()
            val input =
                TestDialogManager.setTestInputDialog { prompt ->
                    asked.complete(prompt)
                    null
                }
            try {
                select("Saved Pipeline Definition") { options -> options.single { it == "Convert Pipeline" } }
                select("Convert Pipeline") { options -> options.single { it == "sarga" } }
                fire(action, data)
                assertEquals("Enter an absolute path for the converted definition.", interact { asked.await() })
                assertFalse(Files.exists(file.toNioPath().resolveSibling("preview-converted.sarga")))
                assertEquals(original, Files.readString(file.toNioPath()))
            } finally {
                TestDialogManager.setTestInputDialog(input)
            }
        }

    fun testPipelineConversionRejectsRelativeOutputBeforeAnyApproval() =
        withDefinition { file, original ->
            withConversionPath("preview-converted.sarga") {
                val failure = conversionFailure(file)
                assertEquals("Choose an absolute conversion output path.", failure)
            }
            assertEquals(original, Files.readString(file.toNioPath()))
        }

    fun testPipelineConversionRejectsADirectoryAsItsOutput() =
        withDefinition { file, original ->
            val folder = Files.createDirectory(file.toNioPath().resolveSibling("existing.sarga"))
            withConversionPath(folder.toString()) {
                assertEquals("Choose a regular file for the conversion output.", conversionFailure(file))
            }
            assertTrue(Files.isDirectory(folder))
            assertEquals(original, Files.readString(file.toNioPath()))
        }

    fun testPipelineConversionRejectsASymbolicLinkWithoutChangingItsDestination() =
        withDefinition { file, original ->
            val existing =
                Files.writeString(
                    file.toNioPath().resolveSibling("original.sarga"),
                    "// previous saved conversion",
                )
            val link = Files.createSymbolicLink(existing.resolveSibling("linked.sarga"), existing)
            withConversionPath(link.toString()) {
                assertEquals("Choose a regular file for the conversion output.", conversionFailure(file))
            }
            assertTrue(Files.isSymbolicLink(link))
            assertEquals("// previous saved conversion", Files.readString(existing))
            assertEquals(original, Files.readString(file.toNioPath()))
        }

    fun testDeclinedConversionReplacementShowsTheExistingOutputAndPreservesIt() =
        withDefinition { file, original ->
            val output =
                Files.writeString(
                    file.toNioPath().resolveSibling("preview-converted.sarga"),
                    "// existing Sarga conversion",
                )
            val prompts = mutableListOf<String>()
            withConversionPath(output.toString(), review = { prompt ->
                prompts += prompt
                Messages.NO
            }) {
                assertNull(conversionFailure(file))
            }
            val lines = prompts.single().lines()
            assertEquals("Replace the saved conversion output?", lines.first())
            assertTrue(lines.contains("Output · ${output.toUri()}"))
            assertTrue(lines.contains("Source SHA-256 · ${runSourceDigest(original)}"))
            assertEquals("// existing Sarga conversion", Files.readString(output))
            assertEquals(original, Files.readString(file.toNioPath()))
        }

    fun testOutputChangeDuringConversionApprovalIsRejectedBeforeTheSdkCanOverwriteIt() =
        withDefinition { file, original ->
            val output =
                Files.writeString(
                    file.toNioPath().resolveSibling("preview-converted.sarga"),
                    "// prior conversion",
                )
            withConversionPath(output.toString(), review = { prompt ->
                assertTrue(prompt.startsWith("Replace the saved conversion output?"))
                Files.writeString(output, "// edited while the confirmation was visible")
                Messages.YES
            }) {
                assertEquals(
                    "The conversion destination changed during review. Select it again.",
                    conversionFailure(file),
                )
            }
            assertEquals("// edited while the confirmation was visible", Files.readString(output))
            assertEquals(original, Files.readString(file.toNioPath()))
        }

    fun testCreatingTheOutputDuringApprovalDoesNotSilentlyTurnConversionIntoReplacement() =
        withDefinition { file, original ->
            val output = file.toNioPath().resolveSibling("preview-converted.sarga")
            withConversionPath(output.toString(), review = { prompt ->
                assertTrue(prompt.startsWith("Convert this saved pipeline definition?"))
                Files.writeString(output, "// another editor saved here first")
                Messages.YES
            }) {
                assertEquals(
                    "The conversion destination changed during review. Select it again.",
                    conversionFailure(file),
                )
            }
            assertEquals("// another editor saved here first", Files.readString(output))
            assertEquals(original, Files.readString(file.toNioPath()))
        }

    fun testDefinitionInspectionCannotReuseASavedDigestAfterTheSourceChanges() =
        withDefinition { file, original ->
            val query = definitionQuery(file)
            val path = file.toNioPath()
            val changed = original + "\n# newer definition\n"
            Files.writeString(path, changed)
            try {
                val observed =
                    interact {
                        runCatching {
                            IntellijPipelineDefinitions(
                                requests,
                                project.service(),
                            ).inspect(query)
                        }.exceptionOrNull()
                    }
                val problem = checkNotNull(observed?.message)
                assertTrue(
                    problem,
                    problem.contains("digest", ignoreCase = true) || problem.contains("changed", ignoreCase = true),
                )
                assertEquals(changed, Files.readString(path))
            } finally {
                Files.writeString(path, original)
            }
        }

    private fun definitionQuery(file: VirtualFile): IntellijPipelineSourceQuery =
        interact {
            val root = file.toNioPath().parent.toUri()
            val workspace = requests.read { it.openProject(OpenProject(root)) }.workspace
            IntellijPipelineSourceQuery(workspace, IntellijPipelineDefinitions.savedSource(file))
        }

    private fun conversionFailure(file: VirtualFile): String? {
        val query = definitionQuery(file)
        return interact {
            runCatching {
                IntellijPipelineDefinitions(requests, project.service()).convert(query, PipelineSourceFormat.SARGA)
            }.exceptionOrNull()?.message
        }
    }

    private fun withConversionPath(
        output: String,
        review: (String) -> Int = { error("Unavailable output requested approval: $it") },
        exercise: () -> Unit,
    ) {
        val input = TestDialogManager.setTestInputDialog { output }
        val approve = TestDialogManager.setTestDialog(review)
        try {
            exercise()
        } finally {
            TestDialogManager.setTestDialog(approve)
            TestDialogManager.setTestInputDialog(input)
        }
    }

    private fun menu() = ActionManager.getInstance().getAction("Sarga.ProjectActions") as SargaContextMenu

    private fun data(
        file: VirtualFile? = null,
        node: IntellijInventoryNode? = null,
    ): DataContext {
        val builder = SimpleDataContext.builder().add(CommonDataKeys.PROJECT, project)
        if (file != null) builder.add(CommonDataKeys.VIRTUAL_FILE, file)
        if (node != null) builder.add(inventoryNodeKey, node)
        return builder.build()
    }

    private fun fire(
        action: AnAction,
        data: DataContext,
    ) {
        val event = popup(action, data, ActionPlaces.PROJECT_VIEW_POPUP)
        action.update(event)
        assertTrue("${event.presentation.text} must be available", event.presentation.isEnabled)
        action.actionPerformed(event)
    }

    private fun dialogFrom(
        action: AnAction,
        data: DataContext,
    ): String {
        val observed = CompletableDeferred<String>()
        val previous =
            TestDialogManager.setTestDialog { text ->
                observed.complete(text)
                Messages.NO
            }
        try {
            fire(action, data)
            return interact { withTimeout(12_000) { observed.await() } }
        } finally {
            TestDialogManager.setTestDialog(previous)
        }
    }

    private fun awaitAction(
        data: DataContext,
        label: String,
    ): AnAction {
        val menu = menu()
        return awaitActions(menu, popup(menu, data, ActionPlaces.PROJECT_VIEW_POPUP), label)
            .first { it.templatePresentation.text == label }
    }

    private fun withWindow(exercise: (ToolWindow) -> Unit) {
        val windows = ToolWindowManager.getInstance(project)
        val current = windows.getToolWindow("Sarga")
        val window = current ?: windows.registerToolWindow("Sarga") { canCloseContent = true }
        try {
            exercise(window)
        } finally {
            if (current == null) windows.unregisterToolWindow("Sarga")
        }
    }

    private fun details(
        window: ToolWindow,
        heading: String,
    ): String =
        interact {
            withTimeout(16_000) {
                var text: String? = null
                while (text == null) {
                    text =
                        withContext(Dispatchers.EDT) {
                            val content = window.contentManager.selectedContent?.takeIf { it.displayName == heading }
                            content?.let { UIUtil.findComponentOfType(it.component, JBTextArea::class.java)?.text }
                        }
                    if (text == null) delay(25)
                }
                checkNotNull(text)
            }
        }

    private fun withMenuStudio(exercise: (ProjectSnapshot, VirtualFile) -> Unit) {
        val scratch = Files.createTempDirectory("sarga-intellij-native-menu-").toRealPath()
        try {
            val studio = interact { seedPreviewStudio(requests, scratch) }
            val folder = checkNotNull(VfsUtil.findFile(Path.of(studio.workspace.root), true))
            exercise(studio, folder)
        } finally {
            scratch.toFile().deleteRecursively()
        }
    }

    private fun withDefinition(exercise: (VirtualFile, String) -> Unit) {
        val source = environmentPath("SARGA_INTELLIJ_CREATIVE_EVIDENCE").resolve("acting-preview")
        val scratch = Files.createTempDirectory("sarga-intellij-native-definition-").toRealPath()
        try {
            Files.copy(source.resolve("sarga.build.json"), scratch.resolve("sarga.build.json"))
            val yaml = Files.copy(source.resolve("preview.yaml"), scratch.resolve("preview.yaml"))
            exercise(checkNotNull(VfsUtil.findFile(yaml, true)), Files.readString(yaml))
        } finally {
            scratch.toFile().deleteRecursively()
        }
    }

    private fun withArrivalSource(exercise: (StoryboardView, VirtualFile) -> Unit) {
        val evidence = environmentPath("SARGA_INTELLIJ_STORYBOARD_EVIDENCE")
        val archived = JsonParser.parseString(Files.readString(evidence.resolve("arrival-project.json"))).asJsonObject
        val workspace = decode<ProjectSnapshot>(archived.get("value")).workspace
        val snapshot = interact { requests.read { it.openProject(OpenProject(workspace.root)) } }
        val board =
            interact { requests.projectStoryboards(IntellijProjectViewQuery(snapshot.workspace)) }.items.single {
                it.title ==
                    "Arrival"
            }
        val source = Path.of(checkNotNull(board.sdkIdentity?.source))
        VfsRootAccess.allowRootAccess(testRootDisposable, Path.of(snapshot.workspace.root).toString())
        project.service<IntellijAdapter>().projectChanged(ProjectChange(snapshot.workspace.root, snapshot, false))
        UIUtil.dispatchAllInvocationEvents()
        exercise(board, checkNotNull(VfsUtil.findFile(source, true)))
    }

    private fun popup(
        action: AnAction,
        data: DataContext,
        place: String,
    ): AnActionEvent =
        AnActionEvent.createEvent(action, data, action.templatePresentation.clone(), place, ActionUiKind.POPUP, null)

    private fun awaitActions(
        menu: SargaContextMenu,
        event: AnActionEvent,
        expected: String,
    ): Array<AnAction> =
        interact {
            withTimeout(20_000) {
                var offered = withContext(Dispatchers.EDT) { menu.getChildren(event) }
                while (offered.none { it.templatePresentation.text == expected }) {
                    delay(30)
                    offered = withContext(Dispatchers.EDT) { menu.getChildren(event) }
                }
                offered
            }
        }
}
