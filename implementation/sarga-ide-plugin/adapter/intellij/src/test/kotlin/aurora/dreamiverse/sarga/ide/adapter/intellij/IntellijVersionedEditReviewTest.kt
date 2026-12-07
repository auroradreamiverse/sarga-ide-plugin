package aurora.dreamiverse.sarga.ide.adapter.intellij

import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.editor.Document
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.roots.ModuleRootModificationUtil
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.TestDialogManager
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.util.ui.UIUtil
import org.eclipse.lsp4j.CreateFile
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range
import org.eclipse.lsp4j.ResourceOperation
import org.eclipse.lsp4j.TextDocumentEdit
import org.eclipse.lsp4j.TextEdit
import org.eclipse.lsp4j.VersionedTextDocumentIdentifier
import org.eclipse.lsp4j.WorkspaceEdit
import org.eclipse.lsp4j.jsonrpc.messages.Either
import java.nio.file.Files
import java.nio.file.Path

internal class IntellijVersionedEditReviewTest : IntellijSdkPlatformTestCase() {
    fun testVersionlessEditCannotChangeEitherOpenDocument() =
        withEditReview { review, first, second ->
            val changes = mapOf(first.file.url to listOf(replaceName("renewed")))
            expectFailure("Sarga returned an edit without document versions.") {
                review.plan(IntellijVersionedEdit(null, changes))
            }
            assertOriginals(first, second)
        }

    fun testPlatformResourceChangesAreRejectedBeforeAnyEditsCanBeApplied() {
        val create = CreateFile("file:///course/src/main/sarga/new-file.sarga")
        val versioned = WorkspaceEdit(listOf(Either.forRight<TextDocumentEdit, ResourceOperation>(create)))
        val failure = runCatching { IntellijVersionedEdit.fromNative(versioned) }.exceptionOrNull()
        assertEquals("Sarga returned a change outside the reviewable documents.", failure?.message)
    }

    fun testPlatformTextChangesKeepTheirNativeDocumentVersionAndRange() =
        withEditReview { review, first, second ->
            val native =
                WorkspaceEdit(
                    listOf(
                        Either.forLeft<TextDocumentEdit, ResourceOperation>(
                            TextDocumentEdit(first.identity, listOf(replaceName("harbour"))),
                        ),
                        Either.forLeft<TextDocumentEdit, ResourceOperation>(
                            TextDocumentEdit(second.identity, listOf(replaceName("departure"))),
                        ),
                    ),
                )
            val edits = IntellijVersionedEdit.fromNative(native)
            val built = interact { review.plan(edits) }
            assertEquals(listOf(first.version, second.version), built.map(ReviewedDocument::version))
            assertEquals(
                listOf("beacon", "beacon"),
                built.flatMap { it.replacements.map(ReviewedReplacement::original) },
            )
            assertEquals(
                listOf("harbour", "departure"),
                built.flatMap { it.replacements.map(ReviewedReplacement::text) },
            )
        }

    fun testMissingDocumentIdentityIsRejectedBeforeTheSecondOpenFileCanChange() =
        withEditReview { review, first, second ->
            val edit = plan(first.change(), IntellijDocumentEdit(null, listOf(replaceName("renewed"))))
            expectFailure("Sarga returned a change outside the reviewable documents.") { review.plan(edit) }
            assertOriginals(first, second)
        }

    fun testIncompleteDocumentVersionAndUnknownFileAreRejected() =
        withEditReview { review, first, second ->
            val unknown = first.identity.uri.replace("Beacon.sarga", "Missing.sarga")
            for (identity in listOf(
                VersionedTextDocumentIdentifier(first.identity.uri, null),
                VersionedTextDocumentIdentifier(unknown, first.version),
            )) {
                val edit = plan(IntellijDocumentEdit(identity, listOf(replaceName("renewed"))), second.change())
                expectFailure(STALE_SARGA_EDIT) { review.plan(edit) }
            }
            assertOriginals(first, second)
        }

