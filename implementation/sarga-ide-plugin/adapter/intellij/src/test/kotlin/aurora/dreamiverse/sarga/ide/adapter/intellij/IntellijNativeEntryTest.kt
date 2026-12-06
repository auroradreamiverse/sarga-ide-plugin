package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Range
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceSpan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import com.intellij.codeInsight.daemon.LineMarkerInfo
import com.intellij.execution.Location
import com.intellij.execution.PsiLocation
import com.intellij.execution.RunManager
import com.intellij.execution.actions.ConfigurationContext
import com.intellij.execution.executors.DefaultDebugExecutor
import com.intellij.execution.executors.DefaultRunExecutor
import com.intellij.execution.runners.ProgramRunner
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.impl.SimpleDataContext
import com.intellij.openapi.application.EDT
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.EditorFactory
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
import com.intellij.psi.PsiManager
import com.intellij.util.ui.UIUtil
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.jdom.Element
import java.awt.GraphicsEnvironment
import java.awt.event.MouseEvent
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path

internal class IntellijNativeEntryTest : IntellijSdkPlatformTestCase() {
    fun testGutterAndNativeRunnerBindTheSdkAuthoredCourseEntry() =
        withCourse { _, file, editor ->
            val entries = awaitEntries(file, editor)
            val offered = entries.single { !it.debug && it.entry.entry == ":course-play" }
            assertTrue(
                entries.any { it.debug && it.entry.entry == ":course-play" && it.entry.role == offered.entry.role },
            )
            assertNotNull(offered.entry.role)
            val offset = checkNotNull(offered.entry.source).range.start
            editor.caretModel.moveToOffset(offset)
            val psi = checkNotNull(PsiManager.getInstance(project).findFile(file))
            val provider = IntellijRunLineMarkers()
            val icons = ArrayList<LineMarkerInfo<*>>()
            provider.collectSlowLineMarkers(listOf(psi), icons)
            assertTrue(icons.any { it.startOffset == offset && it.lineMarkerTooltip == "Run or Debug Sarga Entry" })
            val context =
                ConfigurationContext.getFromContext(
                    SimpleDataContext
                        .builder()
                        .add(CommonDataKeys.PROJECT, project)
                        .add(CommonDataKeys.PSI_ELEMENT, checkNotNull(psi.findElementAt(offset)))
                        .add(CommonDataKeys.VIRTUAL_FILE, file)
                        .add(CommonDataKeys.EDITOR, editor)
                        .build(),
                )
            val result = checkNotNull(SargaRunConfigurationProducer().createConfigurationFromContext(context))
            val configuration = result.configurationSettings.configuration as SargaRunConfiguration
            assertEquals(
                offered.entry.source,
                configuration.options
                    .selection()
                    .binding
                    ?.source,
            )
            assertEquals(offered.entry.role, configuration.options.role)
            assertTrue(ProgramRunner.getRunner(DefaultRunExecutor.EXECUTOR_ID, configuration) is SargaProgramRunner)
            assertTrue(ProgramRunner.getRunner(DefaultDebugExecutor.EXECUTOR_ID, configuration) is SargaProgramRunner)
        }

    fun testRunGutterPickerKeepsBothSdkActionsAndCancelsBeforeConfiguringEither() =
        withCourse { _, file, editor ->
            val entries = awaitEntries(file, editor)
            val owner = entries.first { it.entry.entry == ":course-play" }
            val label = "Run or Debug Sarga Entry"
            val marker = courseMarker(file, checkNotNull(owner.entry.source).range.start)
            val observed = CompletableDeferred<List<String>>()
            select(label, exit = DialogWrapper.CANCEL_EXIT_CODE) { labels ->
                observed.complete(labels)
                labels.first()
            }
            val settingsBefore = RunManager.getInstance(project).allSettings.toSet()
            clickMarker(marker, editor)
            val labels = interact { observed.await() }
            for (entry in entries.filter { it.entry.source?.range == owner.entry.source?.range }) {
                assertTrue(labels.contains(entry.label))
            }
            assertEquals(settingsBefore, RunManager.getInstance(project).allSettings.toSet())
        }

    fun testRunGutterReportsAnEditedSourceBeforeOfferingAStoredNativeEntry() =
        withCourse { _, file, editor ->
            val entry = awaitEntries(file, editor).first { it.entry.entry == ":course-play" }
            val marker = courseMarker(file, checkNotNull(entry.entry.source).range.start)
            WriteCommandAction.runWriteCommandAction(
                project,
            ) { editor.document.insertString(0, "// Unsaved entry move\n") }
            val warning = CompletableDeferred<String>()
            val previous =
                TestDialogManager.setTestDialog { detail ->
                    warning.complete(detail)
                    0
                }
            try {
                clickMarker(marker, editor)
                assertEquals("Select the current Sarga entry in the editor.", interact { warning.await() })
            } finally {
                TestDialogManager.setTestDialog(previous)
            }
        }

