package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceSnapshot
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.ObjectNode
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertInstanceOf
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import java.nio.file.Files
import java.nio.file.Path

/** Replays the installed SDK's material analysis and cross-file reference results. */
@EnabledOnOs(OS.LINUX, OS.MAC)
class SdkEditorSelectionTest {
    @TempDir
    lateinit var root: Path

    private lateinit var replay: SdkRequestReplay
    private lateinit var source: SourceSnapshot
    private lateinit var peer: SourceSnapshot
    private lateinit var diagnosticSource: SourceSnapshot
    private lateinit var record: JsonNode

    @BeforeEach
    fun selectTheRecordedMaterialDocuments() {
        replay = SdkRequestReplay(root, "main")
        replay.announceSession("recorded-material-selection")
        val project = replay.scope.root
        source = SourceSnapshot(replay.target, project.resolve("Materials.sarga").toUri(), 17, materialsText())
        peer =
            SourceSnapshot(
                replay.target,
                project.resolve("MaterialDefaults.sarga").toUri(),
                23,
                fixture("MaterialDefaults.sarga"),
            )
        val relocated =
            fixture("material-selection.json")
                .replace(
                    "file:///recorded/material-project/src/main/sarga/example/Materials.sarga",
                    source.uri.toASCIIString(),
                ).replace(
                    "file:///recorded/material-project/src/main/sarga/example/MaterialDefaults.sarga",
                    peer.uri.toASCIIString(),
                )
        record = sdkIdeJson.readTree(relocated)
        diagnosticSource = source.copy(version = 31, text = sdkIdeText(record, "diagnosticSource"))
    }

    @AfterEach
    fun closeWorkspaceBinding() = replay.close()

    @Test
    fun mapsTheUnresolvedNativeTypeOntoTheExactUnsavedSource() {
        val reply = recorded("diagnostics")
        replay.respond("editor.analyze", reply)
        val result = success(SdkEditorAnalysis(replay.channel).analyse(diagnosticSource, null))

        val diagnostic = result.diagnostics.single()
        assertEquals("UNRESOLVED_REFERENCE", diagnostic.code)
        assertEquals("providerFailure", diagnostic.category)
        assertEquals(1, diagnostic.fixIds.size)
        val authored = checkNotNull(diagnostic.authored)
        assertEquals(diagnosticSource.uri, authored.uri)
        assertEquals(31L, authored.revision)
        assertEquals("UnrealTargetSpec", diagnosticSource.text.substring(authored.range.start, authored.range.end))
        assertEquals(
            listOf("diagnostics", "classifications", "outline", "folds", "hints"),
            replay.payload(0).strings("topics"),
        )
    }

    @ParameterizedTest
    @ValueSource(strings = ["missing range", "null range", "peer range"])
    fun reportsOnlyDiagnosticsThatBelongToTheAnalyzedDocument(selection: String) {
        val reply = recorded("diagnostics")
        val item = reply.items("diagnostics").single() as ObjectNode
        when (selection) {
            "missing range" -> item.remove("range")
            "null range" -> item.putNull("range")
            else -> (item.required("range") as ObjectNode).put("uri", peer.uri.toASCIIString())
        }
        replay.respond("editor.analyze", reply)
        val errors = success(SdkEditorAnalysis(replay.channel).analyse(diagnosticSource, null)).diagnostics

        if (selection == "peer range") {
            assertTrue(errors.isEmpty())
        } else {
            assertEquals("UNRESOLVED_REFERENCE", errors.single().code)
            assertEquals(2, errors.single().sourceLocation?.line)
            assertNull(errors.single().authored)
        }
    }

    @ParameterizedTest
    @CsvSource(
        "foreign document,Sarga must return exactly one record for the analyzed document.",
        "duplicate document,Sarga must return exactly one record for the analyzed document.",
        "document revision,Sarga returned a different source URI or document version.",
        "diagnostic revision,Sarga returned a different source URI or document version.",
        "invalid position,Sarga returned an invalid source position.",
    )
    fun refusesAnalysisThatCannotBeMappedToTheSubmittedOverlay(
        reason: String,
        message: String,
    ) {
        val reply = recorded("diagnostics")
        val documents = reply.withArray("documents")
        val document = documents.single() as ObjectNode
        val range = reply.items("diagnostics").single().required("range") as ObjectNode
        when (reason) {
            "foreign document" -> document.put("uri", peer.uri.toASCIIString())
            "duplicate document" -> documents.add(document.deepCopy())
            "document revision" -> document.put("revision", "30")
            "diagnostic revision" -> range.put("revision", "30")
            else -> (range.required("start") as ObjectNode).put("line", 31)
        }
        replay.respond("editor.analyze", reply)

        val result = assertInstanceOf<Result.Failure>(SdkEditorAnalysis(replay.channel).analyse(diagnosticSource, null))
        assertEquals("sdk.editor-analysis", result.diagnostics.single().code)
        assertEquals(message, result.diagnostics.single().message)
    }

