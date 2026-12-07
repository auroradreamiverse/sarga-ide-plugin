package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Range
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionPlaces
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.ex.AnActionListener
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.roots.ModuleRootModificationUtil
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.TestDialogManager
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.openapi.vfs.VirtualFile
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import org.eclipse.lsp4j.CallHierarchyIncomingCallsParams
import org.eclipse.lsp4j.CallHierarchyPrepareParams
import org.eclipse.lsp4j.Position
import java.awt.GraphicsEnvironment
import java.nio.file.Files
import java.nio.file.Path

internal class IntellijSourceActionsTest : IntellijSdkPlatformTestCase() {
    fun testOrganizeImportsReviewsTheExactRevisionAndKeepsTheUsedAlias() =
        withSources(mapOf("Review.sarga" to REVIEW_SOURCE)) { studio, directory ->
            val source = open(directory.resolve("Review.sarga"))
            invoke(source, studio, IntellijSourceAction.ORGANIZE_IMPORTS, Messages.NO) {
                assertTrue(it, it.contains("import java.io.File"))
            }
            assertEquals(REVIEW_SOURCE, source.editor.document.text)
            val stale =
                runCatching {
                    invoke(source, studio, IntellijSourceAction.ORGANIZE_IMPORTS, Messages.YES) {
                        assertTrue(it, it.contains("import java.io.File"))
                        append(source.editor, "// newer editor contents\n")
                    }
                }
            val failure = checkNotNull(stale.exceptionOrNull()?.message)
            assertTrue(
                failure.contains("changed") || failure.contains("current document") ||
                    failure.contains("STALE_DOCUMENT"),
            )
            assertTrue(
                source.editor.document.text
                    .contains("import java.io.File"),
            )
            assertTrue(
                source.editor.document.text
                    .endsWith("// newer editor contents\n"),
            )

            invoke(source, studio, IntellijSourceAction.ORGANIZE_IMPORTS, Messages.YES) {
                assertTrue(it, it.contains("import java.io.File"))
                assertFalse(it.contains("Before: import java.net.URI as Url"))
            }
            assertFalse(
                source.editor.document.text
                    .contains("import java.io.File"),
            )
            assertTrue(
                source.editor.document.text
                    .contains("import java.net.URI as Url"),
            )
            assertEquals(REVIEW_SOURCE, Files.readString(source.file.toNioPath()))
        }

    fun testNativeLspRetainsEveryCallSiteIncludingAnUnsavedCaller() =
        withSources(mapOf("Review.sarga" to REVIEW_SOURCE, "Peer.sarga" to PEER_SOURCE)) { studio, directory ->
            val peer = open(directory.resolve("Peer.sarga"))
            append(peer.editor, "fun unsavedShade() = reviewShade()\n")
            val source = open(directory.resolve("Review.sarga"))
            moveCaret(source.editor, "reviewShade")
            awaitContext(source, studio, IntellijSourceAction.CALL_HIERARCHY)
            val calls =
                interact {
                    val client = requests.client()
                    val document = client.getDocumentIdentifier(source.file)
                    val declaration = CallHierarchyPrepareParams(document, Position(5, 5))
                    val item =
                        client
                            .sendRequest {
                                it.textDocumentService.prepareCallHierarchy(
                                    declaration,
                                )
                            }.orEmpty()
                            .single()
                    client
                        .sendRequest {
                            it.textDocumentService.callHierarchyIncomingCalls(
                                CallHierarchyIncomingCallsParams(item),
                            )
                        }.orEmpty()
                }
            val byName = calls.associateBy { it.from.name }
            val repeated = checkNotNull(byName["sameFileShades"])
            val unsaved = checkNotNull(byName["unsavedShade"])
            assertEquals(source.file.toNioPath(), Path.of(java.net.URI(repeated.from.uri)))
            assertEquals(listOf(Position(6, 23), Position(6, 39)), repeated.fromRanges.map { it.start })
            assertEquals(peer.file.toNioPath(), Path.of(java.net.URI(unsaved.from.uri)))
            assertEquals(listOf(Position(2, 21)), unsaved.fromRanges.map { it.start })
            assertEquals(PEER_SOURCE, Files.readString(peer.file.toNioPath()))
        }

    fun testRenameReviewsBothOpenFilesAndAppliesAnUnsavedCrossFileEditTogether() =
        withSources(mapOf("Review.sarga" to REVIEW_SOURCE, "Peer.sarga" to PEER_SOURCE)) { studio, directory ->
            val peer = open(directory.resolve("Peer.sarga"))
            append(peer.editor, "fun unsavedShade() = reviewShade()\n")
            val source = open(directory.resolve("Review.sarga"))
            moveCaret(source.editor, "reviewShade")
            val input = TestDialogManager.setTestInputDialog { "toneShade" }
            try {
                invoke(source, studio, IntellijSourceAction.RENAME, Messages.NO) {
                    assertTrue(it.contains("Review.sarga"))
                    assertTrue(it.contains("Peer.sarga"))
                }
                assertTrue(
                    source.editor.document.text
                        .contains("fun reviewShade()"),
                )
                assertTrue(
                    peer.editor.document.text
                        .contains("fun unsavedShade() = reviewShade()"),
                )
                invoke(source, studio, IntellijSourceAction.RENAME, Messages.YES) {
                    assertTrue(it.contains("After: toneShade"))
                }
                assertTrue(
                    source.editor.document.text
                        .contains("fun toneShade()"),
                )
                assertTrue(
                    peer.editor.document.text
                        .contains("fun unsavedShade() = toneShade()"),
                )
                assertEquals(REVIEW_SOURCE, Files.readString(source.file.toNioPath()))
                assertEquals(PEER_SOURCE, Files.readString(peer.file.toNioPath()))
            } finally {
                TestDialogManager.setTestInputDialog(input)
            }
        }

