package aurora.dreamiverse.sarga.ide.adapter.languageserver

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Range
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceSpan
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path

class LspSourceSelectionIntegrationTest {
    @TempDir
    lateinit var sandbox: Path

    @Test
    fun keepsSavedSelectionsIndependentOfUnsavedOverlayContent() {
        val source = writeSource()
        val saved = Files.readString(source)
        withSources { sources, documents ->
            val savedSelection = checkNotNull(sources.saved(source))
            val unsaved = "$saved\nfun alternateLighting() = 32\n"
            val buffer = documents.open(source.toUri(), 4, unsaved)
            val openSelection = value(sources.resolve(ActionContextSource(buffer.uri, 4, Range(0, 0))))
            assertEquals(saved, sources.current(savedSelection.span)?.document?.text)
            assertEquals(unsaved, sources.current(openSelection.span)?.document?.text)
            assertTrue(sources.isCurrent(savedSelection))
            assertTrue(sources.isCurrent(openSelection))
            assertFalse(savedSelection.contentFingerprint() == openSelection.contentFingerprint())

            Files.writeString(source, unsaved)
            assertNull(sources.current(savedSelection.span))
            assertFalse(sources.isCurrent(savedSelection))
            assertEquals(unsaved, sources.current(openSelection.span)?.document?.text)
            assertTrue(sources.isCurrent(openSelection))
            val nextSave = checkNotNull(sources.saved(source))
            assertEquals(nextSave.contentFingerprint(), openSelection.contentFingerprint())
        }
    }

    @Test
    fun resolvesOnlyTheExactUnambiguousBufferForACanonicalSource() {
        val source = writeSource()
        val text = Files.readString(source)
        val alias = Files.createSymbolicLink(source.resolveSibling("LightingAlias.sarga"), source)
        withSources { sources, documents ->
            val canonical = source.toUri()
            val open = documents.open(alias.toUri(), 7, text, canonical)
            val span = SourceSpan(canonical, 7, Range(0, text.indexOf('\n')))
            assertEquals(open, sources.current(span)?.document)
            assertNull(sources.current(span.copy(revision = 6)))

            val second = documents.open(canonical, 7, "$text\n// Independent editor\n", canonical)
            assertNull(sources.current(span))
            documents.close(alias.toUri())
            assertEquals(second, sources.current(span)?.document)
            documents.close(canonical)
            assertNull(sources.current(span))
        }
    }

    @Test
    fun rejectsThePreviousSelectionWhenAnEditorReopensTheSameVersion() {
        val file = writeSource()
        val uri = file.toUri()
        val saved = Files.readString(file)
        val request = ActionContextSource(uri, 1, Range(0, saved.indexOf('\n')))
        withSources { sources, documents ->
            documents.open(uri, 1, saved)
            val older = value(sources.resolve(request))
            documents.close(uri)
            assertFalse(sources.isCurrent(older))
            assertNull(sources.current(older.span))

            val changed = saved.replace("slate", "heading")
            documents.open(uri, 1, changed)
            val reopened = value(sources.resolve(request))
            assertFalse(sources.isCurrent(older))
            assertTrue(sources.isCurrent(reopened))
            assertEquals(changed, reopened.document.text)
            assertFalse(older.contentFingerprint() == reopened.contentFingerprint())
            assertEquals(saved, sources.saved(file)?.document?.text)
        }
    }

    @ParameterizedTest(name = "rejects a saved source selection with a {0}")
    @ValueSource(strings = ["linked file", "linked parent", "directory", "missing file", "remote URI", "wrong range"])
    fun refusesSavedSelectionsThatCannotBeProven(input: String) {
        val source = writeSource()
        withSources { sources, _ ->
            val original = checkNotNull(sources.saved(source))
            val unfounded =
                when (input) {
                    "linked file" -> {
                        original.span.copy(
                            uri =
                                Files
                                    .createSymbolicLink(
                                        source.resolveSibling("LightingAlias.sarga"),
                                        source,
                                    ).toUri(),
                        )
                    }

                    "linked parent" -> {
                        val parent = Files.createSymbolicLink(sandbox.resolve("scenes-alias"), source.parent)
                        original.span.copy(uri = parent.resolve(source.fileName).toUri())
                    }

                    "directory" -> {
                        original.span.copy(uri = source.parent.toUri())
                    }

                    "missing file" -> {
                        original.span.copy(uri = source.resolveSibling("Removed.sarga").toUri())
                    }

                    "remote URI" -> {
                        original.span.copy(uri = URI.create("vscode-remote://scene/Lighting.sarga"))
                    }

                    "wrong range" -> {
                        original.span.copy(range = Range(0, 1))
                    }

                    else -> {
                        error("Unknown saved-source condition: $input")
                    }
                }
            assertNull(sources.current(unfounded))
            assertEquals(original.span, sources.current(original.span)?.span)
        }
    }