    fun testNativeGutterNeverReportsAnImmediateFastMarkerOrOneWithoutAnEditorElement() =
        withCourse { _, file, _ ->
            val provider = IntellijRunLineMarkers()
            val source = checkNotNull(PsiManager.getInstance(project).findFile(file))
            val result = ArrayList<LineMarkerInfo<*>>()
            assertNull(provider.getLineMarkerInfo(source))
            provider.collectSlowLineMarkers(emptyList(), result)
            assertEmpty(result)
        }

    fun testClickingTheRunGutterCreatesAnExactNativeConfigurationAndCanDismissItsDestination() =
        withCourse { snapshot, file, editor ->
            exerciseGutterRun(snapshot, file, editor, debug = false)
        }

    fun testClickingTheDebugGutterUsesTheNativeDebugRunnerAndCanDismissItsDestination() =
        withCourse { snapshot, file, editor ->
            exerciseGutterRun(snapshot, file, editor, debug = true)
        }

    fun testSourceMenuCreatesAnExactNativeConfigurationBeforeItOffersAnyBuild() =
        withCourse { snapshot, file, editor ->
            val owner = snapshot.targets.single { it.ref.target == "course" }.ref
            val offered = awaitEntries(file, editor).single { !it.debug && it.entry.entry == ":course-play" }.entry
            val pin = checkNotNull(offered.source)
            val source = IntellijActionSource(editor.document, editor.document.modificationStamp, pin.range)
            val anchor = IntellijActionAnchor(file, null, owner.workspace, source)
            val selection = interact { requests.actionSource(file, source) }
            val context =
                interact {
                    requests.actionContext(
                        IntellijActionSelection(IntellijActionSubject(source = selection), owner.workspace),
                    )
                }
            val choice =
                context.actions
                    .single { it.id == "game.run" }
                    .candidates
                    .single { it.entryId == offered.entry }
            observeDestinationCancellation(snapshot, owner) {
                val started =
                    interact {
                        project.service<IntellijNativeEntries>().startFromContext(
                            context.scope,
                            IntellijExecutionAction.RUN_GAME,
                            choice.copy(destination = null),
                            anchor,
                        )
                    }
                assertTrue(started)
            }
            val saved = nativeSelectedRun()
            assertEquals(pin, saved.binding?.source)
            assertEquals(owner.target, saved.target)
            assertEquals(choice.role, saved.role)
        }

    fun testPreselectedDestinationFromTheSdkStaysInTheTemporaryRunConfiguration() =
        withCourse(publishedReceipts = true) { snapshot, _, _ ->
            val owner = snapshot.targets.single { it.ref.target == "course" }.ref
            val context =
                interact {
                    requests.actionContext(
                        IntellijActionSelection(IntellijActionSubject(target = owner), owner.workspace),
                    )
                }
            val candidate =
                context.actions.single { it.id == "game.run" }.candidates.single {
                    it.entryId ==
                        ":course-play"
                }
            val destination =
                checkNotNull(
                    interact {
                        IntellijRunSelection(
                            requests,
                        ).prepareEntry(owner, candidate, "desktop-packaged", debug = false)
                    },
                ).destination
            val choice = candidate.copy(destination = destination)
            val published =
                interact {
                    readSavedArtefacts(
                        requests,
                        owner,
                    )
                }.filter { it.isAvailable() }.map { it.ref }.toSet()
            val receipt = published.first { it.receiptId != null && it.launch == null }
            val dismissed = CompletableDeferred<Unit>()
            val arguments = CompletableDeferred<String>()
            val input =
                TestDialogManager.setTestInputDialog { prompt ->
                    arguments.complete(prompt)
                    "[]"
                }
            select("Sarga Build Input · project", exit = DialogWrapper.CANCEL_EXIT_CODE) { labels ->
                labels.single { it.startsWith("${receipt.receiptId} ·") }.also { dismissed.complete(Unit) }
            }
            val approve =
                TestDialogManager.setTestDialog {
                    error("Cancelling the exact project input must not ask for approval: $it")
                }
            try {
                assertTrue(
                    interact {
                        project.service<IntellijNativeEntries>().startFromContext(
                            context.scope,
                            IntellijExecutionAction.RUN_GAME,
                            choice,
                            IntellijActionAnchor(null, null, owner.workspace),
                        )
                    },
                )
                interact { withTimeout(15_000) { dismissed.await() } }
                assertEquals("Enter a JSON array of strings.", interact { arguments.await() })
                val saved = nativeSelectedRun()
                assertEquals(destination.id, saved.destination)
                assertEquals(owner.module, saved.module)
                assertEquals(choice.entryId, saved.entry)
                assertEquals(
                    published,
                    interact {
                        readSavedArtefacts(requests, owner)
                    }.filter { it.isAvailable() }.map { it.ref }.toSet(),
                )
            } finally {
                TestDialogManager.setTestDialog(approve)
                TestDialogManager.setTestInputDialog(input)
            }
        }