    fun testJavaOrganizeImportsFollowsTheSdkCapability() =
        withSources(mapOf("GearPreview.sarga" to JAVA_SOURCE), SourceDialect.JAVA) { studio, directory ->
            val source = open(directory.resolve("GearPreview.sarga"))
            val active = interact { requests.read { it.selectTarget(studio.targets.single().ref) } }
            val (_, context) = awaitContext(source, studio, IntellijSourceAction.DEFINITION)
            val action = IntellijSourceAction.ORGANIZE_IMPORTS
            val organize = context.actions.single { it.id == action.id }
            val available = organize.diagnostic == null && organize.candidates.any { it.diagnostic == null }
            assertEquals("editor.edits.preview.organizeImports" in active.capabilities.available, available)
            if (available) {
                invoke(source, studio, action, Messages.YES) { review ->
                    assertTrue(review.contains("import java.io.File;"))
                    assertTrue(review.contains("import java.util.Objects;"))
                }
                val sorted = JAVA_SOURCE.replace(
                    "import java.util.Objects;\nimport java.io.File;",
                    "import java.io.File;\nimport java.util.Objects;",
                )
                assertEquals(sorted, source.editor.document.text)
            } else {
                assertEquals(JAVA_SOURCE, source.editor.document.text)
            }
            assertEquals(JAVA_SOURCE, Files.readString(source.file.toNioPath()))
        }

    fun testExtractInlineAndMemberGenerationUseReviewedSdkChanges() =
        withSources(
            mapOf("Refactor.sarga" to REFACTOR_SOURCE, "Members.sarga" to MEMBERS_SOURCE),
        ) { studio, directory ->
            val source = open(directory.resolve("Refactor.sarga"))
            selectText(source.editor, "3 + 4")
            select("Extract Sarga Declaration") { choices -> choices.single { it == "Variable" } }
            val input = TestDialogManager.setTestInputDialog { "totalHeat" }
            try {
                invoke(source, studio, IntellijSourceAction.EXTRACT, Messages.YES) {
                    assertTrue(it.contains("totalHeat"))
                }
            } finally {
                TestDialogManager.setTestInputDialog(input)
            }
            assertTrue(
                source.editor.document.text
                    .contains("return totalHeat"),
            )
            selectText(source.editor, "radius", last = true)
            select("Inline Sarga Symbol") { choices -> choices.single { it == "All uses in scope" } }
            invoke(source, studio, IntellijSourceAction.INLINE, Messages.YES) {
                assertTrue(it.contains("studio"))
            }
            assertTrue(
                source.editor.document.text
                    .contains("return (\"studio\" as kotlin.String)"),
            )
            assertEquals(REFACTOR_SOURCE, Files.readString(source.file.toNioPath()))

            val members = open(directory.resolve("Members.sarga"))
            selectText(members.editor, "DefaultLighting")
            select("Generate Sarga Members") { choices -> choices.single { it.contains("shade") } }
            invoke(members, studio, IntellijSourceAction.GENERATE_MEMBERS, Messages.YES) {
                assertTrue(it.contains("override fun shade"))
            }
            assertTrue(
                members.editor.document.text
                    .contains("override fun shade(): Int"),
            )
        }

    fun testMoveReviewsTheDestinationAlongsideTheOrigin() =
        withSources(
            mapOf("Refactor.sarga" to REFACTOR_SOURCE, "Destination.sarga" to DESTINATION_SOURCE),
        ) { studio, directory ->
            val destination = open(directory.resolve("Destination.sarga"))
            val source = open(directory.resolve("Refactor.sarga"))
            selectText(source.editor, "movableShade")
            select("Move Sarga Declaration") { choices -> choices.single { it.endsWith("/Destination.sarga") } }
            invoke(source, studio, IntellijSourceAction.MOVE, Messages.YES) {
                assertTrue(it.contains("Refactor.sarga"))
                assertTrue(it.contains("Destination.sarga"))
            }
            assertFalse(
                source.editor.document.text
                    .contains("movableShade"),
            )
            assertTrue(
                destination.editor.document.text
                    .contains("private fun movableShade() = 9"),
            )
            assertEquals(DESTINATION_SOURCE, Files.readString(destination.file.toNioPath()))
        }

    private fun invoke(
        source: OpenSource,
        studio: ProjectSnapshot,
        action: IntellijSourceAction,
        answer: Int,
        review: (String) -> Unit,
    ) {
        val (anchor) = awaitContext(source, studio, action)
        var approvals = 0
        val previous =
            TestDialogManager.setTestDialog { detail ->
                review(detail)
                approvals++
                answer
            }
        try {
            interact { runCatching { project.service<IntellijMenuContext>().invoke(anchor, action.id) } }.getOrThrow()
            assertEquals(1, approvals)
        } finally {
            TestDialogManager.setTestDialog(previous)
        }
    }

