package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.EditPlan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.EditorActionSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Range
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkLanguageAccess
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceSpan
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertInstanceOf
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

@EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
class SdkReviewedEditsIntegrationTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun previewsAnExtractionAndInlinesTheExactResolvedLiteral() {
        review { edits ->
            val extracted =
                edits.preview(
                    "extract",
                    edits.span("\"🧪\""),
                    EditorActionSelection(declarationKind = "variable", name = "sample"),
                )
            assertTrue(extracted.changes.any { "val sample" in it.replacement && "🧪" in it.replacement })
            assertTrue(
                extracted.changes.any {
                    it.replacement == "sample" && it.span.range == edits.span("\"🧪\"")
                },
            )

            val use = edits.span("return value").let { Range(it.start + "return ".length, it.end) }
            val inlined =
                edits.preview("inline", use, EditorActionSelection(symbolId = edits.symbol(use), usage = "allInScope"))
            assertTrue(inlined.changes.any { it.replacement == "(\"🧪\" as kotlin.String)" })
            assertTrue(inlined.changes.any { it.replacement.isEmpty() })
            assertTrue(inlined.changes.all { it.span.revision == PRIMARY_REVISION })
        }
    }

    @Test
    fun pinsBothOpenDocumentRevisionsForAMoveAndRejectsAnOldDestination() {
        review { edits ->
            val symbol = edits.span("spare")
            val destination =
                SourceSpan(edits.peer.uri, edits.peer.version, Range(edits.peer.text.length, edits.peer.text.length))
            val selection = EditorActionSelection(symbolId = edits.symbol(symbol), destination = destination)
            val moved = edits.preview("move", symbol, selection)
            val removal = moved.changes.single { it.span.revision == PRIMARY_REVISION }
            val insertion = moved.changes.single { it.span.uri == edits.peer.uri }
            assertTrue(removal.replacement.isEmpty())
            assertEquals(PEER_REVISION, insertion.span.revision)
            assertTrue("private fun spare() = 2" in insertion.replacement)
            val stale = selection.copy(destination = destination.copy(revision = PEER_REVISION - 1))
            val failure = assertInstanceOf<Result.Failure>(edits.result("move", symbol, stale))
            assertEquals("sdk.editor-edits", failure.diagnostics.single().code)
        }
    }

    @Test
    fun discoversNativeMemberAndImportFixIdsAndPreviewsTheirChanges() {
        review { edits ->
            val context = value(edits.language.analyse(edits.source, listOf(edits.peer)))
            val member = context.editCandidates.single { it.label == "title" }
            val generated =
                edits.preview(
                    "generateMembers",
                    member.source.range,
                    EditorActionSelection(typeSymbolId = member.symbolId, memberIds = listOf(member.id)),
                )
            assertTrue("override fun title(): String" in generated.changes.single().replacement)

            val diagnostic = context.diagnostics.single { it.code == "UNRESOLVED_REFERENCE" && it.fixIds.isNotEmpty() }
            val fix =
                EditorActionSelection(
                    diagnosticId = checkNotNull(diagnostic.diagnosticId),
                    fixId = diagnostic.fixIds.single(),
                )
            val import = edits.preview("quickFix", checkNotNull(diagnostic.authored).range, fix)
            assertTrue(import.changes.any { "import $UNREAL_PACKAGE.UnrealTargetSpec" in it.replacement })
        }
    }

    @Test
    fun reviewsTheSameGroupOfUnrealImportsAndRejectsDroppedExports() {
        review { edits ->
            val exports =
                listOf("UnrealTargetSpec", "UnrealProjectApi")
                    .map { "kotlin::authoring.unreal.core:type:$UNREAL_PACKAGE.$it" }
            val range = edits.span("UnrealTargetSpec")
            val selection = EditorActionSelection(exportIds = exports)
            val initial = edits.preview("addImports", range, selection)
            val approved = selection.copy(reviewedPreviewRevision = checkNotNull(initial.previewRevision))
            val reviewed = edits.preview("addImports", range, approved)
            assertEquals(initial.changes, reviewed.changes)
            assertTrue(reviewed.changes.any { "import $UNREAL_PACKAGE.UnrealProjectApi" in it.replacement })
            val changed =
                assertInstanceOf<Result.Failure>(
                    edits.result("addImports", range, approved.copy(exportIds = exports.take(1))),
                )
            assertEquals("STALE_DOCUMENT", changed.diagnostics.single().code)
        }
    }

    @Test
    fun keepsTheOriginalBufferWhenASdkImportConflictsWithAnExistingAlias() {
        val authored =
            """
            package example
            import java.nio.file.Path as UnrealTargetSpec
            fun open(): UnrealTargetSpec? = null
            """.trimIndent()
        review(authored) { edits ->
            val exports =
                listOf("UnrealTargetSpec", "UnrealProjectApi").map {
                    "kotlin::authoring.unreal.core:type:$UNREAL_PACKAGE.$it"
                }

            val plan =
                edits.preview(
                    "addImports",
                    edits.span("UnrealTargetSpec?"),
                    EditorActionSelection(exportIds = exports),
                )

            assertTrue(plan.changes.isEmpty())
            val conflict = plan.diagnostics.single()
            assertEquals("EDITOR_IMPORT_CONFLICT", conflict.code)
            assertEquals(edits.source.uri, conflict.authored?.uri)
            assertEquals(PRIMARY_REVISION, conflict.authored?.revision)
        }
    }

    @Test
    fun previewsFormattingWithoutChangingTheAuthoredOrSavedFile() {
        val authored = "$AUTHORED\nfun materialScale() = 0.35  \n"
        review(authored) { edits ->
            val query = SourceQuery(edits.source, "format", null, null, null, null, listOf(edits.peer))

            val change = value(edits.language.edit(query)).changes.single()

            assertEquals(PRIMARY_REVISION, change.span.revision)
            assertEquals(edits.source.uri, change.span.uri)
            assertEquals("  ", authored.substring(change.span.range.start, change.span.range.end))
            assertEquals("", change.replacement)
        }
    }

    private fun review(
        authored: String = AUTHORED,
        run: (Review) -> Unit,
    ) {
        val project = InstalledSdkProject(root)
        val target = project.initialize()
        val path = project.root.resolve("src/main/sarga/example/Main.sarga").toRealPath()
        val saved = Files.readString(path)
        val primary = SourceSnapshot(target, path.toUri(), PRIMARY_REVISION, authored)
        val peer =
            SourceSnapshot(
                target,
                path.resolveSibling("Dialogue.sarga").toUri(),
                PEER_REVISION,
                "package editorreview\n",
            )
        SargaSdkAdapter().use { adapter ->
            run(Review(value(adapter.bind(target)).language, primary, peer))
            assertEquals(saved, Files.readString(path))
            assertFalse(Files.exists(Path.of(peer.uri)))
        }
    }

    private data class Review(
        val language: SdkLanguageAccess,
        val source: SourceSnapshot,
        val peer: SourceSnapshot,
    ) {
        fun span(token: String): Range {
            val start = source.text.indexOf(token)
            require(start >= 0)
            return Range(start, start + token.length)
        }

        fun symbol(span: Range): String {
            val query =
                SourceQuery(source, "declaration", span.start, null, null, null, relatedDocuments = listOf(peer))
            return checkNotNull(value(language.navigate(query)).items.single().symbolId)
        }

        fun preview(
            action: String,
            range: Range,
            selection: EditorActionSelection,
        ): EditPlan = value(result(action, range, selection)).also { assertNotNull(it.previewRevision) }

        fun result(
            action: String,
            range: Range,
            selection: EditorActionSelection,
        ): Result<EditPlan> =
            language.edit(SourceQuery(source, action, null, range, null, null, listOf(peer), selection))
    }

    private companion object {
        const val PRIMARY_REVISION = 17L
        const val PEER_REVISION = 19L
        const val UNREAL_PACKAGE = "aurora.dreamiverse.sarga.authoring.unreal.core"

        val AUTHORED =
            """
            package editorreview
            interface Named { fun title(): String }
            abstract class Draft : Named {}
            private fun spare() = 2
            fun body(): String {
                val value = "🧪"
                return value
            }
            fun unrealUse(): UnrealTargetSpec? = null
            """.trimIndent()

        fun <T> value(result: Result<T>): T =
            when (result) {
                is Result.Success -> result.value
                is Result.Failure -> error(result.diagnostics.joinToString { it.message })
            }
    }
}
