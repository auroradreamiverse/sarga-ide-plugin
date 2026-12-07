package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildAction
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildRunRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CapabilitySet
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DestinationBuildQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.NativeBuildAction
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Range
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunDestination
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunDestinationQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceSpan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetModel
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import com.intellij.execution.RunManager
import com.intellij.execution.filters.TextConsoleBuilderFactory
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.roots.ModuleRootModificationUtil
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.util.ui.UIUtil
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture

internal class IntellijSavedSourceReplyTest : IntellijNativeReplyTestCase() {
    private val controls get() = project.service<IntellijNativeEntries>()
    private val stale =
        Diagnostic("actions.source-stale", "error", "Wait for the current editor version.", null, null, null)
    private val unavailable =
        Diagnostic("actions.source-not-owned", "error", "Choose the current SDK project.", null, null, null)
    private val capabilities = CapabilitySet(emptySet(), emptyMap(), "registered")

    fun testSavedSourceContextRetriesOnlyTheSdkStaleSnapshotDiagnostic() =
        withFile { fixture ->
            fixture.reopened()
            nativeReject("actionContext", stale, fixture::checkPosition)
            nativeReject("actionContext", stale, fixture::checkPosition)
            nativeReply("actionContext", fixture.context, fixture::checkPosition)
            nativeRead("destinationOptions", emptyList<RunDestination>()) {
                assertEquals(
                    RunDestinationQuery(fixture.target, null, entry = ":course-play", role = "client"),
                    decode<RunDestinationQuery>(it),
                )
            }
            assertEquals("The configured Sarga run destination is unavailable.", fixture.failure())
        }

    fun testOtherSourceLookupFailuresArePreservedWithoutRetryingOrSelectingAProjectDefault() =
        withFile { fixture ->
            for (issue in listOf(
                unavailable,
                unavailable.copy(code = "SOURCE_DELETED"),
                unavailable.copy(code = "SOURCE_AUTHORITY_CHANGED"),
            )) {
                fixture.reopened()
                nativeReject("actionContext", issue, fixture::checkPosition)
                assertEquals(issue.description(), fixture.failure())
            }
        }

    fun testSavedEntryRejectsAnUnsavedBufferBeforeContactingItsSourceContext() =
        withFile { fixture ->
            val editor = FileEditorManager.getInstance(project).selectedTextEditor
            val document = checkNotNull(editor).document
            val original = document.text
            try {
                WriteCommandAction.runWriteCommandAction(
                    project,
                ) { document.insertString(0, "// Unsaved review comment\n") }
                fixture.reopened()
                assertEquals("Save the authored Sarga source first.", fixture.failure())
            } finally {
                WriteCommandAction.runWriteCommandAction(project) { document.setText(original) }
                com.intellij.openapi.fileEditor.FileDocumentManager
                    .getInstance()
                    .saveDocument(document)
            }
        }

    fun testSavedEntryCannotReuseADeletedOrNonlocalAuthoredSource() =
        withFile { fixture ->
            val pin = checkNotNull(fixture.binding.source)
            val cases =
                listOf(
                    URI("https://course.invalid/Course.sarga") to "Select a local Sarga workspace or source file.",
                    fixture.path.resolveSibling("Retired.sarga").toUri() to
                        "The saved Sarga source or workspace is unavailable.",
                )
            for ((uri, message) in cases) {
                fixture.configuration.options.bind(fixture.binding.copy(source = pin.copy(uri = uri)))
                fixture.reopened()
                assertEquals(uri.toString(), message, fixture.failure())
            }
        }

    fun testSavedEntryDoesNotSearchAnAuthoredFileOutsideItsWorkspace() =
        withFile { fixture ->
            val outside = Files.createTempFile("another-course-source-", ".sarga").toRealPath()
            try {
                Files.writeString(outside, fixture.text)
                val pin = IntellijRunSourcePin.from(outside.toUri(), fixture.text, fixture.range)
                fixture.configuration.options.bind(fixture.binding.copy(source = pin))
                fixture.reopened()
                assertEquals("The authored entry no longer belongs to the saved Sarga project.", fixture.failure())
            } finally {
                Files.delete(outside)
            }
        }