    fun testOneImplementationOpensTheExactAuthoredDeclaration() =
        withSources(
            mapOf(
                "PreviewShape.sarga" to "package example\ninterface PreviewShape { fun render(): Int }\n",
                "BeaconShape.sarga" to
                    "package example\nclass BeaconShape : PreviewShape { override fun render() = 1 }\n",
            ),
        ) { studio, directory ->
            val contract = open(directory.resolve("PreviewShape.sarga"))
            moveCaret(contract.editor, "PreviewShape")
            val (anchor, scope) = awaitContext(contract, studio, IntellijSourceAction.IMPLEMENTATION)
            val chosen =
                scope.actions
                    .single { it.id == "source.implementation" }
                    .candidates
                    .single()
            interact {
                project
                    .service<IntellijSourceActions>()
                    .perform(IntellijSourceAction.IMPLEMENTATION, anchor, chosen.target, scope.scope.preferredTarget)
            }
            val current = checkNotNull(FileEditorManager.getInstance(project).selectedTextEditor)
            assertTrue(current.document.text.contains("class BeaconShape : PreviewShape"))
            assertEquals(1, current.document.getLineNumber(current.caretModel.offset))
        }

    fun testTwoImplementationsCanBeReviewedWithoutChoosingADeclaration() =
        withSources(
            mapOf(
                "PreviewShape.sarga" to "package example\ninterface PreviewShape { fun render(): Int }\n",
                "BeaconShape.sarga" to
                    "package example\nclass BeaconShape : PreviewShape { override fun render() = 1 }\n",
                "HarbourShape.sarga" to
                    "package example\nclass HarbourShape : PreviewShape { override fun render() = 2 }\n",
            ),
        ) { studio, directory ->
            val contract = open(directory.resolve("PreviewShape.sarga"))
            moveCaret(contract.editor, "PreviewShape")
            val (anchor, scope) = awaitContext(contract, studio, IntellijSourceAction.IMPLEMENTATION)
            val chosen =
                scope.actions
                    .single { it.id == "source.implementation" }
                    .candidates
                    .single()
            select("Go to Sarga Implementation", exit = DialogWrapper.CANCEL_EXIT_CODE) { labels ->
                assertEquals(2, labels.size)
                assertTrue(labels.any { it.contains("BeaconShape.sarga · line 2") })
                labels.single { it.contains("HarbourShape.sarga · line 2") }
            }
            interact {
                project
                    .service<IntellijSourceActions>()
                    .perform(IntellijSourceAction.IMPLEMENTATION, anchor, chosen.target, scope.scope.preferredTarget)
            }
            assertSame(contract.editor, FileEditorManager.getInstance(project).selectedTextEditor)
        }

    fun testMissingImplementationReportsTheSdkEmptyResultInsteadOfNavigatingElsewhere() =
        withSources(mapOf("PreviewShape.sarga" to "package example\ninterface PreviewShape { fun render(): Int }\n")) {
            studio,
            directory,
            ->
            val contract = open(directory.resolve("PreviewShape.sarga"))
            moveCaret(contract.editor, "PreviewShape")
            val editor = contract.editor
            val (anchor, scope) = awaitContext(contract, studio, IntellijSourceAction.IMPLEMENTATION)
            val chosen =
                scope.actions
                    .single { it.id == "source.implementation" }
                    .candidates
                    .single()
            val messages = mutableListOf<String>()
            val dialog =
                TestDialogManager.setTestDialog {
                    messages += it
                    Messages.OK
                }
            try {
                interact {
                    project.service<IntellijSourceActions>().perform(
                        IntellijSourceAction.IMPLEMENTATION,
                        anchor,
                        chosen.target,
                        scope.scope.preferredTarget,
                    )
                }
            } finally {
                TestDialogManager.setTestDialog(dialog)
            }
            assertEquals(listOf("Sarga found no implementation at the current selection."), messages)
            assertSame(editor, FileEditorManager.getInstance(project).selectedTextEditor)
        }

    fun testSelectionChangeAndCaretChangeEachInvalidateTheSameReviewedSourceAction() =
        withSources(mapOf("Review.sarga" to REVIEW_SOURCE)) { studio, directory ->
            val opened = open(directory.resolve("Review.sarga"))
            val editor = opened.editor
            moveCaret(editor, "reviewShade")
            val offset = editor.caretModel.offset
            val openedAt =
                IntellijActionSource(editor.document, editor.document.modificationStamp, editor.selectedRange(), offset)
            val anchor = IntellijActionAnchor(opened.file, null, studio.workspace, openedAt)
            val actions = project.service<IntellijSourceActions>()
            assertEquals(offset, actions.currentSource(anchor).caret)
            editor.selectionModel.setSelection(offset, offset + 1)
            assertEquals(STALE_SARGA_EDIT, runCatching { actions.currentSource(anchor) }.exceptionOrNull()?.message)
            editor.selectionModel.removeSelection()
            editor.caretModel.moveToOffset(offset + 1)
            assertEquals(STALE_SARGA_EDIT, runCatching { actions.currentSource(anchor) }.exceptionOrNull()?.message)
            assertEquals(REVIEW_SOURCE, Files.readString(opened.file.toNioPath()))
        }

