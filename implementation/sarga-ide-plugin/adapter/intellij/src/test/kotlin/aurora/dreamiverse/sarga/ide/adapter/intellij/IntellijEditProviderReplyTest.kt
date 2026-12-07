package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CapabilitySet
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.EditorActionSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.EditorEditCandidate
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Range
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceMatch
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceSpan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetModel
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import com.google.gson.JsonElement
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
import org.eclipse.lsp4j.ImplementationParams
import org.eclipse.lsp4j.Location
import org.eclipse.lsp4j.LocationLink
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.RenameParams
import org.eclipse.lsp4j.ResourceOperation
import org.eclipse.lsp4j.TextDocumentEdit
import org.eclipse.lsp4j.TextEdit
import org.eclipse.lsp4j.VersionedTextDocumentIdentifier
import org.eclipse.lsp4j.WorkspaceEdit
import org.eclipse.lsp4j.jsonrpc.messages.Either
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import org.eclipse.lsp4j.Range as LspRange

internal class IntellijEditProviderReplyTest : IntellijNativeReplyTestCase() {
    private val controls get() = project.service<IntellijSourceActions>()
    private val missing = Diagnostic("STALE_DOCUMENT", "error", "Refresh the saved source review.", null, null, null)

    fun testOrganizeImportsReviewsTheWholeDocumentAndAppliesOnlyAnExactSecondPreview() =
        withSource { fixture ->
            fixture.preview("organizeImports", EditorActionSelection(), "imports-r1")
            fixture.preview(
                "organizeImports",
                EditorActionSelection(reviewedPreviewRevision = "imports-r1"),
                "imports-r1",
            )
            val reviewed =
                withReview({ note ->
                    assertTrue(note.contains("Before: import java.io.File"))
                    assertTrue(note.contains("After: (remove)"))
                    Messages.YES
                }) { fixture.invoke(IntellijSourceAction.ORGANIZE_IMPORTS) }
            assertNull(reviewed)
            assertFalse(
                fixture.editor.document.text
                    .contains("import java.io.File"),
            )
            assertTrue(
                fixture.editor.document.text
                    .contains("import java.net.URI as Url"),
            )
            assertEquals(fixture.original, Files.readString(fixture.path))
        }

    fun testOrganizeImportsCannotApplyAReviewWithoutAnExactNonblankRevision() =
        withSource { fixture ->
            for (revision in listOf(null, "", "  ")) {
                fixture.preview("organizeImports", EditorActionSelection(), revision)
                val result = withReview({ Messages.YES }) { fixture.invoke(IntellijSourceAction.ORGANIZE_IMPORTS) }
                assertEquals(STALE_SARGA_EDIT, result)
                fixture.assertUntouched()
            }
        }

    fun testOrganizeImportsRejectsATamperedSecondPreviewWithoutEditingTheBuffer() =
        withSource { fixture ->
            val reviewed = EditorActionSelection(reviewedPreviewRevision = "imports-r1")
            val cases =
                listOf(
                    Triple("imports-r2", fixture.removeImport(), emptyList()),
                    Triple(
                        "imports-r1",
                        fixture.removeImport(replacement = "import java.io.RandomAccessFile"),
                        emptyList(),
                    ),
                    Triple("imports-r1", fixture.removeImport(), listOf(missing.copy(severity = "warning"))),
                    Triple("imports-r1", fixture.removeImport(), listOf(missing)),
                )
            for ((revision, changes, issues) in cases) {
                fixture.preview("organizeImports", EditorActionSelection(), "imports-r1")
                fixture.preview("organizeImports", reviewed, revision, changes, issues)
                val result = withReview({ Messages.YES }) { fixture.invoke(IntellijSourceAction.ORGANIZE_IMPORTS) }
                assertEquals(if (missing in issues) missing.description() else STALE_SARGA_EDIT, result)
                fixture.assertUntouched()
            }
        }