    fun testSourceLookupRejectsADeletedAuthoredFileBeforeStartingANativeConfiguration() =
        withCourse { snapshot, file, _ ->
            val owner = snapshot.targets.single { it.ref.target == "course" }.ref
            val absent = Path.of(file.path).resolveSibling("Removed.sarga").toUri()
            val scope =
                IntellijActionScope(owner.workspace, absent, SourceSpan(absent, 1, Range(0, 0)), owner.module, owner)
            val before = RunManager.getInstance(project).allSettings.toSet()
            val failure =
                interact {
                    runCatching {
                        project.service<IntellijNativeEntries>().startFromContext(
                            scope,
                            IntellijExecutionAction.RUN_GAME,
                            entryChoice(owner),
                            IntellijActionAnchor(null, null, owner.workspace),
                        )
                    }.exceptionOrNull()
                }
            assertEquals("The saved Sarga source or workspace is unavailable.", failure?.message)
            assertEquals(before, RunManager.getInstance(project).allSettings.toSet())
        }

    private fun exerciseGutterRun(
        snapshot: ProjectSnapshot,
        file: VirtualFile,
        editor: Editor,
        debug: Boolean,
    ) {
        val offered = awaitEntries(file, editor).single { it.debug == debug && it.entry.entry == ":course-play" }
        val owner = snapshot.targets.single { it.ref.target == offered.entry.target }.ref
        val label = "Run or Debug Sarga Entry"
        val marker = courseMarker(file, checkNotNull(offered.entry.source).range.start)
        select(label) { labels -> labels.single { it == offered.label } }
        observeDestinationCancellation(snapshot, owner) { clickMarker(marker, editor) }
        val saved = nativeSelectedRun()
        assertEquals(offered.entry, saved.binding)
        assertEquals(offered.entry.role, saved.role)
        assertEquals("", saved.destination)
    }

    private fun observeDestinationCancellation(
        snapshot: ProjectSnapshot,
        owner: TargetRef,
        start: () -> Unit,
    ) {
        val dismissed = CompletableDeferred<List<String>>()
        val previous = interact { readSavedArtefacts(requests, owner) }.map { it.ref }.toSet()
        select("Sarga Run Destination", exit = DialogWrapper.CANCEL_EXIT_CODE) { labels ->
            labels.first().also { dismissed.complete(labels) }
        }
        val feedback =
            TestDialogManager.setTestDialog { prompt ->
                dismissed.completeExceptionally(IllegalStateException(prompt))
                Messages.NO
            }
        try {
            start()
            val destinations = interact { withTimeout(18_000) { dismissed.await() } }
            assertTrue(destinations.first().startsWith("desktop-packaged ·"))
            assertEquals(snapshot.workspace, owner.workspace)
            assertEquals(previous, interact { readSavedArtefacts(requests, owner) }.map { it.ref }.toSet())
        } finally {
            TestDialogManager.setTestDialog(feedback)
        }
    }

    private fun nativeSelectedRun(): ConfiguredRun =
        (checkNotNull(RunManager.getInstance(project).selectedConfiguration).configuration as SargaRunConfiguration)
            .options
            .selection()

    private fun courseMarker(
        file: VirtualFile,
        offset: Int,
    ): LineMarkerInfo<*> {
        val source = checkNotNull(PsiManager.getInstance(project).findFile(file))
        val markers = ArrayList<LineMarkerInfo<*>>()
        IntellijRunLineMarkers().collectSlowLineMarkers(listOf(source), markers)
        return markers.single { it.startOffset == offset }
    }

    private fun clickMarker(
        marker: LineMarkerInfo<*>,
        editor: Editor,
    ) {
        val element = checkNotNull(marker.element)
        val menu = checkNotNull(marker.navigationHandler)
        val event = MouseEvent(editor.contentComponent, MouseEvent.MOUSE_CLICKED, 1, 0, 0, 0, 1, false)
        @Suppress("UNCHECKED_CAST")
        (menu as com.intellij.codeInsight.daemon.GutterIconNavigationHandler<com.intellij.psi.PsiElement>).navigate(
            event,
            element,
        )
    }