    fun testSourceActionWithoutASdkTargetCannotApplyAnythingToTheEditor() =
        withSources(mapOf("Review.sarga" to REVIEW_SOURCE)) { studio, directory ->
            val opened = open(directory.resolve("Review.sarga"))
            val editor = opened.editor
            val openedAt =
                IntellijActionSource(
                    editor.document,
                    editor.document.modificationStamp,
                    editor.selectedRange(),
                    editor.caretModel.offset,
                )
            val anchor = IntellijActionAnchor(opened.file, null, studio.workspace, openedAt)
            val failure =
                interact {
                    runCatching {
                        project.service<IntellijSourceActions>().perform(
                            IntellijSourceAction.ORGANIZE_IMPORTS,
                            anchor,
                            null,
                            null,
                        )
                    }.exceptionOrNull()
                }
            assertEquals("Select the current Sarga target for this document.", failure?.message)
            assertEquals(REVIEW_SOURCE, editor.document.text)
        }

    fun testUtf16CharacterPositionsKeepEmojiAndTrailingBlankLinesInTheAuthoredBuffer() =
        withSources(mapOf("Review.sarga" to "package example\nval label = \"🪷 Beacon\"\n\n")) { _, directory ->
            val opened = open(directory.resolve("Review.sarga"))
            val text = opened.editor.document.text
            val beacon = text.indexOf("Beacon")
            val blank = text.length
            val source = IntellijSourceEditor(opened.file, opened.editor, Range(beacon, beacon), beacon)
            assertEquals(Position(1, "val label = \"🪷 ".length), source.position(beacon))
            assertEquals(Position(3, 0), source.position(blank))
        }

    fun testDeclinedExtractKindNeverRequestsANameOrTouchesTheBuffer() =
        withSources(mapOf("Refactor.sarga" to REFACTOR_SOURCE)) { studio, directory ->
            val source = open(directory.resolve("Refactor.sarga"))
            selectText(source.editor, "3 + 4")
            select("Extract Sarga Declaration", exit = DialogWrapper.CANCEL_EXIT_CODE) { labels ->
                assertEquals(listOf("Variable", "Function"), labels)
                labels.last()
            }
            val old = TestDialogManager.setTestInputDialog { detail -> error("Unexpected declaration name: $detail") }
            try {
                withoutReview(source, studio, IntellijSourceAction.EXTRACT)
            } finally {
                TestDialogManager.setTestInputDialog(old)
            }
            assertEquals(REFACTOR_SOURCE, source.editor.document.text)
        }

    fun testAnEmptyOrDismissedExtractNameLeavesTheSelectedExpressionUntouched() =
        withSources(mapOf("Refactor.sarga" to REFACTOR_SOURCE)) { studio, directory ->
            val source = open(directory.resolve("Refactor.sarga"))
            selectText(source.editor, "3 + 4")
            for (name in listOf(null, "", " ", "   ")) {
                select("Extract Sarga Declaration") { labels -> labels.single { it == "Function" } }
                val old =
                    TestDialogManager.setTestInputDialog { detail ->
                        assertEquals("New function name", detail)
                        name
                    }
                try {
                    withoutReview(source, studio, IntellijSourceAction.EXTRACT)
                } finally {
                    TestDialogManager.setTestInputDialog(old)
                }
                assertEquals("3 + 4", source.editor.selectionModel.selectedText)
                assertEquals(REFACTOR_SOURCE, source.editor.document.text)
                assertEquals(REFACTOR_SOURCE, Files.readString(source.file.toNioPath()))
            }
        }

    fun testExtractFunctionUsesTheReviewedNameAndChangesOnlyTheAuthoredBuffer() =
        withSources(mapOf("Refactor.sarga" to REFACTOR_SOURCE)) { studio, directory ->
            val source = open(directory.resolve("Refactor.sarga"))
            selectText(source.editor, "3 + 4")
            select("Extract Sarga Declaration") { labels -> labels.single { it == "Function" } }
            val old = TestDialogManager.setTestInputDialog { "  computeHeat  " }
            try {
                invoke(source, studio, IntellijSourceAction.EXTRACT, Messages.YES) {
                    assertTrue(it.contains("computeHeat"))
                }
            } finally {
                TestDialogManager.setTestInputDialog(old)
            }
            assertTrue(
                source.editor.document.text
                    .contains("fun computeHeat"),
            )
            assertTrue(
                source.editor.document.text
                    .contains("return computeHeat()"),
            )
            assertEquals(REFACTOR_SOURCE, Files.readString(source.file.toNioPath()))
        }

    fun testRenameWithDismissedOrWhitespaceNameDoesNotRequestAPreview() =
        withSources(mapOf("Review.sarga" to REVIEW_SOURCE, "Peer.sarga" to PEER_SOURCE)) { studio, directory ->
            val peer = open(directory.resolve("Peer.sarga"))
            val source = open(directory.resolve("Review.sarga"))
            moveCaret(source.editor, "reviewShade")
            for (name in listOf(null, "", " ", "    ")) {
                val old =
                    TestDialogManager.setTestInputDialog { detail ->
                        assertEquals("New declaration name", detail)
                        name
                    }
                try {
                    withoutReview(source, studio, IntellijSourceAction.RENAME)
                } finally {
                    TestDialogManager.setTestInputDialog(old)
                }
                assertEquals(PEER_SOURCE, peer.editor.document.text)
                assertEquals(REVIEW_SOURCE, source.editor.document.text)
            }
        }