    fun testExpectedAuthoredRangeMustStillBeUniquelyIdentifiableInTheSavedSource() =
        withFile { fixture ->
            val start = fixture.range.start
            val end = fixture.range.end
            val wrong = fixture.text.replaceRange(start, end, "?".repeat(end - start))
            val mismatched = IntellijRunSourcePin.from(fixture.path.toUri(), wrong, fixture.range)
            fixture.configuration.options.bind(fixture.binding.copy(source = mismatched))
            fixture.reopened()
            assertEquals("The authored selection changed. Select the current entry in the editor.", fixture.failure())
        }

    fun testContextualRunRejectsAnUnsavedNativeEntryEvenWhenItsAnchorIsCurrent() =
        withFile { fixture ->
            val editor = checkNotNull(FileEditorManager.getInstance(project).selectedTextEditor)
            val document = editor.document
            val original = document.text
            try {
                WriteCommandAction.runWriteCommandAction(project) { document.insertString(0, "// Review note\n") }
                val file = checkNotNull(VfsUtil.findFile(fixture.path, true))
                val anchor =
                    IntellijActionAnchor(
                        file,
                        null,
                        fixture.target.workspace,
                        IntellijActionSource(document, document.modificationStamp, fixture.range),
                    )
                assertEquals(
                    "Save the Sarga source before running or recording this entry.",
                    interact { runCatching { fixture.start(anchor) }.exceptionOrNull()?.message },
                )
            } finally {
                WriteCommandAction.runWriteCommandAction(project) { document.setText(original) }
                com.intellij.openapi.fileEditor.FileDocumentManager
                    .getInstance()
                    .saveDocument(document)
            }
        }

    fun testContextualRunDoesNotResolveMissingOrNonlocalFilesIntoAnEntryConfiguration() =
        withFile { fixture ->
            val noFile = IntellijActionAnchor(null, null, fixture.target.workspace)
            val scope = fixture.context.scope
            val source = checkNotNull(scope.source)
            val candidate =
                fixture.context.actions
                    .single()
                    .candidates
                    .single()
            for ((uri, message) in listOf(
                URI("https://course.invalid/Course.sarga") to "Select a local Sarga workspace or source file.",
                fixture.path.resolveSibling("Retired.sarga").toUri() to
                    "The saved Sarga source or workspace is unavailable.",
            )) {
                val unsafe = scope.copy(resource = uri, source = source.copy(uri = uri))
                val failure =
                    interact {
                        runCatching {
                            controls.startFromContext(
                                unsafe,
                                IntellijExecutionAction.RUN_GAME,
                                candidate,
                                noFile,
                            )
                        }.exceptionOrNull()
                    }
                assertEquals(message, failure?.message)
            }
        }

    fun testContextualRunWithoutAnExactEntryOrTargetNeverCreatesARunConfiguration() =
        withFile { fixture ->
            val scope = fixture.context.scope
            val candidate =
                fixture.context.actions
                    .single()
                    .candidates
                    .single()
            val anchor = IntellijActionAnchor(null, null, fixture.target.workspace)
            val settings = RunManager.getInstance(project).allSettings
            for (choice in listOf(
                candidate.copy(entryId = null),
                candidate.copy(target = null),
                candidate.copy(target = null, nativeEntryLocation = candidate.sourceEntry?.declaration),
            )) {
                assertFalse(
                    interact { controls.startFromContext(scope, IntellijExecutionAction.RUN_GAME, choice, anchor) },
                )
                assertEquals(settings, RunManager.getInstance(project).allSettings)
            }
        }

    fun testContextualRunRejectsAnAlreadyChangedEditorAnchorBeforeAnyReview() =
        withFile { fixture ->
            val editor = checkNotNull(FileEditorManager.getInstance(project).selectedTextEditor)
            val document = editor.document
            val file = checkNotNull(VfsUtil.findFile(fixture.path, true))
            val old = IntellijActionSource(document, document.modificationStamp - 1, fixture.range)
            val anchor = IntellijActionAnchor(file, null, fixture.target.workspace, old)
            assertEquals(
                "Select the current Sarga entry in the editor.",
                interact { runCatching { fixture.start(anchor) }.exceptionOrNull()?.message },
            )
        }