    fun testNamedCourseConfigurationReopensExactSettingsAndReviewsAMovedEntryBeforeBuild() =
        withCourse { studio, file, editor ->
            val offered = awaitEntries(file, editor).single { it.debug && it.entry.entry == ":course-play" }.entry
            val pin = checkNotNull(offered.source)
            val target = studio.targets.single { it.ref.target == offered.target }.ref
            val prepared =
                interact {
                    val captured =
                        requests.actionSource(
                            file,
                            IntellijActionSource(editor.document, editor.document.modificationStamp, pin.range),
                        )
                    val subject = IntellijActionSelection(IntellijActionSubject(source = captured), target.workspace)
                    val context = requests.actionContext(subject)
                    val candidate =
                        context.actions.single { it.id == "game.debug" }.candidates.single {
                            it.entryId ==
                                offered.entry
                        }
                    checkNotNull(
                        IntellijRunSelection(
                            requests,
                        ).prepareEntry(target, candidate, "desktop-packaged", debug = true),
                    )
                }
            assertTrue(prepared.destination.acceptsArguments)
            val manager = RunManager.getInstance(project)
            val named = manager.createConfiguration("Course Desktop Review", SargaRunConfigurationType::class.java)
            val original = named.configuration as SargaRunConfiguration
            val inserted = "// Authored Course entry moved without changing the declaration.\n"
            val earlierText = inserted + editor.document.text
            val earlierRange =
                Range(
                    pin.range.start + inserted.length,
                    pin.range.end + inserted.length,
                )
            val earlierPin = IntellijRunSourcePin.from(pin.uri, earlierText, earlierRange)
            original.options.bind(offered.copy(source = earlierPin), prepared)
            original.options.argumentText = """["-log","-windowed"]"""
            original.options.debuggerStartup = DebugStartup.STOP_BEFORE_START.id
            manager.setTemporaryConfiguration(named)
            manager.makeStable(named)
            val xml = Element("configuration")
            original.writeExternal(xml)
            val other = manager.createConfiguration("Course Desktop Review", SargaRunConfigurationType::class.java)
            val reopened = other.configuration as SargaRunConfiguration
            reopened.readExternal(xml)
            val saved = reopened.options.selection()
            assertEquals(original.options.selection(), saved)
            assertEquals("desktop-packaged", saved.destination)
            assertEquals(prepared.inputs.role, saved.role)
            assertEquals(listOf("-log", "-windowed"), parseRunArguments(saved.argumentText))
            assertEquals(DebugStartup.STOP_BEFORE_START, saved.debugStartup)
            assertNull(parseRunArguments("""["-log",17]"""))
            val before = interact { readSavedArtefacts(requests, target) }.map { it.ref }.toSet()
            assertEquals(pin.range, earlierPin.restore(editor.document.text))
            val previous =
                TestDialogManager.setTestDialog { detail ->
                    assertTrue(detail.contains("Course Desktop Review"))
                    assertTrue(detail.contains("Source changed"))
                    assertTrue(detail.contains("desktop-packaged"))
                    Messages.NO
                }
            try {
                assertFalse(
                    interact {
                        project.service<IntellijNativeEntries>().execute(
                            reopened,
                            debug = true,
                            console = null,
                        )
                    },
                )
                WriteCommandAction.runWriteCommandAction(project) { editor.document.insertString(0, inserted) }
                FileDocumentManager.getInstance().saveDocument(editor.document)
                val failure =
                    interact {
                        runCatching {
                            project.service<IntellijNativeEntries>().execute(
                                reopened,
                                debug = true,
                                console = null,
                            )
                        }
                    }.exceptionOrNull()
                assertEquals(
                    "The SDK could not identify the same eligible entry. Select it again in the editor.",
                    failure?.message,
                )
            } finally {
                TestDialogManager.setTestDialog(previous)
                manager.removeConfiguration(named)
            }
            assertEquals(saved, reopened.options.selection())
            assertEquals(before, interact { readSavedArtefacts(requests, target) }.map { it.ref }.toSet())
        }

    fun testChangingTheSavedTargetCannotReuseTheOriginalEntryBinding() {
        val configuration = configured(courseReference(URI("file:///course/")))
        configuration.options.target = "dedicated-server"
        nativeFailure(
            "Select the current Sarga entry. The saved configuration belongs to a different target or declaration.",
            configuration,
        )
    }

    fun testChangingTheSavedEntryCannotReuseAnOtherwiseMatchingBinding() {
        val configuration = configured(courseReference(URI("file:///course/")))
        configuration.options.entry = ":other-entry"
        nativeFailure(
            "Select the current Sarga entry. The saved configuration belongs to a different target or declaration.",
            configuration,
        )
    }