    fun testDeclinedInlineScopeDoesNotTouchTheDeclarationOrAnyUse() =
        withSources(mapOf("Refactor.sarga" to REFACTOR_SOURCE)) { studio, directory ->
            val source = open(directory.resolve("Refactor.sarga"))
            selectText(source.editor, "radius", last = true)
            select("Inline Sarga Symbol", exit = DialogWrapper.CANCEL_EXIT_CODE) { labels ->
                assertEquals(listOf("Selected use", "All uses in scope"), labels)
                labels.first()
            }
            withoutReview(source, studio, IntellijSourceAction.INLINE)
            assertEquals(REFACTOR_SOURCE, source.editor.document.text)
        }

    fun testSelectedInlineUseKeepsTheUnselectedUseAndItsLocalDeclaration() =
        withSources(
            mapOf(
                "Refactor.sarga" to
                    "package example\nfun angled(): String {\n    val radius = \"studio\"\n    return radius + radius\n}\n",
            ),
        ) { studio, directory ->
            val source = open(directory.resolve("Refactor.sarga"))
            selectText(source.editor, "radius", last = true)
            select("Inline Sarga Symbol") { labels -> labels.single { it == "Selected use" } }
            invoke(source, studio, IntellijSourceAction.INLINE, Messages.YES) {
                assertTrue(it.contains("studio"))
            }
            val value = source.editor.document.text
            assertTrue(value.contains("val radius = \"studio\""))
            assertTrue(value.contains("return radius +"))
            assertTrue(value.contains("as kotlin.String"))
        }

    fun testDeclinedGenerateMembersKeepsTheExistingClassDeclaration() =
        withSources(mapOf("Members.sarga" to MEMBERS_SOURCE)) { studio, directory ->
            val source = open(directory.resolve("Members.sarga"))
            selectText(source.editor, "DefaultLighting")
            select("Generate Sarga Members", exit = DialogWrapper.CANCEL_EXIT_CODE) { labels ->
                labels.single { it.contains("shade") }
            }
            withoutReview(source, studio, IntellijSourceAction.GENERATE_MEMBERS)
            assertEquals(MEMBERS_SOURCE, source.editor.document.text)
            assertEquals(MEMBERS_SOURCE, Files.readString(source.file.toNioPath()))
        }

    fun testDeclinedMoveDestinationRetainsBothDocumentsWithTheirOriginalDeclarations() =
        withSources(
            mapOf("Refactor.sarga" to REFACTOR_SOURCE, "Destination.sarga" to DESTINATION_SOURCE),
        ) { studio, directory ->
            val destination = open(directory.resolve("Destination.sarga"))
            val source = open(directory.resolve("Refactor.sarga"))
            selectText(source.editor, "movableShade")
            select("Move Sarga Declaration", exit = DialogWrapper.CANCEL_EXIT_CODE) { labels ->
                labels.single { it.endsWith("/Destination.sarga") }
            }
            withoutReview(source, studio, IntellijSourceAction.MOVE)
            assertEquals(REFACTOR_SOURCE, source.editor.document.text)
            assertEquals(DESTINATION_SOURCE, destination.editor.document.text)
        }

    private fun withoutReview(
        source: OpenSource,
        studio: ProjectSnapshot,
        action: IntellijSourceAction,
    ) {
        val (anchor) = awaitContext(source, studio, action)
        val old = TestDialogManager.setTestDialog { detail -> error("Unexpected edit review: $detail") }
        try {
            interact { project.service<IntellijMenuContext>().invoke(anchor, action.id) }
        } finally {
            TestDialogManager.setTestDialog(old)
        }
    }

    fun testSelectedImplementationOpensTheExactSecondAuthoredCandidate() =
        withSources(IMPLEMENTATIONS) { studio, directory ->
            val contract = open(directory.resolve("PreviewShape.sarga"))
            moveCaret(contract.editor, "PreviewShape")
            val (anchor, context) = awaitContext(contract, studio, IntellijSourceAction.IMPLEMENTATION)
            val chosen =
                context.actions
                    .single { it.id == IntellijSourceAction.IMPLEMENTATION.id }
                    .candidates
                    .single()
            select("Go to Sarga Implementation") { labels ->
                assertEquals(2, labels.size)
                labels.single { it.contains("HarbourShape.sarga · line 2") }
            }
            interact {
                project.service<IntellijSourceActions>().perform(
                    IntellijSourceAction.IMPLEMENTATION,
                    anchor,
                    chosen.target,
                    context.scope.preferredTarget,
                )
            }
            val manager = FileEditorManager.getInstance(project)
            assertEquals(directory.resolve("HarbourShape.sarga"), manager.selectedFiles.single().toNioPath())
            val editor = checkNotNull(manager.selectedTextEditor)
            assertEquals(1, editor.document.getLineNumber(editor.caretModel.offset))
            assertEquals(IMPLEMENTATIONS.getValue("HarbourShape.sarga"), editor.document.text)
        }