    fun testPreviewErrorsAreReportedAsSdkDiagnosticsAndCannotReachApplyReview() =
        withSource { fixture ->
            val secondary =
                missing.copy(
                    code = "CLOSED_SOURCE",
                    severity = "ERROR",
                    message = "Reopen the authored document.",
                )
            val note =
                missing.copy(
                    code = "UNUSED_IMPORT",
                    severity = "warning",
                    message = "One unused import was found.",
                )
            fixture.preview(
                "organizeImports",
                EditorActionSelection(),
                "imports-r1",
                issues = listOf(missing, note, secondary),
            )
            val failure =
                withReview({ message -> error("Invalid edit reached approval: $message") }) {
                    fixture.invoke(IntellijSourceAction.ORGANIZE_IMPORTS)
                }
            assertEquals(listOf(missing, secondary).joinToString("\n", transform = Diagnostic::description), failure)
            fixture.assertUntouched()
        }

    fun testExtractRetainsTheSelectedKindNameAndEditorRangeForVariableAndFunction() =
        withSource { fixture ->
            for ((label, kind) in listOf("Variable" to "variable", "Function" to "function")) {
                select("Extract Sarga Declaration") { candidates ->
                    assertEquals(listOf("Variable", "Function"), candidates)
                    label
                }
                fixture.preview("extract", EditorActionSelection(declarationKind = kind, name = "newName"), null)
                val result =
                    withInput("  newName  ") {
                        withReview({ note ->
                            assertTrue(note.contains("Before: import java.io.File"))
                            Messages.NO
                        }) { fixture.invoke(IntellijSourceAction.EXTRACT) }
                    }
                assertNull(result)
                fixture.assertUntouched()
            }
        }

    fun testCancelledExtractKindOrBlankAndMissingNamesNeverRequestAPreview() =
        withSource { fixture ->
            select("Extract Sarga Declaration", DialogWrapper.CANCEL_EXIT_CODE) { it.last() }
            assertNull(fixture.invoke(IntellijSourceAction.EXTRACT))
            for (name in listOf(null, "", "   ")) {
                select("Extract Sarga Declaration") { it.first() }
                assertNull(withInput(name) { fixture.invoke(IntellijSourceAction.EXTRACT) })
            }
            fixture.assertUntouched()
        }

    fun testGeneratedMembersAreRestrictedToSameTypeAndSdkCandidateKind() =
        withSource { fixture ->
            val proposals =
                listOf(
                    fixture.proposal("implement", "Implement display", "course-type"),
                    fixture.proposal("override", "Override tick", "another-type"),
                    fixture.proposal("inline", "Inline helper", "course-type").copy(kind = "inline"),
                )
            fixture.context(proposals)
            select("Generate Sarga Members") { labels ->
                assertEquals(listOf("Implement display", "Override tick"), labels)
                labels.first()
            }
            fixture.preview(
                "generateMembers",
                EditorActionSelection(typeSymbolId = "course-type", memberIds = listOf("implement")),
                null,
            )
            assertNull(withReview({ Messages.NO }) { fixture.invoke(IntellijSourceAction.GENERATE_MEMBERS) })
            fixture.assertUntouched()
        }

    fun testGeneratedMembersWithoutProviderCandidatesAndCancelledChoiceNeverEditTheSource() =
        withSource { fixture ->
            fixture.context(listOf(fixture.proposal("inline", "Inline helper", "course-type").copy(kind = "inline")))
            assertEquals(
                "Sarga found no members to generate at the selection.",
                fixture.invoke(IntellijSourceAction.GENERATE_MEMBERS),
            )
            fixture.context(listOf(fixture.proposal("implement", "Implement display", "course-type")))
            select("Generate Sarga Members", DialogWrapper.CANCEL_EXIT_CODE) { it.single() }
            assertNull(fixture.invoke(IntellijSourceAction.GENERATE_MEMBERS))
            fixture.assertUntouched()
        }