    fun testAnUnopenedDocumentDoesNotBecomeWritableThroughTheReview() =
        withEditReview { review, first, second ->
            FileEditorManager.getInstance(project).closeFile(second.file)
            expectFailure(STALE_SARGA_EDIT) { review.plan(plan(first.change(), second.change())) }
            assertEquals(second.original, Files.readString(second.file.toNioPath()))
            assertEquals(first.original, first.document.text)
        }

    fun testNeitherAStaleVersionNorTwoEditsForTheSameFileCanBecomeAPlan() =
        withEditReview { review, first, second ->
            val old = VersionedTextDocumentIdentifier(first.identity.uri, first.version + 1)
            val absentRevision = plan(IntellijDocumentEdit(old, listOf(replaceName("renewed"))), second.change())
            expectFailure(STALE_SARGA_EDIT) { review.plan(absentRevision) }
            val duplicate = plan(first.change("harbour"), first.change("departure"))
            expectFailure(STALE_SARGA_EDIT) { review.plan(duplicate) }
            assertOriginals(first, second)
        }

    fun testEveryUnusableRangeRejectsTheEntireTwoFilePlan() =
        withEditReview { review, first, second ->
            val rejected =
                listOf(
                    "negative line" to range(-1, 0, 0, 0),
                    "line beyond document" to range(0, 0, 9, 0),
                    "negative start column" to range(0, -1, 0, 0),
                    "negative end column" to range(0, 0, 0, -1),
                    "long column on the first line" to range(0, 40, 0, 40),
                    "long column on the last line" to range(0, 4, 1, 6),
                    "reversed offsets in one line" to range(0, 9, 0, 4),
                    "reversed line order" to range(1, 0, 0, 5),
                )
            for ((label, invalid) in rejected) {
                val bundle =
                    plan(first.change(), IntellijDocumentEdit(second.identity, listOf(TextEdit(invalid, "other"))))
                val failure = interact { runCatching { review.plan(bundle) }.exceptionOrNull() }
                assertEquals(label, STALE_SARGA_EDIT, failure?.message)
                assertOriginals(first, second)
            }
        }

    fun testOverlappingAndDuplicateInsertionsDoNotPartiallyEditAnotherFile() =
        withEditReview { review, first, second ->
            val cases =
                listOf(
                    listOf(TextEdit(range(0, 4, 0, 10), "one"), TextEdit(range(0, 5, 0, 9), "two")),
                    listOf(TextEdit(range(0, 4, 0, 4), "one"), TextEdit(range(0, 4, 0, 4), "two")),
                    listOf(TextEdit(range(0, 6, 0, 9), "one"), TextEdit(range(0, 4, 0, 8), "two")),
                )
            for (overlaps in cases) {
                val edit = plan(first.change(), IntellijDocumentEdit(second.identity, overlaps))
                expectFailure("Sarga returned overlapping text edits.") { review.plan(edit) }
                assertOriginals(first, second)
            }
        }

    fun testAdjacentEditsAreSortedAndAppliedWithoutShiftingLaterOffsets() =
        withEditReview { review, first, second ->
            val edits = listOf(TextEdit(range(0, 7, 0, 10), "con"), TextEdit(range(0, 4, 0, 7), "new"))
            val change = plan(IntellijDocumentEdit(first.identity, edits), second.change("harbour"))
            val built = interact { review.plan(change) }
            assertEquals(listOf("bea", "con"), built.first().replacements.map(ReviewedReplacement::original))
            interact { review.apply(built, "Rename") {} }
            assertEquals("val newcon = 1\n", first.document.text)
            assertEquals("val harbour = 1\n", second.document.text)
            assertEquals(first.original, Files.readString(first.file.toNioPath()))
            assertEquals(second.original, Files.readString(second.file.toNioPath()))
        }

    fun testEmptyReviewShowsItsOwnFeedbackAndKeepsBothDocumentsUnchanged() =
        withEditReview { review, first, second ->
            val built = interact { review.plan(plan(IntellijDocumentEdit(first.identity, emptyList()))) }
            val notices = mutableListOf<String>()
            val dialog =
                TestDialogManager.setTestDialog {
                    notices += it
                    Messages.OK
                }
            try {
                assertFalse(interact { review.approve(built, "Organize Imports") })
            } finally {
                TestDialogManager.setTestDialog(dialog)
            }
            assertEquals(listOf("Sarga found no changes for Organize Imports."), notices)
            assertOriginals(first, second)
        }