    @Test
    fun refusesUndecodableSavedTextAndAcceptsAValidReplacement() {
        val source = writeSource()
        withSources { sources, _ ->
            val valid = Files.readString(source)
            Files.write(source, byteArrayOf(0xc3.toByte(), 0x28))
            assertNull(sources.saved(source))
            Files.writeString(source, valid)
            assertEquals(valid, sources.saved(source)?.document?.text)
        }
    }

    @Test
    fun refusesOpenSelectionsInsideASurrogatePairOrBeyondTheBuffer() {
        val source = writeSource()
        val text = Files.readString(source)
        val marker = text.indexOf("🎬")
        val selection = ActionContextSource(source.toUri(), 2, Range(marker, marker + 2))
        withSources { sources, documents ->
            documents.open(source.toUri(), 2, text)
            val selected = value(sources.resolve(selection))
            assertEquals("🎬", selected.document.text.substring(selected.span.range.start, selected.span.range.end))
            for (range in listOf(Range(marker + 1, marker + 1), Range(text.length + 1, text.length + 1))) {
                val stale = sources.resolve(selection.copy(range = range)) as Result.Failure
                assertEquals("actions.source-stale", stale.diagnostics.single().code)
                assertNull(sources.current(selected.span.copy(range = range)))
            }
            val noRange = sources.resolve(selection.copy(range = null)) as Result.Failure
            assertEquals("actions.source-stale", noRange.diagnostics.single().code)
        }
    }

    @Test
    fun withdrawsASavedSelectionWhenTheFileChangesAndBindsTheNewDigest() {
        val file = writeSource()
        withSources { sources, documents ->
            val old = checkNotNull(sources.saved(file))
            val saved = "package scene\nfun keyLight() = 32\n"
            Files.writeString(file, saved)
            documents.open(file.toUri(), 4, "package scene\nfun keyLight() = 64\n")

            assertFalse(sources.isCurrent(old))
            assertNull(sources.current(old.span))
            val current = checkNotNull(sources.saved(file))
            assertTrue(sources.isCurrent(current))
            assertEquals(saved, sources.current(current.span)?.document?.text)
            assertFalse(old.contentFingerprint() == current.contentFingerprint())

            Files.delete(file)
            assertFalse(sources.isCurrent(current))
            assertNull(sources.current(current.span))
            val local = value(sources.resolve(ActionContextSource(file.toUri(), 4, Range(0, 7))))
            assertTrue(sources.isCurrent(local))
        }
    }

    @Test
    fun rejectsEditorSelectionsWithoutAnOpenUriAndWithAnEarlierVersion() {
        val file = writeSource()
        val current = ActionContextSource(file.toUri(), 5, Range(0, 7))
        withSources { sources, documents ->
            val text = Files.readString(file)
            documents.open(file.toUri(), 5, text)
            for (selection in listOf(current.copy(uri = null), current.copy(version = 4))) {
                val failure = sources.resolve(selection) as Result.Failure
                assertEquals("actions.source-stale", failure.diagnostics.single().code)
                assertEquals(text, Files.readString(file))
            }
            assertEquals(text, value(sources.resolve(current)).document.text)
        }
    }

    @Test
    fun pinsSavedEntriesToTheSavedDigestAndLeavesOpenEntriesVersioned() {
        val source = writeSource()
        val text = Files.readString(source)
        withSources { sources, documents ->
            documents.open(source.toUri(), 12, text)
            val beginning = Range(0, text.indexOf(' '))
            val anchor = SourceSpan(source.toUri(), 12, beginning)
            val open = value(sources.resolve(ActionContextSource(source.toUri(), 12, beginning)))
            val saved = checkNotNull(sources.saved(source))
            assertEquals(anchor, open.pin(anchor))
            val pinned = saved.pin(anchor)
            assertNull(pinned.revision)
            assertEquals(saved.contentFingerprint(), pinned.contentDigest)
            assertEquals(anchor.range, pinned.range)
            assertEquals(anchor.uri, pinned.uri)
            documents.open(source.toUri(), 13, text)
            assertFalse(sources.isCurrent(open))
            assertTrue(sources.isCurrent(saved))
        }
    }

    private fun writeSource(): Path {
        val folder = Files.createDirectory(sandbox.toRealPath().resolve("scenes"))
        return Files.writeString(folder.resolve("Lighting.sarga"), "package scene\nfun slate() = \"🎬\"\n")
    }

    private fun withSources(exercise: (LspActionSources, LspDocuments) -> Unit) {
        SargaClientComposition().use { clients ->
            SargaWorkspaceService(clients.project) {}.use { workspaces ->
                val documents = LspDocuments()
                exercise(LspActionSources(documents, workspaces), documents)
            }
        }
    }

    private fun value(result: Result<ResolvedActionSource>): ResolvedActionSource = (result as Result.Success).value
}