    fun testInlineDistinguishesSelectedUseFromAllUsesAndRequiresAnExactSdkSymbol() =
        withSource { fixture ->
            for ((label, scope) in listOf("Selected use" to "selected", "All uses in scope" to "allInScope")) {
                fixture.context(symbol = fixture.symbol)
                select("Inline Sarga Symbol") { candidates -> candidates.single { it == label } }
                fixture.preview(
                    "inline",
                    EditorActionSelection(symbolId = fixture.symbol.symbolId, usage = scope),
                    null,
                )
                assertNull(withReview({ Messages.NO }) { fixture.invoke(IntellijSourceAction.INLINE) })
            }
            for (reported in listOf(null, fixture.symbol.copy(symbolId = null))) {
                fixture.context(symbol = reported)
                assertEquals("Select a Sarga symbol for this action.", fixture.invoke(IntellijSourceAction.INLINE))
            }
            fixture.assertUntouched()
        }

    fun testImplementationLinkOpensTheSelectionRangeInsideTheReportedDeclaration() =
        withSource { fixture ->
            val declaration = LspRange(Position(0, 0), Position(3, 0))
            val selection = LspRange(Position(2, 7), Position(2, 11))
            fixture.implementation(
                Either.forRight(listOf(LocationLink(fixture.path.toUri().toString(), declaration, selection))),
            )
            assertNull(fixture.invoke(IntellijSourceAction.IMPLEMENTATION))
            assertEquals(fixture.editor.document.getLineStartOffset(2) + 7, fixture.editor.caretModel.offset)
            fixture.assertUntouched()
        }

    fun testImplementationOffersExactLinksAndKeepsTheCaretUntilAChoiceIsAccepted() =
        withSource { fixture ->
            val caret = fixture.editor.caretModel.offset
            val links =
                listOf(1, 2).map { line ->
                    val range = LspRange(Position(line, 7), Position(line, 11))
                    LocationLink(fixture.path.toUri().toString(), range, range)
                }
            fixture.implementation(Either.forRight(links))
            select("Go to Sarga Implementation", DialogWrapper.CANCEL_EXIT_CODE) { labels ->
                assertEquals(links.map { "${it.targetUri} · line ${it.targetSelectionRange.start.line + 1}" }, labels)
                labels.last()
            }
            assertNull(fixture.invoke(IntellijSourceAction.IMPLEMENTATION))
            assertEquals(caret, fixture.editor.caretModel.offset)
            fixture.assertUntouched()
        }

    fun testImplementationReportsAnEmptyNativeResultWithoutReusingAnEarlierLocation() =
        withSource { fixture ->
            val empty: List<Either<List<Location>, List<LocationLink>>?> =
                listOf(null, Either.forLeft(emptyList()), Either.forRight(emptyList()))
            for (response in empty) {
                fixture.implementation(response)
                val message =
                    withReview({ note ->
                        assertEquals("Sarga found no implementation at the current selection.", note)
                        Messages.OK
                    }) { fixture.invoke(IntellijSourceAction.IMPLEMENTATION) }
                assertNull(message)
                fixture.assertUntouched()
            }
        }

    fun testImplementationRejectsALinkToARemovedFile() =
        withSource { fixture ->
            val range = LspRange(Position(0, 0), Position(0, 1))
            val uri =
                fixture.path
                    .resolveSibling("Removed.sarga")
                    .toUri()
                    .toString()
            fixture.implementation(Either.forRight(listOf(LocationLink(uri, range, range))))
            assertEquals(
                "The implementation source reported by Sarga is unavailable.",
                fixture.invoke(IntellijSourceAction.IMPLEMENTATION),
            )
            fixture.assertUntouched()
        }

    fun testImplementationRejectsAReplyWhenTheEditorSelectionChangesWhileItIsPending() =
        withSource { fixture ->
            val range = LspRange(Position(0, 0), Position(0, 7))
            val anchor = fixture.anchor()
            val document = fixture.editor.document
            nativeExchange("implementation") { payload ->
                fixture.checkImplementation(payload)
                val pending = CompletableFuture<Either<List<Location>, List<LocationLink>>>()
                com.intellij.openapi.application.ApplicationManager.getApplication().invokeLater {
                    fixture.editor.selectionModel.setSelection(
                        document.getLineStartOffset(2),
                        document.getLineEndOffset(2),
                    )
                    pending.complete(Either.forLeft(listOf(Location(fixture.path.toUri().toString(), range))))
                }
                pending
            }
            assertEquals(STALE_SARGA_EDIT, fixture.invoke(IntellijSourceAction.IMPLEMENTATION, anchor))
            assertEquals(document.getLineStartOffset(2), fixture.editor.selectionModel.selectionStart)
            fixture.assertUntouched()
        }

