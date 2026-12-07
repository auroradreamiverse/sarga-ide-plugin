package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.EditorActionSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.EditorEditCandidate
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Range
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceMatch
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceSpan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import com.google.gson.JsonElement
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
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.TextEdit
import org.eclipse.lsp4j.VersionedTextDocumentIdentifier
import java.nio.file.Files
import java.nio.file.Path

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

        fun invoke(action: IntellijSourceAction): String? {
            val anchor =
                IntellijActionAnchor(
                    file,
                    null,
                    workspace,
                    IntellijActionSource(editor.document, editor.document.modificationStamp, selected, caret),
                )
            return interact {
                runCatching {
                    controls.perform(
                        action,
                        anchor,
                        target,
                        target,
                    )
                }.exceptionOrNull()?.message
            }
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