    fun testSavedRunRejectsARemoteWorkspaceUriBeforeRequestingTheSdk() {
        val configuration = configured(courseReference(URI("sarga://projects/course")))
        nativeFailure("Select a local Sarga workspace or source file.", configuration)
    }

    fun testSavedRunExplainsWhenItsWorkspaceDirectoryNoLongerExists() {
        val directory = Files.createTempDirectory("sarga-intellij-removed-workspace-").toRealPath()
        val path = directory.toUri()
        Files.delete(directory)
        val configuration = configured(courseReference(path))
        nativeFailure("The saved Sarga source or workspace is unavailable.", configuration)
    }

    fun testSavedRunRejectsAnExistingWorkspaceOutsideTheOpenIntellijProject() {
        val directory = Files.createTempDirectory("sarga-intellij-unopened-workspace-").toRealPath()
        try {
            val configuration = configured(courseReference(directory.toUri()))
            nativeFailure("Open the IntelliJ project that owns this Sarga configuration.", configuration)
        } finally {
            Files.delete(directory)
        }
    }

    fun testSavedRunReportsWhenTheInstalledSdkNoLongerListsItsTarget() =
        withCourse { snapshot, _, _ ->
            val owner = snapshot.targets.single { it.ref.target == "course" }.ref
            val configuration = configured(courseReference(owner.workspace.root).copy(target = "retired-course"))
            nativeFailure("The saved Sarga target is no longer available.", configuration)
        }

    fun testSavedRunRejectsSourceFromOutsideItsOwningWorkspace() =
        withCourse { snapshot, _, _ ->
            val owner = snapshot.targets.single { it.ref.target == "course" }.ref
            val external = Files.createTempFile("sarga-intellij-other-project-", ".sarga").toRealPath()
            val source = """val entry = "outside-course""""
            Files.writeString(external, source)
            try {
                val pin = IntellijRunSourcePin.from(external.toUri(), source, Range(0, 0))
                val configuration =
                    configured(courseReference(owner.workspace.root).copy(module = owner.module, source = pin))
                nativeFailure("The authored entry no longer belongs to the saved Sarga project.", configuration)
            } finally {
                Files.delete(external)
            }
        }

    fun testSavedRunRequiresUnsavedAuthoredChangesToBeSavedBeforeReopening() =
        withCourse { snapshot, file, editor ->
            val owner = snapshot.targets.single { it.ref.target == "course" }.ref
            val uri = Path.of(file.path).toUri()
            val original = editor.document.text
            val pin = IntellijRunSourcePin.from(uri, original, Range(0, 0))
            val configuration =
                configured(courseReference(owner.workspace.root).copy(module = owner.module, source = pin))
            WriteCommandAction.runWriteCommandAction(project) { editor.document.insertString(0, "// unsaved change\n") }
            try {
                nativeFailure("Save the authored Sarga source first.", configuration)
                assertEquals(original, Files.readString(Path.of(uri)))
            } finally {
                WriteCommandAction.runWriteCommandAction(project) { editor.document.setText(original) }
            }
        }

    fun testSourceMenuRejectsAnUnsavedEntryBeforeCreatingARunConfiguration() =
        withCourse { snapshot, file, editor ->
            val owner = snapshot.targets.single { it.ref.target == "course" }.ref
            val uri = Path.of(file.path).toUri()
            val point = Range(0, 0)
            val manager = RunManager.getInstance(project)
            val configurations = manager.allSettings.toList()
            val original = editor.document.text
            WriteCommandAction.runWriteCommandAction(project) { editor.document.insertString(0, "// unsaved entry\n") }
            try {
                val source = IntellijActionSource(editor.document, editor.document.modificationStamp, point)
                val anchor = IntellijActionAnchor(file, null, owner.workspace, source)
                val scope = IntellijActionScope(owner.workspace, uri, SourceSpan(uri, 1, point), owner.module, owner)
                val result =
                    interact {
                        runCatching {
                            project.service<IntellijNativeEntries>().startFromContext(
                                scope,
                                IntellijExecutionAction.RUN_GAME,
                                entryChoice(owner),
                                anchor,
                            )
                        }.exceptionOrNull()
                    }
                assertEquals("Save the Sarga source before running or recording this entry.", result?.message)
                assertEquals(configurations, manager.allSettings.toList())
            } finally {
                WriteCommandAction.runWriteCommandAction(project) { editor.document.setText(original) }
            }
        }