    fun testSourceNavigationRequiresAnOpenEditorAndExactDocumentIdentity() =
        withSource { fixture ->
            val anchor = fixture.anchor()
            val range = checkNotNull(anchor.source)
            val manager = FileEditorManager.getInstance(project)
            val differentDocument =
                com.intellij.openapi.editor.EditorFactory
                    .getInstance()
                    .createDocument(fixture.original)
            for (missing in listOf(
                anchor.copy(file = null),
                anchor.copy(source = null),
                anchor.copy(
                    source = range.copy(document = differentDocument, stamp = differentDocument.modificationStamp),
                ),
                anchor.copy(source = range.copy(caret = fixture.editor.caretModel.offset + 1)),
            )) {
                assertEquals(STALE_SARGA_EDIT, fixture.invoke(IntellijSourceAction.IMPLEMENTATION, missing))
            }
            manager.closeFile(fixture.file)
            assertEquals(STALE_SARGA_EDIT, fixture.invoke(IntellijSourceAction.IMPLEMENTATION, anchor))
        }

    fun testAnUnchangedSelectionCanStillNavigateWithoutALegacyCaretPin() =
        withSource { fixture ->
            val anchor = fixture.anchor()
            val range = LspRange(Position(1, 0), Position(1, 6))
            fixture.implementation(Either.forLeft(listOf(Location(fixture.path.toUri().toString(), range))))
            val withoutCaret = anchor.copy(source = checkNotNull(anchor.source).copy(caret = null))
            assertNull(fixture.invoke(IntellijSourceAction.IMPLEMENTATION, withoutCaret))
            assertEquals(fixture.editor.document.getLineStartOffset(1), fixture.editor.caretModel.offset)
            fixture.assertUntouched()
        }

    fun testSavedNavigationRejectsABufferEditedAfterTheMenuOpened() =
        withSource { fixture ->
            val anchor = fixture.anchor()
            val document = fixture.editor.document
            WriteCommandAction.runWriteCommandAction(
                project,
            ) { document.insertString(document.textLength, "// changed\n") }
            assertEquals(STALE_SARGA_EDIT, fixture.invoke(IntellijSourceAction.IMPLEMENTATION, anchor))
            assertEquals(fixture.original + "// changed\n", document.text)
            assertEquals(fixture.original, Files.readString(fixture.path))
        }

    fun testMoveRejectsAnOwnerThatWasRemovedOrReplacedBeforeDestinationDiscovery() =
        withSource { fixture ->
            for (owners in listOf(
                emptyList(),
                listOf(
                    fixture.owner(listOf(fixture.path.parent.toUri())).let {
                        it.copy(ref = it.ref.copy(graphFingerprint = "graph-r10"))
                    },
                ),
                listOf(fixture.owner(emptyList()), fixture.owner(listOf(fixture.path.parent.toUri()))),
            )) {
                fixture.context(symbol = fixture.symbol)
                fixture.targetSnapshot(owners)
                assertEquals(STALE_SARGA_EDIT, fixture.invoke(IntellijSourceAction.MOVE))
                fixture.assertUntouched()
            }
        }

    fun testMoveIgnoresUnusableSourceRootsAndOpenDocumentsOutsideTheDeclaredOwner() =
        withSource { fixture ->
            for (roots in listOf(
                emptyList(),
                listOf(java.net.URI("https://course.invalid/published")),
                listOf(fixture.path.toUri()),
                listOf(
                    fixture.path.parent
                        .resolve("other")
                        .toUri(),
                ),
            )) {
                fixture.context(symbol = fixture.symbol)
                fixture.targetSnapshot(listOf(fixture.owner(roots)))
                assertEquals(
                    "Open a destination file in the selected Sarga target.",
                    fixture.invoke(IntellijSourceAction.MOVE),
                )
                fixture.assertUntouched()
            }
        }