    fun testSavedAuthoredEntryCannotRunWhenTheEditorChangesDuringItsFinalReview() =
        withFile { fixture ->
            val editor = checkNotNull(FileEditorManager.getInstance(project).selectedTextEditor)
            val document = editor.document
            val original = document.text
            fixture.ready()
            val options = fixture.configuration.options.selection()
            try {
                val failure =
                    withReview({ note ->
                        if (note.startsWith("Run this Sarga selection?")) {
                            WriteCommandAction.runWriteCommandAction(
                                project,
                            ) { document.insertString(0, "// Unsaved edit\n") }
                        }
                        Messages.YES
                    }) { fixture.failure() }
                assertEquals("The authored Sarga entry changed during review.", failure)
                assertEquals(options, fixture.configuration.options.selection())
            } finally {
                WriteCommandAction.runWriteCommandAction(project) { document.setText(original) }
                com.intellij.openapi.fileEditor.FileDocumentManager
                    .getInstance()
                    .saveDocument(document)
            }
        }

    fun testSavedAuthoredEntryRejectsEveryChangedOrRemovedContextAfterItsApprovedReviews() =
        withFile { fixture ->
            val selected = fixture.context.actions.single()
            val candidate = selected.candidates.single()
            val problem =
                Diagnostic("SOURCE_OWNER_CHANGED", "error", "Read the current source selection.", null, null, null)
            val alternatives =
                listOf(
                    fixture.context.copy(actions = emptyList()),
                    fixture.context.copy(actions = listOf(selected, selected)),
                    fixture.context.copy(actions = listOf(selected.copy(diagnostic = problem))),
                    fixture.context.copy(actions = listOf(selected.copy(candidates = emptyList()))),
                    fixture.context.copy(
                        actions = listOf(selected.copy(candidates = listOf(candidate.copy(diagnostic = problem)))),
                    ),
                    fixture.context.copy(
                        actions = listOf(selected.copy(candidates = listOf(candidate.copy(role = "server")))),
                    ),
                    fixture.context.copy(scope = fixture.context.scope.copy(source = null)),
                )
            for (context in alternatives) {
                fixture.ready()
                nativeReply("actionContext", context, fixture::checkPosition)
                val failure = withReview({ Messages.YES }) { fixture.failure() }
                assertEquals("The SDK entry changed during review. Select it again before running.", failure)
                assertNull(
                    fixture.configuration.options
                        .selection()
                        .revisions,
                )
            }
        }

    fun testReopeningASavedAuthoredEntryPreservesItsExactSourceAndDoesNotMaskASdkLaunchError() =
        withFile { fixture ->
            val file = checkNotNull(VfsUtil.findFile(fixture.path, true))
            FileEditorManager.getInstance(project).closeFile(file)
            fixture.ready()
            nativeReply("actionContext", fixture.context, fixture::checkPosition)
            val problem =
                Diagnostic("COURSE_ROLE_UNAVAILABLE", "error", "Review the prepared native entry.", null, null, null)
            nativeReject("buildAndRun", problem) {
                val build = decode<WorkflowInput<BuildRunRequest>>(it).input
                assertEquals(fixture.target, build.build.target)
                assertEquals("retired-desktop", build.build.destinationId)
                assertEquals("retired-desktop", build.launch.destinationId)
                assertEquals(":course-play", build.launch.entry)
                assertEquals(listOf("client"), build.launch.roles)
            }
            val console = TextConsoleBuilderFactory.getInstance().createBuilder(project).console
            try {
                val failure =
                    withReview({ Messages.YES }) {
                        interact {
                            runCatching {
                                controls.execute(
                                    fixture.configuration,
                                    false,
                                    console,
                                )
                            }.exceptionOrNull()
                        }
                    }
                assertEquals(problem.description(), failure?.message)
                assertEquals(file, FileEditorManager.getInstance(project).selectedFiles.single())
                assertEquals(
                    fixture.path.toUri(),
                    fixture.configuration.options
                        .selection()
                        .binding
                        ?.source
                        ?.uri,
                )
                assertNotNull(
                    fixture.configuration.options
                        .selection()
                        .revisions,
                )
            } finally {
                Disposer.dispose(console)
            }
        }

