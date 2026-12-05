package aurora.dreamiverse.sarga.ide.service.authoring.analysis

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.AnalysisResult
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CompletionItem
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.EditPlan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Range
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SemanticContext
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceEdit
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceMatch
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceSpan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

class EditorResultValidationTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun checksDocumentRevisionAndRangesBeforePresentingCompilerAnnotations() {
        val source = source()
        val snapshots = DocumentSnapshots()
        snapshots.replace(source)
        val declaration = span(source, Range(4, 12))
        val match = SourceMatch("keyLight", "property", declaration, null)
        val diagnostic = Diagnostic("TYPE_MISMATCH", "error", "Expected a light", declaration, null, null)
        val analysis =
            AnalysisResult(source, listOf(diagnostic), listOf(match), listOf(Range(0, 12)), listOf(match), emptyList())
        assertEquals(Result.Success(analysis), validateAnalysis(source, analysis, snapshots))

        val invalidFold = analysis.copy(folds = listOf(Range(0, source.text.length + 1)))
        val oldSource = analysis.copy(source = source.copy(version = source.version - 1))
        val staleMatch = match.copy(source = declaration.copy(revision = source.version - 1))
        val staleAnnotation = analysis.copy(hints = listOf(staleMatch))
        val staleDiagnostic = analysis.copy(diagnostics = listOf(diagnostic.copy(authored = staleMatch.source)))
        for (invalid in listOf(invalidFold, oldSource, staleAnnotation, staleDiagnostic)) {
            assertEquals("analysis.invalid-result", failure(validateAnalysis(source, invalid, snapshots)))
        }
    }

    @Test
    fun offersOnlyCompletionsWithUsablePlaceholdersAndCurrentEditsInTheOpenBuffer() {
        val source = source()
        val snapshots = DocumentSnapshots()
        snapshots.replace(source)
        val offset = 6
        val identifier = span(source, Range(4, 12))
        val edit = SourceEdit(identifier, "keyLight")
        val valid =
            CompletionItem("keyLight", "keyLight", null, "keyLight", emptyList(), listOf(Range(0, 8)), null, edit)
        val brokenPlaceholder = valid.copy(id = "broken-placeholder", placeholders = listOf(Range(0, 9)))
        val stale = valid.copy(id = "stale", edit = edit.copy(span = identifier.copy(revision = source.version - 1)))
        val otherUri = root.resolve("Fill.sarga").toUri()
        val otherFile =
            valid.copy(
                id = "other",
                additionalEdits = listOf(edit.copy(span = identifier.copy(uri = otherUri))),
            )
        val overlap = valid.copy(id = "overlap", additionalEdits = listOf(edit))
        val context =
            SemanticContext(
                source,
                offset,
                null,
                null,
                listOf(valid, brokenPlaceholder, stale, otherFile, overlap),
                setOf("keyLight"),
                emptyMap(),
            )
        val edits = EditValidator()
        val output = edits.validateSymbols(source, offset, context, snapshots)
        assertEquals(Result.Success(context.copy(symbols = listOf(valid))), output)
        assertEquals("analysis.invalid-result", failure(edits.validateSymbols(source, offset + 1, context, snapshots)))
        val updated = source.copy(version = source.version + 1)
        assertEquals("analysis.invalid-result", failure(edits.validateSymbols(updated, offset, context, snapshots)))
    }

    @Test
    fun rejectsAnEditReviewReturnedForAnotherBuildTarget() {
        val source = source()
        val snapshots = DocumentSnapshots()
        snapshots.replace(source)
        val replacement = SourceEdit(span(source, Range(4, 12)), "fillLight")
        val plan = EditPlan(source.target, listOf(replacement), emptyList())
        val edits = EditValidator()
        assertEquals(Result.Success(plan), edits.validateReview(source.target, plan, snapshots))
        val differentTarget = source.target.copy(target = "preview")
        assertEquals("analysis.invalid-result", failure(edits.validateReview(differentTarget, plan, snapshots)))
    }

    private fun source(): SourceSnapshot {
        val workspace = WorkspaceRef("gallery", root.toUri(), 1)
        val target = TargetRef(workspace, ":art", "main", "sarga", "gallery-graph", SourceDialect.KOTLIN)
        return SourceSnapshot(target, root.resolve("Scene.sarga").toUri(), 3, "val keyLight = previewLight()")
    }

    private fun span(
        source: SourceSnapshot,
        range: Range,
    ): SourceSpan = SourceSpan(source.uri, source.version, range)

    private fun failure(result: Result<*>): String =
        assertInstanceOf(Result.Failure::class.java, result).diagnostics.single().code
}