    fun testMovePickerLimitsCandidatesToTheOwnedSargaSourceRootAndKeepsTheExactDestinationRevision() =
        withSource { fixture ->
            val owner = Files.createDirectory(fixture.path.parent.resolve("lighting"))
            val eligible = Files.writeString(owner.resolve("Lights.sarga"), "package scene\n")
            val outside = Files.writeString(fixture.path.parent.resolve("Other.sarga"), "package scene\n")
            val notes = Files.writeString(owner.resolve("notes.txt"), "Keep the lighting notes.\n")
            val manager = FileEditorManager.getInstance(project)
            val opened = listOf(eligible, outside, notes).map { checkNotNull(VfsUtil.findFile(it, true)) }
            try {
                for (file in opened) manager.openTextEditor(OpenFileDescriptor(project, file, 0), true)
                manager.openTextEditor(
                    OpenFileDescriptor(project, fixture.file, fixture.editor.caretModel.offset),
                    true,
                )
                fixture.context(symbol = fixture.symbol)
                fixture.targetSnapshot(
                    listOf(fixture.owner(listOf(java.net.URI("https://course.invalid/foreign"), owner.toUri()))),
                )
                val target = opened.first()
                val contents =
                    checkNotNull(
                        com.intellij.openapi.fileEditor.FileDocumentManager
                            .getInstance()
                            .getCachedDocument(target),
                    )
                val version = interact { requests.client().getDocumentVersion(contents) }
                val end = contents.textLength
                val request =
                    EditorActionSelection(
                        symbolId = fixture.symbol.symbolId,
                        destination = SourceSpan(eligible.toUri(), version.toLong(), Range(end, end)),
                    )
                select("Move Sarga Declaration") { candidates ->
                    assertEquals(listOf(eligible.toString()), candidates)
                    candidates.single()
                }
                fixture.preview("move", request, "move-r9")
                assertNull(withReview({ Messages.NO }) { fixture.invoke(IntellijSourceAction.MOVE) })
                assertEquals("package scene\n", contents.text)
                assertEquals("package scene\n", Files.readString(eligible))
                assertEquals("Keep the lighting notes.\n", Files.readString(notes))
                fixture.assertUntouched()
            } finally {
                opened.forEach(manager::closeFile)
                listOf(eligible, outside, notes, owner).forEach(Files::delete)
            }
        }

    fun testInlineUsageCanBeDismissedWithoutClosingTheEditorOrRequestingAnEdit() =
        withSource { fixture ->
            fixture.context(symbol = fixture.symbol)
            select("Inline Sarga Symbol", DialogWrapper.CANCEL_EXIT_CODE) { labels ->
                assertEquals(listOf("Selected use", "All uses in scope"), labels)
                labels.last()
            }
            assertNull(fixture.invoke(IntellijSourceAction.INLINE))
            assertTrue(FileEditorManager.getInstance(project).isFileOpen(fixture.file))
            fixture.assertUntouched()
        }

    fun testNativeRenameWithoutAnAvailableDeclarationKeepsTheOriginalDocument() =
        withSource { fixture ->
            fixture.rename(null, "arrival")
            val problem = withInput(" arrival ") { fixture.invoke(IntellijSourceAction.RENAME) }
            assertEquals("Sarga could not rename the declaration at this source position.", problem)
            fixture.assertUntouched()
        }

    fun testNativeRenameCannotApplyAnUnversionedWorkspaceChange() =
        withSource { fixture ->
            val change = TextEdit(LspRange(Position(3, 4), Position(3, 12)), "arrival")
            fixture.rename(WorkspaceEdit(mapOf(fixture.path.toUri().toString() to listOf(change))), "arrival")
            val problem = withInput("arrival") { fixture.invoke(IntellijSourceAction.RENAME) }
            assertEquals("Sarga returned an edit without document versions.", problem)
            fixture.assertUntouched()
        }