    fun testStaleSdkSourceReplyDoesNotRetryAgainstTheSameFileAfterTheEditorChanges() =
        withFile { fixture ->
            val editor = checkNotNull(FileEditorManager.getInstance(project).selectedTextEditor)
            val document = editor.document
            fixture.reopened()
            nativeExchange("actionContext") { payload ->
                fixture.checkPosition(payload)
                val response = CompletableFuture<com.google.gson.JsonObject>()
                ApplicationManager.getApplication().invokeLater {
                    WriteCommandAction.runWriteCommandAction(
                        project,
                    ) { document.insertString(0, "// new authored contents\n") }
                    response.complete(reply(null, listOf(stale)))
                }
                response
            }
            assertEquals("The authored Sarga entry changed during review.", fixture.failure())
            assertEquals(fixture.text, Files.readString(fixture.path))
            assertNull(
                fixture.configuration.options
                    .selection()
                    .revisions,
            )
        }

    fun testReviewedOwningTargetBuildRechecksTheNativeEditorSelectionBeforeSendingBuild() =
        withFile { fixture ->
            val editor = checkNotNull(FileEditorManager.getInstance(project).selectedTextEditor)
            val source = SourceFromFixture(fixture, editor)
            val controls = project.service<IntellijRunDebugViews>()
            val before = RunManager.getInstance(project).allSettings
            val note =
                withReview({
                    assertTrue(it.contains(source.build.id))
                    editor.caretModel.moveToOffset(fixture.range.end + 1)
                    Messages.YES
                }) {
                    interact {
                        runCatching {
                            controls.contextual(
                                IntellijExecutionAction.BUILD_OWNER,
                                fixture.context.scope,
                                source.choice,
                                source.anchor,
                            )
                        }.exceptionOrNull()
                            ?.message
                    }
                }
            assertEquals(STALE_SARGA_EDIT, note)
            assertEquals(fixture.text, Files.readString(fixture.path))
            assertEquals(before, RunManager.getInstance(project).allSettings)
        }

    fun testOwningTargetBuildUsesItsOriginalSourceContextAfterTheBuildApproval() =
        withFile { fixture ->
            val editor = checkNotNull(FileEditorManager.getInstance(project).selectedTextEditor)
            val source = SourceFromFixture(fixture, editor)
            val controls = project.service<IntellijRunDebugViews>()
            val unavailable =
                Diagnostic("TARGET_SOURCE_CHANGED", "error", "Reopen the owning target.", null, null, null)
            val route =
                IntellijContextualAction(
                    IntellijExecutionAction.BUILD_OWNER.id,
                    "Build Owning Target",
                    listOf(source.choice),
                    null,
                )
            for (fresh in listOf(
                fixture.context.copy(actions = emptyList()),
                fixture.context.copy(actions = listOf(route.copy(diagnostic = unavailable))),
                fixture.context.copy(
                    actions = listOf(route.copy(candidates = listOf(source.choice.copy(role = "server")))),
                ),
                fixture.context.copy(
                    actions = listOf(route.copy(candidates = listOf(source.choice.copy(diagnostic = unavailable)))),
                ),
                fixture.context.copy(actions = listOf(route), scope = fixture.context.scope.copy(source = null)),
            )) {
                nativeReply("actionContext", fresh, fixture::checkPosition)
                val note =
                    withReview({ Messages.YES }) {
                        interact {
                            runCatching {
                                controls.contextual(
                                    IntellijExecutionAction.BUILD_OWNER,
                                    fixture.context.scope,
                                    source.choice,
                                    source.anchor,
                                )
                            }.exceptionOrNull()
                                ?.message
                        }
                    }
                assertEquals("The authored entry or SDK action changed. Review the current Sarga action again.", note)
                assertEquals(fixture.text, Files.readString(fixture.path))
            }
        }