    @Test
    fun keepsTheReviewedGenerateMembersSelectionWithItsCompanionOverlay() {
        replay.respond("editor.analyze", recorded("edits"))
        val result = success(SdkEditorAnalysis(replay.channel).analyse(source, listOf(peer)))

        val candidate = result.editCandidates.single()
        assertEquals("generateMembers", candidate.kind)
        assertEquals(source.uri, candidate.source.uri)
        assertEquals(source.version, candidate.source.revision)
        val payload = replay.payload(0)
        assertEquals(listOf("diagnostics", "editActions"), payload.strings("topics"))
        assertEquals(
            setOf(source.uri.toASCIIString(), peer.uri.toASCIIString()),
            payload
                .items("documents")
                .map {
                    it.sdkText("uri")
                }.toSet(),
        )
    }

    @Test
    fun keepsCrossFileReferencesOutOfDocumentHighlights() {
        replay.respond("editor.navigate", recorded("references"))
        replay.respond("editor.navigate", recorded("references"))
        val offset = source.text.indexOf("materialPreview")
        val referencePeer = peer.copy(text = sdkIdeText(record, "referencePeer"))
        val query =
            SourceQuery(source, "references", offset, null, null, null, relatedDocuments = listOf(referencePeer))
        val navigation = SdkEditorNavigation(replay.channel)

        val found = success(navigation.navigate(query)).items.single()
        assertEquals("materialPreview", found.label)
        assertEquals(peer.uri, found.source.uri)
        val highlights = success(navigation.navigate(query.copy(action = "documentHighlight")))
        assertTrue(highlights.items.isEmpty())
        assertEquals("references", replay.payload(0).sdkText("query"))
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun resolvesAReferenceAgainstTheSavedPeerOnlyWhenItsDigestStillMatches(edited: Boolean) {
        val text = sdkIdeText(record, "referencePeer")
        val file = Files.writeString(Path.of(peer.uri), text)
        val digest = artefactDigest(file)
        val reply = recorded("references")
        (reply.items("items").single().required("range") as ObjectNode).put("revision", digest)
        if (edited) Files.writeString(file, text + "\n// Material preview updated after resolution.\n")
        replay.respond("editor.navigate", reply)
        val offset = source.text.indexOf("materialPreview")
        val query = SourceQuery(source, "references", offset, null, null, null)
        val result = SdkEditorNavigation(replay.channel).navigate(query)

        if (edited) {
            val rejected = assertInstanceOf<Result.Failure>(result).diagnostics.single()
            assertEquals("sdk.editor-navigation", rejected.code)
            assertEquals("The saved location changed after Sarga resolved it.", rejected.message)
        } else {
            val span = success(result).items.single().source
            assertEquals(peer.uri, span.uri)
            assertEquals(digest, span.contentDigest)
            assertNull(span.revision)
            assertEquals("materialPreview", text.substring(span.range.start, span.range.end))
        }
    }

    @Test
    fun carriesTheMaterialSymbolSearchAndSdkPageCursorIntoTheNextRequest() {
        val first = recorded("references").put("nextCursor", "after-material-preview")
        replay.respond("editor.navigate", first)
        replay.respond("editor.navigate", recorded("references"))
        val referencePeer = peer.copy(text = sdkIdeText(record, "referencePeer"))
        val query =
            SourceQuery(
                source,
                "symbols",
                null,
                null,
                "materialPreview",
                null,
                relatedDocuments = listOf(referencePeer),
            )
        val navigation = SdkEditorNavigation(replay.channel)

        val page = success(navigation.navigate(query))
        val continued = success(navigation.navigate(query.copy(cursor = page.next, text = " ")))

        assertEquals("after-material-preview", page.next)
        assertEquals("symbols", sdkIdeText(replay.payload(0), "query"))
        assertEquals("materialPreview", sdkIdeText(replay.payload(0), "search"))
        assertEquals(page.next, sdkIdeText(replay.payload(1), "pageCursor"))
        assertFalse(replay.payload(1).has("search"))
        assertEquals("materialPreview", continued.items.single().label)
        assertNull(continued.next)
    }

    private fun recorded(name: String): ObjectNode = record.required(name).deepCopy()

    private fun materialsText(): String = sdkIdeJson.readTree(fixture("materials-source.json")).sdkText("text")
}

private fun <T> success(result: Result<T>): T =
    when (result) {
        is Result.Success -> result.value
        is Result.Failure -> error(result.diagnostics.joinToString { it.message })
    }

private fun fixture(name: String): String =
    checkNotNull(SdkEditorSelectionTest::class.java.getResourceAsStream("/sdk-editor-replies/$name")).use {
        it.reader().readText()
    }