    fun testNativeRenameRejectsANameChangeFromTheSecondPreviewOfTheSameDocumentVersion() =
        withSource { fixture ->
            fixture.rename(fixture.renameEdit("arrival"), "arrival")
            fixture.rename(fixture.renameEdit("departure"), "arrival")
            val problem =
                withInput("arrival") {
                    withReview({ note ->
                        assertTrue(note.contains("Before: entrance"))
                        assertTrue(note.contains("After: arrival"))
                        Messages.YES
                    }) { fixture.invoke(IntellijSourceAction.RENAME) }
                }
            assertEquals(STALE_SARGA_EDIT, problem)
            fixture.assertUntouched()
        }

    fun testNativeRenameCannotReuseAnEditorSelectionChangedWhileTheNameDialogWasOpen() =
        withSource { fixture ->
            val original = fixture.editor.caretModel.offset
            val note = withInputChangingSource(fixture, "arrival") { fixture.invoke(IntellijSourceAction.RENAME) }
            assertEquals(STALE_SARGA_EDIT, note)
            assertEquals(original + 1, fixture.editor.caretModel.offset)
            fixture.assertUntouched()
        }

    private fun <T> withInputChangingSource(
        fixture: EditFixture,
        name: String,
        exercise: () -> T,
    ): T {
        val prior =
            TestDialogManager.setTestInputDialog {
                fixture.editor.caretModel.moveToOffset(fixture.editor.caretModel.offset + 1)
                name
            }
        try {
            return exercise()
        } finally {
            TestDialogManager.setTestInputDialog(prior)
        }
    }

    private fun <T> withInput(
        value: String?,
        exercise: () -> T,
    ): T {
        val prior = TestDialogManager.setTestInputDialog { value }
        return try {
            exercise()
        } finally {
            TestDialogManager.setTestInputDialog(prior)
        }
    }

    private fun withSource(exercise: (EditFixture) -> Unit) {
        val root = Files.createTempDirectory("sarga-source-edits-").toRealPath()
        val path = root.resolve("Course.sarga")
        Files.writeString(
            path,
            "package scene\nimport java.io.File\nimport java.net.URI as Url\nfun entrance() = Url(\"course:arrival\")\n",
        )
        val dir = checkNotNull(VfsUtil.findFile(root, true))
        val file = checkNotNull(VfsUtil.findFile(path, true))
        val manager = FileEditorManager.getInstance(project)
        ModuleRootModificationUtil.addContentRoot(module, dir)
        try {
            val editor = checkNotNull(manager.openTextEditor(OpenFileDescriptor(project, file, 0), true))
            editor.caretModel.moveToOffset(editor.document.text.indexOf("entrance"))
            exercise(EditFixture(file, path, editor, root))
        } finally {
            manager.closeFile(file)
            ModuleRootModificationUtil.updateModel(module) { model ->
                model.contentEntries.firstOrNull { it.file == dir }?.let(model::removeContentEntry)
            }
            Files.delete(path)
            Files.delete(root)
        }
    }