    fun testSavedEntryUnderAnOpenIntelliJRootCanReopenAnUncachedOwnedWorkspaceFromTheSdk() =
        withFile(publishSnapshot = false) { fixture ->
            val adapter = project.service<IntellijAdapter>()
            val file = checkNotNull(VfsUtil.findFile(fixture.path, true))
            assertNull(adapter.projectFor(file))
            assertTrue(adapter.descriptor().workspaceRoots.contains(Path.of(fixture.target.workspace.root)))
            fixture.reopened()
            nativeReply("actionContext", fixture.context, fixture::checkPosition)
            nativeRead("destinationOptions", emptyList<RunDestination>()) {
                assertEquals(
                    RunDestinationQuery(fixture.target, null, entry = ":course-play", role = "client"),
                    decode<RunDestinationQuery>(it),
                )
            }
            assertEquals("The configured Sarga run destination is unavailable.", fixture.failure())
            assertEquals(fixture.text, Files.readString(fixture.path))
        }

    fun testAReassignedAuthoredSourceCannotBeReusedAcrossTheOriginalAndNestedWorkspace() =
        withFile { fixture ->
            val folder = fixture.path.parent
            val nested = Files.createDirectory(folder.resolve("rebound"))
            val source = Files.writeString(nested.resolve("Course.sarga"), fixture.text)
            val nestedOwner = fixture.target.workspace.copy(id = "rebound-course", root = nested.toUri())
            val adapter = project.service<IntellijAdapter>()
            val owned = fixture.snapshot.copy(workspace = nestedOwner, targets = emptyList(), active = null)
            adapter.projectChanged(ProjectChange(nestedOwner.root, owned, false))
            UIUtil.dispatchAllInvocationEvents()
            try {
                val pin = IntellijRunSourcePin.from(source.toUri(), fixture.text, fixture.range)
                fixture.configuration.options.bind(fixture.binding.copy(source = pin))
                fixture.reopened()
                assertEquals("The authored entry no longer belongs to the saved Sarga project.", fixture.failure())
                assertEquals(
                    pin,
                    fixture.configuration.options
                        .selection()
                        .binding
                        ?.source,
                )
            } finally {
                adapter.projectChanged(ProjectChange(nestedOwner.root, null, false))
                UIUtil.dispatchAllInvocationEvents()
                Files.delete(source)
                Files.delete(nested)
            }
        }

    fun testAnEditedSourceCannotResumeASavedRunAfterTheGradlePreparationReply() =
        withFile { fixture ->
            val current = fixture.context.actions.single()
            val candidate = current.candidates.single()
            val required =
                candidate.copy(
                    requiresGradlePreparation = true,
                    preparationFingerprint = "course-prepare-r9",
                )
            val preparedWorkspace = fixture.target.workspace.copy(revision = 10)
            val preparedOwner = fixture.target.copy(workspace = preparedWorkspace, graphFingerprint = "graph-r10")
            val preparedTarget =
                fixture.snapshot.targets
                    .single()
                    .copy(ref = preparedOwner)
            val preparedSnapshot =
                fixture.snapshot.copy(
                    workspace = preparedWorkspace,
                    targets = listOf(preparedTarget),
                    active = preparedOwner,
                )
            val preparedContext =
                fixture.context.copy(
                    scope = fixture.context.scope.copy(workspace = preparedWorkspace, preferredTarget = preparedOwner),
                    actions = listOf(current.copy(candidates = listOf(candidate.copy(target = preparedOwner)))),
                )
            val editor = checkNotNull(FileEditorManager.getInstance(project).selectedTextEditor)
            val document = editor.document
            fixture.reopened()
            nativeReply(
                "actionContext",
                fixture.context.copy(actions = listOf(current.copy(candidates = listOf(required)))),
                fixture::checkPosition,
            )
            nativeExchange("prepareAction") { packet ->
                val input = packet.asJsonObject.getAsJsonObject("input")
                val selection = input.getAsJsonObject("selection")
                assertEquals(required, decode<IntellijActionCandidate>(selection.get("candidate")))
                assertEquals(current.id, selection.get("actionId").asString)
                assertEquals("course-prepare-r9", input.getAsJsonObject("grant").get("selectionFingerprint").asString)
                val response = CompletableFuture<com.google.gson.JsonObject>()
                ApplicationManager.getApplication().invokeLater {
                    WriteCommandAction.runWriteCommandAction(
                        project,
                    ) { document.insertString(0, "// changed during preparation\n") }
                    response.complete(
                        reply(
                            mapOf(
                                "project" to preparedSnapshot,
                                "target" to preparedTarget,
                                "context" to preparedContext,
                                "diagnostics" to emptyList<Diagnostic>(),
                                "reviewRequired" to true,
                            ),
                        ),
                    )
                }
                response
            }
            val saved = fixture.configuration.options.selection()
            withReview({ note ->
                assertTrue(note.startsWith("Prepare Gradle for Run Game?"))
                Messages.YES
            }) {
                assertEquals(
                    "Open Sarga Actions again to review this target after Gradle preparation.",
                    fixture.failure(),
                )
            }
            assertEquals(saved, fixture.configuration.options.selection())
            assertEquals(fixture.text, Files.readString(fixture.path))
        }