    fun testAlreadyConfiguredCourseEntryMatchesOnlyItsPinnedSourceAndRole() =
        withCourse { _, file, editor ->
            val offered = awaitEntries(file, editor).single { !it.debug && it.entry.entry == ":course-play" }.entry
            val offset = checkNotNull(offered.source).range.start
            editor.caretModel.moveToOffset(offset)
            val context = sourceContext(file, offset, editor)
            val producer = SargaRunConfigurationProducer()
            val result = checkNotNull(producer.createConfigurationFromContext(context))
            val configuration = result.configurationSettings.configuration as SargaRunConfiguration
            val binding = checkNotNull(configuration.options.selection().binding)
            for (entry in listOf(
                binding,
                binding.copy(target = "retired-course"),
                binding.copy(module = ":other-project"),
                binding.copy(entry = ":alternate-entry"),
                binding.copy(family = IntellijEntryFamily.PLAN),
                binding.copy(root = URI("file:///other-sarga-workspace/")),
                binding.copy(source = null),
                binding.copy(source = offered.source.copy(uri = URI("file:///different/Course.sarga"))),
                binding.copy(source = offered.source.copy(range = Range(offset + 1, offset + 1))),
            )) {
                configuration.options.bind(entry)
                assertEquals(entry.label, entry == binding, producer.isConfigurationFromContext(configuration, context))
            }
            configuration.options.bind(binding)
            configuration.options.role = "retired-test-role"
            assertFalse(producer.isConfigurationFromContext(configuration, context))
            configuration.options.role = ""
            assertEquals("client", configuration.options.selection().role)
            assertFalse(producer.isConfigurationFromContext(configuration, context))
            configuration.options.entryBinding = null
            assertFalse(producer.isConfigurationFromContext(configuration, context))
        }

    fun testProjectViewCanReuseTheOneAuthoredEntryWithoutAnEditorDataKey() =
        withCourse { _, file, editor ->
            val offered = awaitEntries(file, editor).single { !it.debug && it.entry.entry == ":course-play" }.entry
            val pin = checkNotNull(offered.source)
            val producer = SargaRunConfigurationProducer()
            val context = sourceContext(file, pin.range.start)
            val result = checkNotNull(producer.createConfigurationFromContext(context))
            val configuration = result.configurationSettings.configuration as SargaRunConfiguration
            assertEquals(
                pin,
                configuration.options
                    .selection()
                    .binding
                    ?.source,
            )
            assertTrue(producer.isConfigurationFromContext(configuration, context))
            val unrelatedPsi = myFixture.addFileToProject("Notes.txt", "Course planning notes")
            val unrelated =
                ConfigurationContext.getFromContext(
                    SimpleDataContext
                        .builder()
                        .add(CommonDataKeys.PROJECT, project)
                        .add(CommonDataKeys.PSI_ELEMENT, unrelatedPsi)
                        .build(),
                )
            assertNull(producer.createConfigurationFromContext(unrelated))
            assertFalse(producer.isConfigurationFromContext(configuration, unrelated))
            val absent =
                ConfigurationContext.getFromContext(
                    SimpleDataContext.builder().add(CommonDataKeys.PROJECT, project).build(),
                )
            assertFalse(producer.isConfigurationFromContext(configuration, absent))
        }

    fun testAnUnrelatedEditorAndAnOffEntryCaretKeepOnlyTheSameSingleSdkChoice() =
        withCourse { _, file, editor ->
            val offered = awaitEntries(file, editor).single { !it.debug && it.entry.entry == ":course-play" }.entry
            val pin = checkNotNull(offered.source)
            val producer = SargaRunConfigurationProducer()
            val factory = EditorFactory.getInstance()
            val unrelated = factory.createEditor(factory.createDocument("Unrelated project file"), project)
            try {
                for (activeEditor in listOf(unrelated, editor)) {
                    editor.caretModel.moveToOffset(0)
                    val context = sourceContext(file, pin.range.start, activeEditor)
                    val result = checkNotNull(producer.createConfigurationFromContext(context))
                    val configuration = result.configurationSettings.configuration as SargaRunConfiguration
                    val selected = configuration.options.selection()
                    assertEquals(pin, selected.binding?.source)
                    assertEquals(offered.entry, selected.entry)
                    assertTrue(producer.isConfigurationFromContext(configuration, context))
                }
            } finally {
                factory.releaseEditor(unrelated)
            }
        }