    fun testReviewShowsInsertionsAndDeletionsWithTheirExactOriginalText() =
        withEditReview { review, first, second ->
            val plan =
                interact {
                    review.plan(
                        plan(
                            IntellijDocumentEdit(first.identity, listOf(TextEdit(range(0, 0, 0, 0), "// Heading\n"))),
                            IntellijDocumentEdit(second.identity, listOf(TextEdit(range(0, 4, 0, 10), ""))),
                        ),
                    )
                }
            val prompts = mutableListOf<String>()
            val dialog =
                TestDialogManager.setTestDialog {
                    prompts += it
                    Messages.NO
                }
            try {
                assertFalse(interact { review.approve(plan, "Extract") })
            } finally {
                TestDialogManager.setTestDialog(dialog)
            }
            val prompt = prompts.single()
            assertTrue(prompt.contains("Before: (empty)\nAfter: // Heading"))
            assertTrue(prompt.contains("Before: beacon\nAfter: (remove)"))
            assertTrue(prompt.contains(first.file.path))
            assertTrue(prompt.contains(second.file.path))
            assertOriginals(first, second)
        }

    fun testChangedSecondDocumentRejectsBothEditsAtTheFinalApplyBoundary() =
        withEditReview { review, first, second ->
            val checked = interact { review.plan(plan(first.change(), second.change())) }
            WriteCommandAction.runWriteCommandAction(project) { second.document.insertString(0, "// Unsaved edit\n") }
            expectFailure(STALE_SARGA_EDIT) { review.apply(checked, "Rename") {} }
            assertEquals(first.original, first.document.text)
            assertEquals("// Unsaved edit\n" + second.original, second.document.text)
        }

    fun testGuardedSecondDocumentRejectsBothEditsBeforeTheFirstWrite() =
        withEditReview { review, first, second ->
            val checked = interact { review.plan(plan(first.change(), second.change())) }
            val guarded = second.document.createGuardedBlock(4, 10)
            try {
                expectFailure("The reviewed edit touches a read-only range.") { review.apply(checked, "Rename") {} }
                assertOriginals(first, second)
            } finally {
                second.document.removeGuardedBlock(guarded)
            }
        }

    fun testCancelledSelectionValidationDoesNotWriteEitherReviewedDocument() =
        withEditReview { review, first, second ->
            val checked = interact { review.plan(plan(first.change(), second.change())) }
            expectFailure("The source action changed during review.") {
                review.apply(checked, "Rename") { error("The source action changed during review.") }
            }
            assertOriginals(first, second)
        }

    private fun withEditReview(use: (IntellijEditReview, Editable, Editable) -> Unit) {
        val directory = Files.createTempDirectory("sarga-intellij-versioned-edit-").toRealPath()
        val root = checkNotNull(VfsUtil.findFile(directory, true))
        ModuleRootModificationUtil.addContentRoot(module, root)
        val first = opened(directory.resolve("Beacon.sarga"))
        val second = opened(directory.resolve("Harbour.sarga"))
        try {
            val client = interact { requests.client() }
            use(
                IntellijEditReview(project, requests, client),
                first.copy(version = client.getDocumentVersion(first.document)),
                second.copy(version = client.getDocumentVersion(second.document)),
            )
        } finally {
            WriteCommandAction.runWriteCommandAction(project) {
                first.document.setText(first.original)
                second.document.setText(second.original)
            }
            val editors = FileEditorManager.getInstance(project)
            editors.closeFile(first.file)
            editors.closeFile(second.file)
            ModuleRootModificationUtil.updateModel(module) { model ->
                model.contentEntries.firstOrNull { it.file == root }?.let(model::removeContentEntry)
            }
            directory.toFile().deleteRecursively()
            UIUtil.dispatchAllInvocationEvents()
        }
    }