    fun testMovingTheCaretDuringImplementationSelectionDoesNotOpenTheStaleResult() =
        withSources(IMPLEMENTATIONS) { studio, directory ->
            val contract = open(directory.resolve("PreviewShape.sarga"))
            moveCaret(contract.editor, "PreviewShape")
            val (anchor, context) = awaitContext(contract, studio, IntellijSourceAction.IMPLEMENTATION)
            val chosen =
                context.actions
                    .single { it.id == IntellijSourceAction.IMPLEMENTATION.id }
                    .candidates
                    .single()
            select("Go to Sarga Implementation") { labels ->
                contract.editor.caretModel.moveToOffset(0)
                labels.single { it.contains("HarbourShape.sarga · line 2") }
            }
            val issue =
                interact {
                    runCatching {
                        project.service<IntellijSourceActions>().perform(
                            IntellijSourceAction.IMPLEMENTATION,
                            anchor,
                            chosen.target,
                            context.scope.preferredTarget,
                        )
                    }.exceptionOrNull()
                }
            assertEquals(STALE_SARGA_EDIT, issue?.message)
            assertEquals(contract.file, FileEditorManager.getInstance(project).selectedFiles.single())
            assertEquals(IMPLEMENTATIONS.getValue("PreviewShape.sarga"), contract.editor.document.text)
        }

    fun testTheCompatibilityRangeKeepsItsExactTextAndRejectsADifferentOpenDocument() =
        withSources(mapOf("Review.sarga" to REVIEW_SOURCE, "Peer.sarga" to PEER_SOURCE)) { studio, directory ->
            val source = open(directory.resolve("Review.sarga"))
            selectText(source.editor, "reviewShade")
            val range = source.editor.selectedRange()
            val document = source.editor.document
            val anchor =
                IntellijActionAnchor(
                    source.file,
                    null,
                    studio.workspace,
                    IntellijActionSource(document, document.modificationStamp, range),
                )
            val current = project.service<IntellijSourceActions>()
            assertEquals(range, current.currentSource(anchor).range)
            assertEquals("reviewShade", document.text.substring(range.start, range.end))
            val peer = open(directory.resolve("Peer.sarga"))
            assertEquals(STALE_SARGA_EDIT, runCatching { current.currentSource(anchor) }.exceptionOrNull()?.message)
            assertSame(peer.editor, FileEditorManager.getInstance(project).selectedTextEditor)
            assertEquals(REVIEW_SOURCE, Files.readString(source.file.toNioPath()))
        }

    fun testDeclinedRefactoringSwitchesToItsSdkTargetBeforeTheNativeReview() =
        withSources(mapOf("Review.sarga" to REVIEW_SOURCE)) { studio, directory ->
            val source = open(directory.resolve("Review.sarga"))
            moveCaret(source.editor, "label")
            val action = IntellijSourceAction.ORGANIZE_IMPORTS
            val (anchor, context) = awaitContext(source, studio, action)
            val owner =
                checkNotNull(
                    context.actions
                        .single { it.id == action.id }
                        .candidates
                        .single()
                        .target,
                )
            val other = studio.targets.single { it.ref.target != owner.target }.ref
            interact { requests.read { it.selectTarget(other) } }
            val reviews = mutableListOf<String>()
            val previous =
                TestDialogManager.setTestDialog { prompt ->
                    reviews += prompt
                    Messages.NO
                }
            try {
                interact { project.service<IntellijSourceActions>().perform(action, anchor, owner, other) }
            } finally {
                TestDialogManager.setTestDialog(previous)
            }
            assertTrue(reviews.single().contains("import java.io.File"))
            assertEquals(owner, interact { requests.read { it.currentProject(studio.workspace) } }.active)
            assertEquals(REVIEW_SOURCE, source.editor.document.text)
        }

    fun testOrganizingAlreadyCleanImportsReportsNoChangesThroughTheNormalAction() =
        withSources(
            mapOf("Review.sarga" to "package example\nimport java.net.URI\nfun label(source: URI) = source.path\n"),
        ) { studio, directory ->
            val source = open(directory.resolve("Review.sarga"))
            val original = source.editor.document.text
            val action = IntellijSourceAction.ORGANIZE_IMPORTS
            val (anchor, context) = awaitContext(source, studio, action)
            val target =
                context.actions
                    .single { it.id == action.id }
                    .candidates
                    .single()
                    .target
            val feedback = mutableListOf<String>()
            val previous =
                TestDialogManager.setTestDialog { prompt ->
                    feedback += prompt
                    Messages.NO
                }
            try {
                interact {
                    project.service<IntellijSourceActions>().perform(
                        action,
                        anchor,
                        target,
                        context.scope.preferredTarget,
                    )
                }
            } finally {
                TestDialogManager.setTestDialog(previous)
            }
            assertEquals(listOf("Sarga found no changes for Organize Imports."), feedback)
            assertEquals(original, source.editor.document.text)
            assertEquals(original, Files.readString(source.file.toNioPath()))
        }

    fun testAnUnknownRenameLocationCannotApplyAnEditToAnotherOpenDeclaration() =
        withSources(mapOf("Review.sarga" to REVIEW_SOURCE, "Peer.sarga" to PEER_SOURCE)) { studio, directory ->
            val peer = open(directory.resolve("Peer.sarga"))
            val source = open(directory.resolve("Review.sarga"))
            source.editor.caretModel.moveToOffset(source.editor.document.textLength)
            val action = IntellijSourceAction.RENAME
            val (anchor, context) = awaitContext(source, studio, action)
            val target =
                context.actions
                    .single { it.id == action.id }
                    .candidates
                    .single()
                    .target
            val input = TestDialogManager.setTestInputDialog { "anotherShade" }
            val dialogs =
                TestDialogManager.setTestDialog {
                    error(
                        "An empty selection should not produce a rename review: $it",
                    )
                }
            try {
                val failure =
                    interact {
                        runCatching {
                            project.service<IntellijSourceActions>().perform(
                                action,
                                anchor,
                                target,
                                context.scope.preferredTarget,
                            )
                        }.exceptionOrNull()
                    }
                assertEquals("Sarga could not rename the declaration at this source position.", failure?.message)
            } finally {
                TestDialogManager.setTestDialog(dialogs)
                TestDialogManager.setTestInputDialog(input)
            }
            assertEquals(REVIEW_SOURCE, source.editor.document.text)
            assertEquals(PEER_SOURCE, peer.editor.document.text)
        }