    fun testContextualRunRejectsAnEditedAnchorBeforeFormingATemporaryConfiguration() =
        withCourse { snapshot, file, editor ->
            val owner = snapshot.targets.single { it.ref.target == "course" }.ref
            val uri = Path.of(file.path).toUri()
            val point = Range(0, 0)
            val anchor =
                IntellijActionAnchor(
                    file,
                    null,
                    owner.workspace,
                    IntellijActionSource(editor.document, editor.document.modificationStamp, point),
                )
            val scope = IntellijActionScope(owner.workspace, uri, SourceSpan(uri, 1, point), owner.module, owner)
            val before = RunManager.getInstance(project).allSettings.toSet()
            val original = editor.document.text
            WriteCommandAction.runWriteCommandAction(
                project,
            ) { editor.document.insertString(0, "// edited analysis selection\n") }
            try {
                val failure =
                    interact {
                        runCatching {
                            project.service<IntellijNativeEntries>().startFromContext(
                                scope,
                                IntellijExecutionAction.RUN_GAME,
                                entryChoice(owner),
                                anchor,
                            )
                        }.exceptionOrNull()
                    }
                assertEquals("Select the current Sarga entry in the editor.", failure?.message)
                assertEquals(before, RunManager.getInstance(project).allSettings.toSet())
            } finally {
                WriteCommandAction.runWriteCommandAction(project) { editor.document.setText(original) }
            }
        }

    fun testTargetActionsWithoutExactEntryIdentityNeverCreateConfigurations() =
        withCourse { snapshot, file, editor ->
            val owner = snapshot.targets.single { it.ref.target == "course" }.ref
            val uri = Path.of(file.path).toUri()
            val point = Range(0, 0)
            val anchor = IntellijActionAnchor(file, null, owner.workspace)
            val scope = IntellijActionScope(owner.workspace, uri, SourceSpan(uri, 1, point), owner.module, owner)
            val before = RunManager.getInstance(project).allSettings.toSet()
            val choice = entryChoice(owner)
            assertFalse(
                interact {
                    project.service<IntellijNativeEntries>().startFromContext(
                        scope,
                        IntellijExecutionAction.RUN_GAME,
                        choice.copy(entryId = null),
                        anchor,
                    )
                },
            )
            assertFalse(
                interact {
                    project.service<IntellijNativeEntries>().startFromContext(
                        scope.copy(source = null),
                        IntellijExecutionAction.RUN_GAME,
                        choice.copy(target = null),
                        anchor,
                    )
                },
            )
            assertFalse(
                interact {
                    project.service<IntellijNativeEntries>().startFromContext(
                        scope,
                        IntellijExecutionAction.RUN_GAME,
                        choice.copy(
                            target = null,
                            nativeEntryLocation = SourceSpan(uri, editor.document.modificationStamp, point),
                        ),
                        anchor,
                    )
                },
            )
            assertEquals(before, RunManager.getInstance(project).allSettings.toSet())
        }

    fun testUnsavedSourceEditAtLaunchApprovalStopsTheAuthoredRunBeforeSdkExecution() =
        withCourse(publishedReceipts = true) { studio, file, editor ->
            val offered = awaitEntries(file, editor).single { !it.debug && it.entry.entry == ":course-play" }.entry
            val pin = checkNotNull(offered.source)
            val target = studio.targets.single { it.ref.target == offered.target }.ref
            val prepared =
                interact {
                    val source =
                        requests.actionSource(
                            file,
                            IntellijActionSource(editor.document, editor.document.modificationStamp, pin.range),
                        )
                    val context =
                        requests.actionContext(
                            IntellijActionSelection(IntellijActionSubject(source = source), target.workspace),
                        )
                    val candidate =
                        context.actions.single { it.id == "game.run" }.candidates.single {
                            it.entryId ==
                                offered.entry
                        }
                    checkNotNull(
                        IntellijRunSelection(
                            requests,
                        ).prepareEntry(target, candidate, "desktop-packaged", debug = false),
                    )
                }
            val configuration = configured(offered)
            configuration.options.bind(offered, prepared)
            val prompts = mutableListOf<String>()
            val before = configuration.options.selection()
            val receipts = interact { readSavedArtefacts(requests, target) }.map { it.ref }.toSet()
            val exact = receipts.first { it.launch == null && it.receiptId != null }
            select("Sarga Build Input · project") { labels ->
                labels.single { it.startsWith("${exact.receiptId} ·") }
            }
            val previous =
                TestDialogManager.setTestDialog { detail ->
                    prompts += detail
                    if (detail.startsWith("Run this Sarga selection?")) {
                        WriteCommandAction.runWriteCommandAction(
                            project,
                        ) { editor.document.insertString(0, "// changed during approval\n") }
                    } else {
                        assertTrue(detail.contains("Destination · desktop-packaged"))
                    }
                    Messages.YES
                }
            try {
                val failure =
                    interact {
                        runCatching {
                            project.service<IntellijNativeEntries>().execute(
                                configuration,
                                debug = false,
                                console = null,
                            )
                        }.exceptionOrNull()
                    }
                assertEquals("The authored Sarga entry changed during review.", failure?.message)
                assertEquals(2, prompts.size)
                assertEquals(before, configuration.options.selection())
                assertEquals(receipts, interact { readSavedArtefacts(requests, target) }.map { it.ref }.toSet())
            } finally {
                TestDialogManager.setTestDialog(previous)
                FileDocumentManager.getInstance().reloadFromDisk(editor.document)
            }
        }