    fun testSourceEditedDuringTheLastSdkRecheckCannotUseThePriorApprovedAction() =
        withFile { fixture ->
            val editor = checkNotNull(FileEditorManager.getInstance(project).selectedTextEditor)
            val document = editor.document
            fixture.ready()
            nativeExchange("actionContext") { payload ->
                fixture.checkPosition(payload)
                val pending = CompletableFuture<com.google.gson.JsonObject>()
                ApplicationManager.getApplication().invokeLater {
                    WriteCommandAction.runWriteCommandAction(
                        project,
                    ) { document.insertString(0, "// changed during last check\n") }
                    pending.complete(reply(fixture.context))
                }
                pending
            }
            val before = fixture.configuration.options.selection()
            withReview({ Messages.YES }) {
                assertEquals("The SDK entry changed during review. Select it again before running.", fixture.failure())
            }
            assertEquals(before, fixture.configuration.options.selection())
            assertEquals(fixture.text, Files.readString(fixture.path))
        }

    fun testOpeningSavedEntryReportsTheCurrentRouteDiagnosticBeforeConsideringCandidates() =
        withFile { fixture ->
            val route = fixture.context.actions.single()
            val issue = Diagnostic("ENTRY_DISABLED", "error", "Enable the current Course target.", null, null, null)
            fixture.reopened()
            nativeReply(
                "actionContext",
                fixture.context.copy(actions = listOf(route.copy(diagnostic = issue))),
                fixture::checkPosition,
            )
            assertEquals(issue.description(), fixture.failure())
            assertNull(
                fixture.configuration.options
                    .selection()
                    .revisions,
            )
        }

    fun testOpeningSavedEntryReportsItsOwnCandidateDiagnosticBeforeDestinationDiscovery() =
        withFile { fixture ->
            val route = fixture.context.actions.single()
            val issue = Diagnostic("ENTRY_ROLE_CHANGED", "error", "The saved client was retired.", null, null, null)
            val item = route.candidates.single()
            val sibling = item.copy(role = "server")
            fixture.reopened()
            nativeReply(
                "actionContext",
                fixture.context.copy(
                    actions = listOf(route.copy(candidates = listOf(sibling, item.copy(diagnostic = issue)))),
                ),
                fixture::checkPosition,
            )
            assertEquals(issue.description(), fixture.failure())
            assertNull(
                fixture.configuration.options
                    .selection()
                    .revisions,
            )
        }