    fun testOpenReadOnlySecondDocumentCannotApproveAChangeInEitherFile() =
        withEditReview { review, first, second ->
            WriteCommandAction.runWriteCommandAction(project) { second.document.setReadOnly(true) }
            try {
                expectFailure(STALE_SARGA_EDIT) { review.plan(plan(first.change(), second.change())) }
                assertOriginals(first, second)
            } finally {
                WriteCommandAction.runWriteCommandAction(project) { second.document.setReadOnly(false) }
            }
        }

    fun testSecondDocumentClosedAfterReviewPreventsTheFirstWrite() =
        withEditReview { review, first, second ->
            val reviewed = interact { review.plan(plan(first.change(), second.change())) }
            FileEditorManager.getInstance(project).closeFile(second.file)
            expectFailure(STALE_SARGA_EDIT) { review.apply(reviewed, "Rename") {} }
            assertOriginals(first, second)
        }

    fun testVersionedPlanRejectsAnOpenUnrelatedFileWithoutChangingTheSargaDocument() =
        withEditReview { review, first, second ->
            val selected = first.file.toNioPath().resolveSibling("DesignNotes.txt")
            val file = checkNotNull(VfsUtil.findFile(Files.writeString(selected, first.original), true))
            val manager = FileEditorManager.getInstance(project)
            try {
                checkNotNull(manager.openTextEditor(OpenFileDescriptor(project, file, 0), true))
                val plain = VersionedTextDocumentIdentifier(selected.toUri().toString(), first.version)
                val offered = plan(first.change(), IntellijDocumentEdit(plain, listOf(replaceName("rename"))))
                expectFailure(STALE_SARGA_EDIT) { review.plan(offered) }
                assertOriginals(first, second)
                assertEquals(first.original, Files.readString(selected))
            } finally {
                manager.closeFile(file)
                Files.delete(selected)
            }
        }

    fun testReviewedPlanThenChangedReadOnlyStatePreventsEveryWrite() =
        withEditReview { review, first, second ->
            val reviewed = interact { review.plan(plan(first.change(), second.change())) }
            WriteCommandAction.runWriteCommandAction(project) { second.document.setReadOnly(true) }
            try {
                expectFailure(STALE_SARGA_EDIT) { review.apply(reviewed, "Rename") {} }
                assertOriginals(first, second)
            } finally {
                WriteCommandAction.runWriteCommandAction(project) { second.document.setReadOnly(false) }
            }
        }

    private fun opened(path: Path): Editable {
        val file = checkNotNull(VfsUtil.findFile(Files.writeString(path, "val beacon = 1\n"), true))
        val editor =
            checkNotNull(
                FileEditorManager.getInstance(project).openTextEditor(OpenFileDescriptor(project, file, 0), true),
            )
        assertSame(editor.document, FileDocumentManager.getInstance().getCachedDocument(file))
        return Editable(file, editor.document, -1, editor.document.text)
    }

    private fun expectFailure(
        expected: String,
        action: suspend () -> Any?,
    ) {
        val failure = interact { runCatching { action() }.exceptionOrNull() }
        assertEquals(expected, failure?.message)
    }

    private fun assertOriginals(
        first: Editable,
        second: Editable,
    ) {
        for (entry in listOf(first, second)) {
            assertEquals(entry.original, entry.document.text)
            assertEquals(entry.original, Files.readString(entry.file.toNioPath()))
        }
    }

    private fun range(
        fromLine: Int,
        fromColumn: Int,
        toLine: Int,
        toColumn: Int,
    ): Range = Range(Position(fromLine, fromColumn), Position(toLine, toColumn))

    private fun replaceName(name: String) = TextEdit(range(0, 4, 0, 10), name)

    private fun plan(vararg edits: IntellijDocumentEdit) = IntellijVersionedEdit(edits.toList(), null)

    private data class Editable(
        val file: VirtualFile,
        val document: Document,
        val version: Int,
        val original: String,
    ) {
        val identity get() = VersionedTextDocumentIdentifier(file.toNioPath().toUri().toASCIIString(), version)

        fun change(name: String = "renewed") =
            IntellijDocumentEdit(identity, listOf(TextEdit(Range(Position(0, 4), Position(0, 10)), name)))
    }
}