    private fun sourceContext(
        file: VirtualFile,
        offset: Int,
        editor: Editor? = null,
    ): ConfigurationContext {
        val psi = checkNotNull(PsiManager.getInstance(project).findFile(file))
        val data =
            SimpleDataContext
                .builder()
                .add(CommonDataKeys.PROJECT, project)
                .add(CommonDataKeys.PSI_ELEMENT, checkNotNull(psi.findElementAt(offset)))
                .add(CommonDataKeys.VIRTUAL_FILE, file)
        if (editor != null) data.add(CommonDataKeys.EDITOR, editor)
        return ConfigurationContext.getFromContext(data.build())
    }

    private fun nativeFailure(
        message: String,
        configuration: SargaRunConfiguration,
    ) {
        val failure =
            interact {
                runCatching {
                    project.service<IntellijNativeEntries>().execute(configuration, debug = true, console = null)
                }.exceptionOrNull()
            }
        assertEquals(message, failure?.message)
    }

    private fun configured(binding: IntellijRunEntry): SargaRunConfiguration {
        val settings =
            RunManager
                .getInstance(
                    project,
                ).createConfiguration("Saved Course", SargaRunConfigurationType::class.java)
        return (settings.configuration as SargaRunConfiguration).also { it.options.bind(binding) }
    }

    private fun courseReference(root: URI) =
        IntellijRunEntry(root, ":", "course", ":course-play", IntellijEntryFamily.GAME, "editor", null, null)

    private fun entryChoice(owner: TargetRef) =
        IntellijActionCandidate(
            "Run Course",
            owner,
            null,
            null,
            ":course-play",
            null,
            "editor",
            false,
            null,
            null,
            null,
            null,
            null,
        )

    private fun awaitEntries(
        file: VirtualFile,
        editor: Editor,
    ): List<IntellijGutterEntry> =
        interact {
            withTimeout(30_000) {
                val service = project.service<IntellijEntryGutter>()
                var entries = emptyList<IntellijGutterEntry>()
                while (entries.none { it.entry.entry == ":course-play" && it.debug }) {
                    entries = withContext(Dispatchers.EDT) { service.entries(file, editor.document) }
                    if (entries.none { it.entry.entry == ":course-play" && it.debug }) delay(70)
                }
                entries
            }
        }

    private fun withCourse(
        publishedReceipts: Boolean = false,
        verify: (ProjectSnapshot, VirtualFile, Editor) -> Unit,
    ) {
        assertTrue(GraphicsEnvironment.isHeadless())
        val source = environmentPath("SARGA_INTELLIJ_COURSE_PROJECT")
        val scratch = Files.createTempDirectory("sarga-intellij-native-entry-").toRealPath()
        try {
            val root = if (publishedReceipts) source else scratch
            if (publishedReceipts) VfsRootAccess.allowRootAccess(testRootDisposable, root.toString())
            val snapshot =
                if (publishedReceipts) {
                    interact { requests.read { it.openProject(OpenProject(root.toUri())) } }
                } else {
                    copyCourseFixtureWithPlans(source, scratch)
                    importedProject(scratch, "course")
                }
            val folder = checkNotNull(VfsUtil.findFile(root, true))
            val file =
                checkNotNull(
                    VfsUtil.findFile(root.resolve(Path.of("src", "main", "sarga", "example", "Course.sarga")), true),
                )
            ModuleRootModificationUtil.addContentRoot(module, folder)
            try {
                val adapter = project.service<IntellijAdapter>()
                adapter.projectChanged(ProjectChange(snapshot.workspace.root, snapshot, false))
                UIUtil.dispatchAllInvocationEvents()
                val manager = FileEditorManager.getInstance(project)
                val editor = checkNotNull(manager.openTextEditor(OpenFileDescriptor(project, file, 0), true))
                verify(snapshot, file, editor)
            } finally {
                FileEditorManager.getInstance(project).closeFile(file)
                ModuleRootModificationUtil.updateModel(module) { model ->
                    model.contentEntries.firstOrNull { it.file == folder }?.let(model::removeContentEntry)
                }
            }
        } finally {
            scratch.toFile().deleteRecursively()
        }
    }
}