    fun testSelectingMoveDestinationAndClosingItCannotApplyTheReviewedOriginEdit() =
        withSources(
            mapOf("Refactor.sarga" to REFACTOR_SOURCE, "Destination.sarga" to DESTINATION_SOURCE),
        ) { studio, directory ->
            val destination = open(directory.resolve("Destination.sarga"))
            val source = open(directory.resolve("Refactor.sarga"))
            moveCaret(source.editor, "movableShade")
            val action = IntellijSourceAction.MOVE
            val (anchor, context) = awaitContext(source, studio, action)
            val target =
                context.actions
                    .single { it.id == action.id }
                    .candidates
                    .single()
                    .target
            select("Move Sarga Declaration") { choices ->
                FileEditorManager.getInstance(project).closeFile(destination.file)
                choices.single { it == destination.file.path }
            }
            val reviews =
                TestDialogManager.setTestDialog {
                    error(
                        "A closed destination must not request an edit review: $it",
                    )
                }
            try {
                val failure =
                    interact {
                        runCatching {
                            project.service<IntellijSourceActions>().perform(
                                action,
                                anchor,
                                target,
                                context.scope.preferredTarget,
                            )
                        }.exceptionOrNull()
                    }
                assertEquals(STALE_SARGA_EDIT, failure?.message)
            } finally {
                TestDialogManager.setTestDialog(reviews)
            }
            assertEquals(REFACTOR_SOURCE, source.editor.document.text)
            assertEquals(DESTINATION_SOURCE, Files.readString(destination.file.toNioPath()))
        }

    fun testSargaFormatDispatchesTheRegisteredNativeActionForTheSelectedEditor() =
        withSources(
            mapOf("Review.sarga" to "package example\n\nfun card( value:Int )=value+1\n"),
        ) { studio, directory ->
            val source = open(directory.resolve("Review.sarga"))
            val original = source.editor.document.text
            moveCaret(source.editor, "card")
            val action = IntellijSourceAction.FORMAT
            val (anchor, context) = awaitContext(source, studio, action)
            val target =
                context.actions
                    .single { it.id == action.id }
                    .candidates
                    .single()
                    .target
            val native = checkNotNull(ActionManager.getInstance().getAction(checkNotNull(action.nativeId)))
            val dispatched = CompletableDeferred<AnActionEvent>()
            ApplicationManager.getApplication().messageBus.connect(testRootDisposable).subscribe(
                AnActionListener.TOPIC,
                object : AnActionListener {
                    override fun beforeActionPerformed(
                        action: AnAction,
                        event: AnActionEvent,
                    ) {
                        if (action === native) dispatched.complete(event)
                    }
                },
            )
            interact {
                project.service<IntellijSourceActions>().perform(
                    action,
                    anchor,
                    target,
                    context.scope.preferredTarget,
                )
            }
            assertEquals(ActionPlaces.EDITOR_POPUP, interact { withTimeout(8_000) { dispatched.await() } }.place)
            assertEquals(original, Files.readString(source.file.toNioPath()))
            assertSame(source.editor, FileEditorManager.getInstance(project).selectedTextEditor)
        }

    fun testMoveDestinationPickerOmitsOpenNonSargaDocumentsEvenWithinTheSelectedSourceRoot() =
        withSources(
            mapOf(
                "Refactor.sarga" to REFACTOR_SOURCE,
                "Destination.sarga" to DESTINATION_SOURCE,
                "Notes.txt" to "Notes about Course material lighting.\n",
            ),
        ) { studio, directory ->
            val plain = open(directory.resolve("Notes.txt"))
            val destination = open(directory.resolve("Destination.sarga"))
            val source = open(directory.resolve("Refactor.sarga"))
            selectText(source.editor, "movableShade")
            select("Move Sarga Declaration", exit = DialogWrapper.CANCEL_EXIT_CODE) { labels ->
                assertFalse(labels.any { it == plain.file.path })
                labels.single { it == destination.file.path }
            }
            withoutReview(source, studio, IntellijSourceAction.MOVE)
            assertEquals(REFACTOR_SOURCE, source.editor.document.text)
            assertEquals(DESTINATION_SOURCE, destination.editor.document.text)
            assertEquals("Notes about Course material lighting.\n", plain.editor.document.text)
        }

    private fun awaitContext(
        source: OpenSource,
        studio: ProjectSnapshot,
        action: IntellijSourceAction,
    ): Pair<IntellijActionAnchor, IntellijActionContext> {
        val editor = source.editor
        val snapshot =
            IntellijActionSource(
                editor.document,
                editor.document.modificationStamp,
                editor.selectedRange(),
                editor.caretModel.offset,
            )
        val anchor = IntellijActionAnchor(source.file, null, studio.workspace, snapshot)
        return interact {
            withTimeout(20_000) {
                var context: IntellijActionContext? = null
                while (context?.actions?.none { it.id == action.id && it.candidates.isNotEmpty() } != false) {
                    context = runCatching { requests.actionContext(checkNotNull(anchor.request(requests))) }.getOrNull()
                    if (context?.actions?.any { it.id == action.id && it.candidates.isNotEmpty() } != true) delay(50)
                }
                anchor to checkNotNull(context)
            }
        }
    }