    private inner class EditFixture(
        val file: VirtualFile,
        val path: Path,
        val editor: Editor,
        root: Path,
    ) {
        val original = editor.document.text
        private val caret = editor.caretModel.offset
        private val selected = Range(caret, caret)
        private val workspace = WorkspaceRef("course", root.toUri(), 9)
        private val target = TargetRef(workspace, ":course", "course", "sdk", "graph-r9", SourceDialect.KOTLIN)
        private val source = SourceSpan(path.toUri(), 1, selected, runSourceDigest(original))
        val symbol = SourceMatch("entrance", "function", source, null, "course::entrance")

        fun owner(roots: List<java.net.URI>) =
            TargetModel(
                target,
                roots,
                emptyList(),
                emptyList(),
                emptyList(),
                CapabilitySet(emptySet(), emptyMap(), "registered"),
            )

        fun targetSnapshot(owners: List<TargetModel>) =
            nativeRead(
                "currentProject",
                ProjectSnapshot(
                    workspace,
                    target.dialect,
                    owners,
                    target.takeIf { ref ->
                        owners.any {
                            it.ref ==
                                ref
                        }
                    },
                    emptyList(),
                ),
            ) {
                assertEquals(workspace, decode<WorkspaceRef>(it))
            }

        fun proposal(
            id: String,
            label: String,
            owner: String,
        ) = EditorEditCandidate("generateMembers", id, label, source, owner)

        fun context(
            candidates: List<EditorEditCandidate> = emptyList(),
            symbol: SourceMatch? = null,
        ) {
            nativeReply("authoringEditContext", mapOf("candidates" to candidates, "symbol" to symbol)) { payload ->
                assertSource(payload, selected)
            }
        }

        fun preview(
            action: String,
            options: EditorActionSelection,
            revision: String?,
            changes: IntellijVersionedEdit = removeImport(),
            issues: List<Diagnostic> = emptyList(),
        ) {
            nativeReply(
                "authoringEditPreview",
                mapOf("edit" to changes, "revision" to revision, "diagnostics" to issues),
            ) { payload ->
                assertSource(payload, if (action == "organizeImports") Range(0, original.length) else selected)
                assertEquals(action, payload.asJsonObject.get("action").asString)
                assertEquals(options, decode<EditorActionSelection>(payload.asJsonObject.get("selection")))
            }
        }

        fun removeImport(replacement: String = ""): IntellijVersionedEdit {
            val version = interact { requests.client().getDocumentVersion(editor.document) }
            val change = TextEdit(org.eclipse.lsp4j.Range(Position(1, 0), Position(2, 0)), replacement)
            val document = VersionedTextDocumentIdentifier(path.toUri().toString(), version)
            return IntellijVersionedEdit(listOf(IntellijDocumentEdit(document, listOf(change))), null)
        }

        fun anchor() =
            IntellijActionAnchor(
                file,
                null,
                workspace,
                IntellijActionSource(editor.document, editor.document.modificationStamp, selected, caret),
            )

        fun implementation(result: Either<List<Location>, List<LocationLink>>?) {
            nativeExchange("implementation") { payload ->
                checkImplementation(payload)
                CompletableFuture.completedFuture(result)
            }
        }

        fun rename(
            result: WorkspaceEdit?,
            name: String,
        ) {
            nativeExchange("rename") { payload ->
                val request = decode<RenameParams>(payload)
                assertEquals(path, Path.of(java.net.URI(request.textDocument.uri)))
                assertEquals(Position(3, 4), request.position)
                assertEquals(name, request.newName)
                CompletableFuture.completedFuture(result)
            }
        }

        fun renameEdit(replacement: String): WorkspaceEdit {
            val version = interact { requests.client().getDocumentVersion(editor.document) }
            val key = VersionedTextDocumentIdentifier(path.toUri().toString(), version)
            val change = TextEdit(LspRange(Position(3, 4), Position(3, 12)), replacement)
            return WorkspaceEdit(
                listOf(Either.forLeft<TextDocumentEdit, ResourceOperation>(TextDocumentEdit(key, listOf(change)))),
            )
        }

        fun checkImplementation(payload: JsonElement) {
            val request = decode<ImplementationParams>(payload)
            assertEquals(path, Path.of(java.net.URI(request.textDocument.uri)))
            assertEquals(Position(3, 4), request.position)
        }

        fun invoke(
            action: IntellijSourceAction,
            anchor: IntellijActionAnchor = anchor(),
        ): String? =
            interact {
                runCatching { controls.perform(action, anchor, target, target) }.exceptionOrNull()?.message
            }

        fun assertUntouched() {
            assertEquals(original, editor.document.text)
            assertEquals(original, Files.readString(path))
        }

        private fun assertSource(
            payload: JsonElement,
            range: Range,
        ) {
            val value = payload.asJsonObject
            assertEquals(path.toUri().toString(), value.get("uri").asString)
            assertEquals(range, decode<Range>(value.get("range")))
            assertEquals(target, decode<TargetRef>(value.get("target")))
        }
    }
}