    fun testSavedEntryWithNoRolePreferenceUsesTheCurrentExactEntryRole() =
        withFile { fixture ->
            fixture.configuration.options.role = " "
            val original = fixture.configuration.options.selection()
            assertTrue(original.role.isBlank())
            fixture.reopened()
            nativeReply("actionContext", fixture.context, fixture::checkPosition)
            nativeRead("destinationOptions", emptyList<RunDestination>()) {
                assertEquals(
                    RunDestinationQuery(fixture.target, null, entry = ":course-play", role = "client"),
                    decode<RunDestinationQuery>(it),
                )
            }

            assertEquals("The configured Sarga run destination is unavailable.", fixture.failure())
            assertEquals(original, fixture.configuration.options.selection())
            assertEquals(fixture.text, Files.readString(fixture.path))
        }

    fun testSavedEntryCannotSelectADuplicateOrForeignCurrentCandidate() =
        withFile { fixture ->
            val route = fixture.context.actions.single()
            val item = route.candidates.single()
            val candidates =
                listOf(
                    listOf(item, item),
                    listOf(item.copy(target = fixture.target.copy(module = ":elsewhere"))),
                    emptyList(),
                )
            for (offered in candidates) {
                fixture.reopened()
                nativeReply(
                    "actionContext",
                    fixture.context.copy(actions = listOf(route.copy(candidates = offered))),
                    fixture::checkPosition,
                )
                assertEquals(
                    "The SDK could not identify the same eligible entry. Select it again in the editor.",
                    fixture.failure(),
                )
            }
            assertNull(
                fixture.configuration.options
                    .selection()
                    .revisions,
            )
        }

    fun testSavedDebugConfigurationCannotFallBackToTheRunActionAfterDebugIsWithdrawn() =
        withFile { fixture ->
            fixture.reopened()
            nativeReply("actionContext", fixture.context, fixture::checkPosition)
            val error =
                interact { runCatching { controls.execute(fixture.configuration, true, null) }.exceptionOrNull() }
            assertEquals(
                "The SDK could not identify the same eligible entry. Select it again in the editor.",
                error?.message,
            )
            assertNull(
                fixture.configuration.options
                    .selection()
                    .revisions,
            )
        }

    private class SourceFromFixture(
        fixture: SourceFixture,
        editor: com.intellij.openapi.editor.Editor,
    ) {
        val build =
            BuildAction(
                "unreal-package-course",
                "development",
                listOf("client"),
                "macos",
                "arm64",
                "desktop",
                "unreal",
                "build-r9",
                listOf("package"),
                emptyList(),
                "native-r9",
            )
        val choice =
            fixture.context.actions
                .single()
                .candidates
                .single()
                .copy(buildAction = build, entryId = null)
        val anchor =
            IntellijActionAnchor(
                checkNotNull(VfsUtil.findFile(fixture.path, true)),
                null,
                fixture.target.workspace,
                IntellijActionSource(
                    editor.document,
                    editor.document.modificationStamp,
                    fixture.range,
                    editor.caretModel.offset,
                ),
            )

        init {
            editor.selectionModel.setSelection(fixture.range.start, fixture.range.end)
        }
    }

    private fun withFile(
        publishSnapshot: Boolean = true,
        exercise: (SourceFixture) -> Unit,
    ) {
        val original =
            environmentPath("SARGA_INTELLIJ_COURSE_PROJECT")
                .resolve(Path.of("src", "main", "sarga", "example", "Course.sarga"))
        val root = Files.createTempDirectory("sarga-entry-source-").toRealPath()
        val path = Files.copy(original, root.resolve("Course.sarga"))
        val file = checkNotNull(VfsUtil.findFile(path, true))
        val directory = checkNotNull(VfsUtil.findFile(root, true))
        val editors = FileEditorManager.getInstance(project)
        val adapter = project.service<IntellijAdapter>()
        val fixture = SourceFixture(root, path)
        ModuleRootModificationUtil.addContentRoot(module, directory)
        try {
            if (publishSnapshot) {
                adapter.projectChanged(
                    ProjectChange(fixture.target.workspace.root, fixture.snapshot, false),
                )
            }
            UIUtil.dispatchAllInvocationEvents()
            checkNotNull(editors.openTextEditor(OpenFileDescriptor(project, file, fixture.range.start), true))
            exercise(fixture)
        } finally {
            editors.closeFile(file)
            adapter.projectChanged(ProjectChange(fixture.target.workspace.root, null, false))
            UIUtil.dispatchAllInvocationEvents()
            ModuleRootModificationUtil.updateModel(module) { model ->
                model.contentEntries.firstOrNull { it.file == directory }?.let(model::removeContentEntry)
            }
            Files.delete(path)
            Files.delete(root)
        }
    }