    private fun withSources(
        files: Map<String, String>,
        dialect: SourceDialect = SourceDialect.KOTLIN,
        verify: (ProjectSnapshot, Path) -> Unit,
    ) {
        assertTrue(GraphicsEnvironment.isHeadless())
        environmentPath("SARGA_SDK_EXECUTABLE")
        val scratch = Files.createTempDirectory("sarga-intellij-source-actions-").toRealPath()
        try {
            val studio =
                if (dialect == SourceDialect.JAVA) {
                    openJavaWorkspace(scratch)
                } else {
                    interact { seedPreviewStudio(requests, scratch) }
                }
            val root = Path.of(studio.workspace.root)
            val directory = root.resolve("src/main/sarga/example")
            for ((name, content) in files) Files.writeString(directory.resolve(name), content)
            val folder = checkNotNull(VfsUtil.findFile(root, true))
            ModuleRootModificationUtil.addContentRoot(module, folder)
            try {
                verify(studio, directory)
            } finally {
                val editors = FileEditorManager.getInstance(project)
                editors.openFiles.filter { it.toNioPath().startsWith(root) }.forEach(editors::closeFile)
                ModuleRootModificationUtil.updateModel(module) { model ->
                    model.contentEntries.firstOrNull { it.file == folder }?.let(model::removeContentEntry)
                }
            }
        } finally {
            scratch.toFile().deleteRecursively()
        }
    }

    private fun openJavaWorkspace(root: Path): ProjectSnapshot {
        Files.createDirectories(root.resolve("src/main/sarga/example"))
        Files.createDirectories(root.resolve("src/main/kotlin"))
        Files.writeString(root.resolve("settings.gradle.kts"), "rootProject.name = \"gear-preview\"\n")
        Files.writeString(root.resolve("gradle.properties"), "sarga.dialect=java\n")
        Files.writeString(
            root.resolve("sarga.project.json"),
            """
            {
              "schemaVersion": 1,
              "dialect": "java",
              "projects": [{"projectPath":":","directory":""}],
              "targets": [{
                "id": ":main",
                "kind": "MODEL",
                "providerClass": "example.GearPreview",
                "sourceRoots": [{"id":"main","sargaRoot":"src/main/sarga","kotlinRoot":"src/main/kotlin","dialect":"java"}]
              }]
            }
            """.trimIndent(),
        )
        return interact { requests.read { it.openProject(OpenProject(root.toUri())) } }
    }

    private fun open(path: Path): OpenSource {
        val file = checkNotNull(VfsUtil.findFile(path, true))
        val editors = FileEditorManager.getInstance(project)
        return OpenSource(file, checkNotNull(editors.openTextEditor(OpenFileDescriptor(project, file, 0), true)))
    }

    private fun append(
        editor: Editor,
        text: String,
    ) {
        WriteCommandAction.runWriteCommandAction(
            project,
        ) { editor.document.insertString(editor.document.textLength, text) }
    }

    private fun moveCaret(
        editor: Editor,
        symbol: String,
    ) = editor.caretModel.moveToOffset(editor.document.text.indexOf(symbol) + 1)

    private fun selectText(
        editor: Editor,
        snippet: String,
        last: Boolean = false,
    ) {
        val text = editor.document.text
        val start = if (last) text.lastIndexOf(snippet) else text.indexOf(snippet)
        assertTrue(start >= 0)
        editor.caretModel.moveToOffset(start)
        editor.selectionModel.setSelection(start, start + snippet.length)
    }

    private data class OpenSource(
        val file: VirtualFile,
        val editor: Editor,
    )

    private companion object {
        val IMPLEMENTATIONS =
            mapOf(
                "PreviewShape.sarga" to "package example\ninterface PreviewShape { fun render(): Int }\n",
                "BeaconShape.sarga" to
                    "package example\nclass BeaconShape : PreviewShape { override fun render() = 1 }\n",
                "HarbourShape.sarga" to
                    "package example\nclass HarbourShape : PreviewShape { override fun render() = 2 }\n",
            )
        val REVIEW_SOURCE =
            """
            package example
            import java.io.File
            import java.net.URI as Url
            import java.time.Instant
            fun label(input: Url) = "${'$'}input at ${'$'}{Instant.EPOCH}"
            fun reviewShade() = 1
            fun sameFileShades() = reviewShade() + reviewShade()
            """.trimIndent() + "\n"
        const val PEER_SOURCE = "package example\nfun peerShade() = reviewShade()\n"
        const val JAVA_SOURCE =
            "package example;\nimport java.util.Objects;\nimport java.io.File;\npublic class GearPreview {}\n"
        val REFACTOR_SOURCE =
            """
            package example
            fun heat(): Int {
                return 3 + 4
            }
            private fun movableShade() = 9
            fun angled(): String {
                val radius = "studio"
                return radius
            }
            """.trimIndent() + "\n"
        const val DESTINATION_SOURCE = "package example\nfun destinationAnchor() = 2\n"
        const val MEMBERS_SOURCE =
            "package example\ninterface Lighting { fun shade(): Int }\nclass DefaultLighting : Lighting {\n}\n"
    }
}