    private inner class SourceFixture(
        root: Path,
        val path: Path,
    ) {
        val text = Files.readString(path)
        private val offset = text.indexOf("class ").takeIf { it >= 0 } ?: text.indexOfFirst { !it.isWhitespace() }
        val range = Range(offset, offset + 1)
        val target =
            TargetRef(
                WorkspaceRef("course", root.toUri(), 9),
                ":course",
                "course",
                "sdk",
                "graph-r9",
                SourceDialect.KOTLIN,
            )
        val snapshot =
            ProjectSnapshot(
                target.workspace,
                target.dialect,
                listOf(TargetModel(target, listOf(root.toUri()), emptyList(), emptyList(), emptyList(), capabilities)),
                target,
                emptyList(),
            )
        private val span = SourceSpan(path.toUri(), 1, range, runSourceDigest(text))
        private val candidate =
            IntellijActionCandidate(
                "Course entry",
                target,
                null,
                null,
                ":course-play",
                null,
                "client",
                false,
                null,
                null,
                null,
                null,
                span,
            )
        val context =
            IntellijActionContext(
                IntellijActionScope(target.workspace, span.uri, span, target.module, target),
                listOf(IntellijContextualAction("game.run", "Run Game", listOf(candidate), null)),
            )
        val binding =
            checkNotNull(
                IntellijRunEntry.from(candidate, "game.run", IntellijRunSourcePin.from(path.toUri(), text, range)),
            )
        val configuration =
            (
                RunManager
                    .getInstance(
                        project,
                    ).createConfiguration("Saved Course", SargaRunConfigurationType::class.java)
                    .configuration as SargaRunConfiguration
            ).apply {
                options.bind(binding)
                options.destination = "retired-desktop"
            }

        suspend fun start(anchor: IntellijActionAnchor) =
            controls.startFromContext(context.scope, IntellijExecutionAction.RUN_GAME, candidate, anchor)

        fun reopened() {
            nativeRead(
                "openProject",
                snapshot,
            ) { assertEquals(OpenProject(target.workspace.root), decode<OpenProject>(it)) }
        }

        fun ready() {
            reopened()
            nativeReply("actionContext", context, ::checkPosition)
            val desktop =
                RunDestination(
                    "retired-desktop",
                    "macos",
                    "desktop",
                    "15.0",
                    "arm64",
                    capabilities,
                    launchFormats = listOf("unreal.game.archive"),
                )
            nativeRead("destinationOptions", listOf(desktop)) {
                assertEquals(
                    RunDestinationQuery(target, null, entry = ":course-play", role = "client"),
                    decode<RunDestinationQuery>(it),
                )
            }
            val action =
                BuildAction(
                    "unreal-package-course",
                    "development",
                    listOf("client"),
                    "macos",
                    "arm64",
                    "desktop",
                    "unreal",
                    "build-r9",
                    listOf("package"),
                    emptyList(),
                    "native-r9",
                    NativeBuildAction(
                        "unreal",
                        "unreal-desktop",
                        "client",
                        "tool-r9",
                        listOf(":course-play"),
                        emptyList(),
                    ),
                )
            configuration.options.buildAction = action.id
            nativeRead("destinationBuildActions", listOf(action)) {
                assertEquals(DestinationBuildQuery(target, desktop.id), decode<DestinationBuildQuery>(it))
            }
        }

        fun failure(): String? =
            interact {
                runCatching { controls.execute(configuration, false, null) }.exceptionOrNull()?.message
            }

        fun checkPosition(body: com.google.gson.JsonElement) {
            val selection = decode<IntellijActionSelection>(body)
            assertEquals(target.workspace, selection.workspace)
            val source = checkNotNull(selection.subject.source)
            assertEquals(path.toUri(), source.uri)
            assertEquals(range, source.range)
        }
    }
}
