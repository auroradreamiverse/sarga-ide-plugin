package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CapabilitySet
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.GameTarget
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PublishedGameTarget
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Range
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceRunEntry
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceSpan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetModel
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import com.intellij.codeInsight.daemon.LineMarkerInfo
import com.intellij.execution.actions.ConfigurationContext
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.impl.SimpleDataContext
import com.intellij.openapi.application.EDT
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.Document
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.roots.ModuleRootModificationUtil
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiFileFactory
import com.intellij.psi.PsiManager
import com.intellij.util.ui.UIUtil
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.eclipse.lsp4j.DocumentSymbol
import org.eclipse.lsp4j.Location
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.SymbolInformation
import org.eclipse.lsp4j.SymbolKind
import org.eclipse.lsp4j.jsonrpc.messages.Either
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture

internal class IntellijGutterAdmissionReplyTest : IntellijNativeReplyTestCase() {
    private val sourcePath = Path.of("src", "main", "sarga", "example", "Course.sarga")
    private val entries get() = project.service<IntellijEntryGutter>()

    fun testGutterPinsOnlySdkLocationsInTheExactAuthoredDocument() =
        withSource { file, document, snapshot ->
            val owner = checkNotNull(snapshot.active)
            val text = document.text
            val start = text.indexOf("class ").takeIf { it >= 0 } ?: text.indexOfFirst { !it.isWhitespace() }
            val location = SourceSpan(file.toNioPath().toUri(), 1, Range(start, start + 1), runSourceDigest(text))
            val debugDeclaration =
                SourceRunEntry(
                    ":course-play",
                    "example.Course",
                    location,
                    true,
                    true,
                    true,
                )
            val issue = Diagnostic("RUN_NOT_AVAILABLE", "error", "Publish the playable entry.", null, null, null)
            val run =
                IntellijActionCandidate(
                    "Selected Course",
                    owner,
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
                    location,
                )
            val operation =
                run.copy(
                    entryId = ":generate-preview",
                    role = null,
                    nativeEntryLocation = null,
                    sourceEntry = debugDeclaration.copy(selector = ":generate-preview"),
                )
            val debug = run.copy(sourceEntry = debugDeclaration, nativeEntryLocation = null)
            val rejected =
                listOf(
                    run.copy(entryId = null),
                    run.copy(target = null),
                    run.copy(diagnostic = issue),
                    run.copy(nativeEntryLocation = null),
                    run.copy(nativeEntryLocation = location.copy(uri = location.uri.resolve("Other.sarga"))),
                    run.copy(nativeEntryLocation = location.copy(range = Range(text.length, text.length))),
                    run.copy(nativeEntryLocation = location.copy(range = Range(text.length + 2, text.length + 3))),
                    run.copy(
                        nativeEntryLocation = location.copy(uri = location.uri.resolve("Owner.sarga")),
                        sourceEntry = debugDeclaration,
                    ),
                )
            val actions =
                listOf(
                    IntellijContextualAction("game.run", "Run Game", rejected + run, null),
                    IntellijContextualAction("game.debug", "Debug Game", listOf(debug), null),
                    IntellijContextualAction(
                        "source.run-declared-operation",
                        "Run Declared Operation",
                        listOf(operation),
                        null,
                    ),
                    IntellijContextualAction("source.build-run-entry", "Run Plan Entry", listOf(debug), issue),
                    IntellijContextualAction("results.preview", "Preview", listOf(debug), null),
                )
            reply(owner, document, actions, location)
            assertEmpty(entries.entries(file, document))
            val visible = awaitEntries(file, document)
            assertEquals(
                listOf("Run Game" to false, "Debug Game" to true, "Run Declared Operation" to false),
                visible.map { it.title to it.debug },
            )
            assertEquals(listOf(":course-play", ":course-play", ":generate-preview"), visible.map { it.entry.entry })
            val pin = IntellijRunSourcePin.from(location.uri, text, Range(start, start))
            assertTrue(visible.all { it.entry.source == pin && it.entry.root == owner.workspace.root })
            assertEquals(visible, entries.entries(file, document))
            val psi = checkNotNull(PsiManager.getInstance(project).findFile(file))
            val markers = mutableListOf<LineMarkerInfo<*>>()
            IntellijRunLineMarkers().collectSlowLineMarkers(listOf(psi), markers)
            assertEquals(start, markers.single().startOffset)
            assertEquals("Run or Debug Sarga Entry", markers.single().lineMarkerTooltip)
        }

    fun testGutterDoesNotTreatAProviderRejectionAsAnEligibleAuthoredRun() =
        withSource { file, document, snapshot ->
            val owner = checkNotNull(snapshot.active)
            val span = SourceSpan(file.toNioPath().toUri(), 1, Range(0, 0), runSourceDigest(document.text))
            val first =
                IntellijActionContext(
                    IntellijActionScope(owner.workspace, span.uri, null, owner.module, owner),
                    emptyList(),
                )
            val replied = kotlinx.coroutines.CompletableDeferred<Unit>()
            nativeReply("actionContext", first) { payload ->
                val selection = decode<IntellijActionSelection>(payload)
                assertEquals(owner.workspace, selection.workspace)
                replied.complete(Unit)
            }
            assertEmpty(entries.entries(file, document))
            interact { withTimeout(12_000) { replied.await() } }
            assertEmpty(entries.entries(file, document))
            val psi = checkNotNull(PsiManager.getInstance(project).findFile(file))
            val markers = mutableListOf<LineMarkerInfo<*>>()
            IntellijRunLineMarkers().collectSlowLineMarkers(listOf(psi), markers)
            assertEmpty(markers)
        }

    fun testTwoSdkEntriesUseOnlyTheCaretLineAndDoNotInventADefaultOrOfferDebugOnly() =
        withSource { file, document, snapshot ->
            val owner = checkNotNull(snapshot.active)
            val text = document.text
            val lines =
                text
                    .lineSequence()
                    .withIndex()
                    .filter { it.value.isNotBlank() }
                    .take(
                        3,
                    ).map { it.index }
                    .toList()
            assertEquals(3, lines.size)
            val first = document.getLineStartOffset(lines[0])
            val second = document.getLineStartOffset(lines[1])
            val noEntry = document.getLineStartOffset(lines[2])
            val point = SourceSpan(file.toNioPath().toUri(), 1, Range(first, first), runSourceDigest(text))
            val run =
                IntellijActionCandidate(
                    "Authored Course",
                    owner,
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
                    point,
                )
            val alternative =
                run.copy(
                    label = "Authored Review",
                    entryId = ":course-review",
                    nativeEntryLocation = point.copy(range = Range(second, second)),
                )
            val debugOnly =
                run.copy(
                    label = "Debug Replay",
                    entryId = ":debug-replay",
                    nativeEntryLocation = point.copy(range = Range(noEntry, noEntry)),
                )
            val actions =
                listOf(
                    IntellijContextualAction("game.run", "Run Game", listOf(run, alternative), null),
                    IntellijContextualAction("game.debug", "Debug Game", listOf(run, debugOnly), null),
                )
            reply(owner, document, actions, point)
            assertEmpty(entries.entries(file, document))
            assertEquals(4, awaitEntries(file, document).size)
            val producer = SargaRunConfigurationProducer()
            val editor = checkNotNull(FileEditorManager.getInstance(project).selectedTextEditor)
            val factory = EditorFactory.getInstance()
            val unrelated = factory.createEditor(factory.createDocument("Unrelated scene"), project)
            try {
                assertNull(producer.createConfigurationFromContext(producerContext(file, first, unrelated)))
            } finally {
                factory.releaseEditor(unrelated)
            }
            assertNull(producer.createConfigurationFromContext(producerContext(file, first, null)))
            val expected = listOf(Triple(first, ":course-play", true), Triple(second, ":course-review", false))
            val configurations = mutableListOf<SargaRunConfiguration>()
            for ((offset, entry, debug) in expected) {
                editor.caretModel.moveToOffset(offset)
                val context = producerContext(file, offset, editor)
                val offered = checkNotNull(producer.createConfigurationFromContext(context))
                val config = offered.configurationSettings.configuration as SargaRunConfiguration
                val binding = checkNotNull(config.options.selection().binding)
                assertEquals(entry, binding.entry)
                assertEquals(debug, binding.debugEligible)
                assertEquals(Range(offset, offset), binding.source?.range)
                assertTrue(producer.isConfigurationFromContext(config, context))
                configurations += config
            }
            editor.caretModel.moveToOffset(noEntry)
            val outside = producerContext(file, noEntry, editor)
            assertNull(producer.createConfigurationFromContext(outside))
            assertTrue(configurations.none { producer.isConfigurationFromContext(it, outside) })
        }

    fun testGameGutterUsesOnlyValidAuthoredSymbolRangesWhenTheWholeSourceIsAmbiguous() =
        withSource(gameTarget = true) { file, document, snapshot ->
            val owner = checkNotNull(snapshot.active)
            val text = document.text
            val lines =
                text
                    .lineSequence()
                    .withIndex()
                    .filter { it.value.length >= 2 }
                    .take(
                        3,
                    ).map { it.index }
                    .toList()
            assertEquals(3, lines.size)
            val first = lines[0]
            val child = lines[1]
            val legacy = lines[2]

            fun nativeRange(line: Int): org.eclipse.lsp4j.Range =
                org.eclipse.lsp4j.Range(Position(line, 0), Position(line, 2))

            fun symbol(
                name: String,
                region: org.eclipse.lsp4j.Range,
                nested: List<DocumentSymbol> = emptyList(),
            ) = DocumentSymbol().apply {
                this.name = name
                kind = SymbolKind.Function
                range = region
                selectionRange = region
                children = nested
            }

            fun location(
                name: String,
                uri: String,
                region: org.eclipse.lsp4j.Range,
            ) = SymbolInformation().apply {
                this.name = name
                kind = SymbolKind.Function
                this.location = Location(uri, region)
            }
            val uri = file.toNioPath().toUri()
            val extent = SourceSpan(uri, 1, Range(0, text.length), runSourceDigest(text))
            val sdkScope = IntellijActionScope(owner.workspace, uri, extent, owner.module, owner)
            val initial = IntellijActionContext(sdkScope, emptyList())
            nativeReply("actionContext", initial) { body ->
                val request = decode<IntellijActionSelection>(body)
                assertEquals(Range(0, text.length), request.subject.source?.range)
            }
            val malformed =
                listOf(
                    org.eclipse.lsp4j.Range(Position(-1, 0), Position(first, 1)),
                    org.eclipse.lsp4j.Range(Position(document.lineCount, 0), Position(document.lineCount, 2)),
                    org.eclipse.lsp4j.Range(Position(first, -1), Position(first, 1)),
                    org.eclipse.lsp4j.Range(Position(first, 0), Position(first, Integer.MAX_VALUE / 2)),
                    org.eclipse.lsp4j.Range(Position(first, 1), Position(first, 1)),
                    org.eclipse.lsp4j.Range(Position(first, 2), Position(first, 0)),
                )
            val symbols: List<Either<SymbolInformation, DocumentSymbol>> =
                listOf<Either<SymbolInformation, DocumentSymbol>>(
                    Either.forRight(symbol("play", nativeRange(first), listOf(symbol("review", nativeRange(child))))),
                    Either.forLeft(location("unrelated", uri.resolve("Other.sarga").toString(), nativeRange(first))),
                    Either.forLeft(location("export", uri.toString(), nativeRange(legacy))),
                    Either.forRight(symbol("duplicate", nativeRange(first))),
                ) +
                    malformed.mapIndexed {
                        index,
                        span,
                        ->
                        Either.forRight<SymbolInformation, DocumentSymbol>(symbol("invalid-$index", span))
                    }
            nativeSymbols(symbols) { expected -> assertEquals(uri.toString(), expected.textDocument.uri) }
            val origins = listOf(first to ":play", child to ":review", legacy to ":export")
            for ((line, id) in origins) {
                val offset = document.getLineStartOffset(line)
                val point = extent.copy(range = Range(offset, offset))
                val current =
                    IntellijActionCandidate(
                        id,
                        owner,
                        null,
                        null,
                        id,
                        null,
                        "client",
                        false,
                        null,
                        null,
                        null,
                        null,
                        point,
                    )
                val unrelated =
                    IntellijContextualAction("source.run-declared-operation", "Run Plan", listOf(current), null)
                val run = IntellijContextualAction("game.run", "Run Game", listOf(current), null)
                nativeReply("actionContext", IntellijActionContext(sdkScope, listOf(run, unrelated))) { body ->
                    val request = decode<IntellijActionSelection>(body)
                    assertEquals(uri, request.subject.source?.uri)
                    assertEquals(Range(offset, offset + 2), request.subject.source?.range)
                }
            }
            assertEmpty(entries.entries(file, document))
            val found = awaitEntries(file, document)
            assertEquals(origins.map { it.second }, found.map { it.entry.entry })
            assertTrue(found.all { it.entry.family == IntellijEntryFamily.GAME })
        }

    fun testReopeningASourceAfterAnEditCannotKeepThePendingPriorRevisionEntry() =
        withSource { file, document, snapshot ->
            val owner = checkNotNull(snapshot.active)
            val span = SourceSpan(file.toNioPath().toUri(), 1, Range(0, 0), runSourceDigest(document.text))
            val old = nativeEntry(owner, span, ":course-preview")
            val started = CompletableDeferred<Unit>()
            val pending = CompletableFuture<com.google.gson.JsonObject>()
            nativeExchange("actionContext") {
                assertEquals(runSourceDigest(document.text), span.contentDigest)
                started.complete(Unit)
                pending
            }
            assertEmpty(entries.entries(file, document))
            interact { started.await() }
            WriteCommandAction.runWriteCommandAction(project) { document.insertString(0, "// edited\n") }
            val moved = span.copy(range = Range(10, 10), contentDigest = runSourceDigest(document.text))
            val current = nativeEntry(owner, moved, ":course-edited-preview")
            reply(
                owner,
                document,
                listOf(IntellijContextualAction("game.run", "Run Game", listOf(current), null)),
                moved,
            )
            assertEmpty(entries.entries(file, document))
            pending.complete(
                reply(
                    IntellijActionContext(
                        IntellijActionScope(owner.workspace, span.uri, span, owner.module, owner),
                        listOf(IntellijContextualAction("game.run", "Run Game", listOf(old), null)),
                    ),
                ),
            )
            val offered = awaitEntries(file, document).single()
            assertEquals(current.entryId, offered.entry.entry)
            assertEquals(moved.range, offered.entry.source?.range)
            assertFalse(Files.readString(file.toNioPath()).startsWith("// edited"))
        }

    fun testGutterDoesNotRequestAnEntryForAnUnownedOrEmptySource() =
        withSource { file, document, snapshot ->
            WriteCommandAction.runWriteCommandAction(project) { document.setText("") }
            assertEmpty(entries.entries(file, document))
            val adapter = project.service<IntellijAdapter>()
            adapter.projectChanged(ProjectChange(snapshot.workspace.root, null, false))
            UIUtil.dispatchAllInvocationEvents()
            assertNull(adapter.projectFor(file))
            assertEmpty(entries.entries(file, document))
        }

    fun testRunConfigurationProducerRejectsUnboundAndForeignSavedPinsForTheSameEditor() =
        withSource { file, document, snapshot ->
            val owner = checkNotNull(snapshot.active)
            val text = document.text
            val start = text.indexOfFirst { !it.isWhitespace() }
            val location = SourceSpan(file.toNioPath().toUri(), 1, Range(start, start), runSourceDigest(text))
            val run = nativeEntry(owner, location)
            reply(
                owner,
                document,
                listOf(IntellijContextualAction("game.run", "Run Game", listOf(run), null)),
                location,
            )
            assertEmpty(entries.entries(file, document))
            awaitEntries(file, document)
            val producer = SargaRunConfigurationProducer()
            val context = producerContext(file, start, null)
            val offered = checkNotNull(producer.createConfigurationFromContext(context))
            val configuration = offered.configurationSettings.configuration as SargaRunConfiguration
            val binding = checkNotNull(configuration.options.selection().binding)
            val source = checkNotNull(binding.source)
            assertTrue(producer.isConfigurationFromContext(configuration, context))
            configuration.options.role = " "
            assertTrue(producer.isConfigurationFromContext(configuration, context))
            val invalid =
                listOf(
                    binding.copy(source = null),
                    binding.copy(source = source.copy(uri = location.uri.resolve("Other.sarga"))),
                    binding.copy(source = source.copy(range = Range(start + 1, start + 1))),
                    binding.copy(entry = ":alternate"),
                    binding.copy(target = "preview"),
                    binding.copy(role = "server"),
                )
            for (pinned in invalid) {
                configuration.options.bind(pinned)
                assertFalse(pinned.toString(), producer.isConfigurationFromContext(configuration, context))
            }
            configuration.options.entryBinding = null
            assertFalse(producer.isConfigurationFromContext(configuration, context))
        }

    fun testSingleAuthoredEntryCanBeUsedFromItsFileEvenWhenTheCaretIsElsewhere() =
        withSource { file, document, snapshot ->
            val owner = checkNotNull(snapshot.active)
            val text = document.text
            val start = text.indexOfFirst { !it.isWhitespace() }
            val location = SourceSpan(file.toNioPath().toUri(), 1, Range(start, start), runSourceDigest(text))
            val run = nativeEntry(owner, location)
            reply(
                owner,
                document,
                listOf(IntellijContextualAction("game.run", "Run Game", listOf(run), null)),
                location,
            )
            assertEmpty(entries.entries(file, document))
            awaitEntries(file, document)
            val editor = checkNotNull(FileEditorManager.getInstance(project).selectedTextEditor)
            editor.caretModel.moveToOffset(document.getLineStartOffset(document.lineCount - 1))
            val producer = SargaRunConfigurationProducer()
            val context = producerContext(file, start, editor)
            val offer = checkNotNull(producer.createConfigurationFromContext(context))
            val config = offer.configurationSettings.configuration as SargaRunConfiguration
            assertEquals(
                location.range,
                config.options
                    .selection()
                    .binding
                    ?.source
                    ?.range,
            )
            assertEquals(
                run.entryId,
                config.options
                    .selection()
                    .binding
                    ?.entry,
            )
            assertTrue(producer.isConfigurationFromContext(config, context))
        }

    fun testGutterRunOnlyMarkerAndPlainPsiContextHaveDifferentEditorActions() =
        withSource { file, document, snapshot ->
            val owner = checkNotNull(snapshot.active)
            val start = document.text.indexOfFirst { !it.isWhitespace() }
            val location = SourceSpan(file.toNioPath().toUri(), 1, Range(start, start), runSourceDigest(document.text))
            val run = nativeEntry(owner, location)
            reply(
                owner,
                document,
                listOf(IntellijContextualAction("game.run", "Run Game", listOf(run), null)),
                location,
            )
            assertEmpty(entries.entries(file, document))
            awaitEntries(file, document)
            val markers = mutableListOf<LineMarkerInfo<*>>()
            val provider = IntellijRunLineMarkers()
            provider.collectSlowLineMarkers(emptyList(), markers)
            assertEmpty(markers)
            provider.collectSlowLineMarkers(
                listOf(checkNotNull(PsiManager.getInstance(project).findFile(file))),
                markers,
            )
            assertEquals("Run Sarga Entry", markers.single().lineMarkerTooltip)
            val notes =
                com.intellij.psi.PsiFileFactory
                    .getInstance(project)
                    .createFileFromText(
                        "Notes.txt",
                        com.intellij.openapi.fileTypes.PlainTextFileType.INSTANCE,
                        "Scene notes",
                    )
            val context = ConfigurationContext(notes)
            assertNull(SargaRunConfigurationProducer().createConfigurationFromContext(context))
        }

    fun testGutterAndNativeContextDoNotResolveEntriesForAnUnopenedSource() {
        val root = Files.createTempDirectory("sarga-unopened-entry-")
        val path = root.resolve("Course.sarga")
        try {
            Files.copy(environmentPath("SARGA_INTELLIJ_COURSE_PROJECT").resolve(sourcePath), path)
            val file = checkNotNull(VfsUtil.findFile(path, true))
            val psi = checkNotNull(PsiManager.getInstance(project).findFile(file))
            assertNull(FileDocumentManager.getInstance().getCachedDocument(file))
            val markers = mutableListOf<LineMarkerInfo<*>>()
            IntellijRunLineMarkers().collectSlowLineMarkers(listOf(psi), markers)
            assertEmpty(markers)
            assertNull(SargaRunConfigurationProducer().createConfigurationFromContext(ConfigurationContext(psi)))
            assertTrue(FileEditorManager.getInstance(project).openFiles.isEmpty())
        } finally {
            Files.deleteIfExists(path)
            Files.delete(root)
        }
    }

    fun testDetachedSargaScratchDoesNotOfferAProjectRunConfiguration() {
        val scratch =
            PsiFileFactory.getInstance(project).createFileFromText(
                "Course.sarga",
                SargaFileType,
                "val arrivalTitle = \"Arrival\"",
            )
        assertTrue(scratch is SargaPsiFile)
        val markers = mutableListOf<LineMarkerInfo<*>>()
        IntellijRunLineMarkers().collectSlowLineMarkers(listOf(scratch), markers)
        assertEmpty(markers)
        assertNull(SargaRunConfigurationProducer().createConfigurationFromContext(ConfigurationContext(scratch)))
    }

    fun testDebugOnlySdkEntryDoesNotCreateAnUnadvertisedNativeRunConfiguration() =
        withSource { file, document, snapshot ->
            val owner = checkNotNull(snapshot.active)
            val start = document.text.indexOfFirst { !it.isWhitespace() }
            val location = SourceSpan(file.toNioPath().toUri(), 1, Range(start, start), runSourceDigest(document.text))
            val debug = nativeEntry(owner, location)
            reply(
                owner,
                document,
                listOf(IntellijContextualAction("game.debug", "Debug Game", listOf(debug), null)),
                location,
            )
            assertEmpty(entries.entries(file, document))
            assertTrue(awaitEntries(file, document).single().debug)
            val producer = SargaRunConfigurationProducer()
            assertNull(producer.createConfigurationFromContext(producerContext(file, start, null)))
        }

    fun testGutterKeepsTheWholeSourcePlanWhenTheUnrealSymbolSearchReturnsNoRanges() =
        withSource(gameTarget = true) { file, document, snapshot ->
            val owner = checkNotNull(snapshot.active)
            val point = document.text.indexOfFirst { !it.isWhitespace() }
            val location = SourceSpan(file.toNioPath().toUri(), 1, Range(point, point), runSourceDigest(document.text))
            val plan = nativeEntry(owner, location).copy(entryId = ":preview-model")
            reply(
                owner,
                document,
                listOf(IntellijContextualAction("source.build-run-entry", "Run Plan", listOf(plan), null)),
                location,
            )
            nativeSymbols(emptyList()) { assertEquals(location.uri.toString(), it.textDocument.uri) }
            assertEmpty(entries.entries(file, document))
            val admitted = awaitEntries(file, document).single()
            assertEquals(IntellijEntryFamily.PLAN, admitted.entry.family)
            assertEquals(plan.entryId, admitted.entry.entry)
        }

    fun testNativeGutterUnavailableSourceContextCannotAdmitAnAdvertisedAction() =
        withSource { file, document, snapshot ->
            val owner = checkNotNull(snapshot.active)
            val uri = file.toNioPath().toUri()
            val extent = Range(0, document.textLength)
            val point = extent.start
            val location = SourceSpan(uri, 1, Range(point, point), runSourceDigest(document.text))
            val action = IntellijContextualAction("game.run", "Run Game", listOf(nativeEntry(owner, location)), null)
            val admitted = CompletableDeferred<Unit>()
            nativeReply(
                "actionContext",
                IntellijActionContext(
                    IntellijActionScope(owner.workspace, uri, null, owner.module, owner),
                    listOf(action),
                ),
            ) {
                assertEquals(extent, decode<IntellijActionSelection>(it).subject.source?.range)
                admitted.complete(Unit)
            }
            assertEmpty(entries.entries(file, document))
            interact { admitted.await() }
            UIUtil.dispatchAllInvocationEvents()
            assertEmpty(entries.entries(file, document))
        }

    fun testRunConfigurationProducerUsesTheReportedPlanButDoesNotOfferDebugWhenOnlyAnotherRoleSupportsIt() =
        withSource { file, document, snapshot ->
            val owner = checkNotNull(snapshot.active)
            val point = document.text.indexOfFirst { !it.isWhitespace() }
            val location = SourceSpan(file.toNioPath().toUri(), 1, Range(point, point), runSourceDigest(document.text))
            val plan = nativeEntry(owner, location).copy(entryId = ":preview-model")
            val incompatible = plan.copy(role = "server")
            reply(
                owner,
                document,
                listOf(
                    IntellijContextualAction("source.build-run-entry", "Run Plan", listOf(plan), null),
                    IntellijContextualAction("source.debug-entry", "Debug Plan", listOf(incompatible), null),
                ),
                location,
            )
            assertEmpty(entries.entries(file, document))
            assertEquals(2, awaitEntries(file, document).size)
            val producer = SargaRunConfigurationProducer()
            val expected = checkNotNull(producer.createConfigurationFromContext(producerContext(file, point, null)))
            val configuration = expected.configurationSettings.configuration as SargaRunConfiguration
            val selection = checkNotNull(configuration.options.selection().binding)
            assertEquals(IntellijEntryFamily.PLAN, selection.family)
            assertEquals(":preview-model", selection.entry)
            assertEquals("client", selection.role)
            assertFalse(selection.debugEligible)
        }

    fun testSameLinePlanAndGameEntriesRemainAmbiguousToTheNativeRunConfigurationProducer() =
        withSource { file, document, snapshot ->
            val owner = checkNotNull(snapshot.active)
            val start = document.text.indexOfFirst { !it.isWhitespace() }
            val pin = SourceSpan(file.toNioPath().toUri(), 1, Range(start, start), runSourceDigest(document.text))
            val plan = nativeEntry(owner, pin, ":preview-model")
            val game = nativeEntry(owner, pin, ":course-play")
            reply(
                owner,
                document,
                listOf(
                    IntellijContextualAction("source.build-run-entry", "Run Plan", listOf(plan), null),
                    IntellijContextualAction("game.run", "Run Game", listOf(game), null),
                ),
                pin,
            )
            assertEmpty(entries.entries(file, document))
            assertEquals(setOf(plan.entryId, game.entryId), awaitEntries(file, document).map { it.entry.entry }.toSet())
            val editor = checkNotNull(FileEditorManager.getInstance(project).selectedTextEditor)
            editor.caretModel.moveToOffset(start)
            val producer = SargaRunConfigurationProducer()
            assertNull(producer.createConfigurationFromContext(producerContext(file, start, editor)))
        }

    private fun nativeEntry(
        target: TargetRef,
        source: SourceSpan,
        id: String = ":course-play",
    ) = IntellijActionCandidate("Course", target, null, null, id, null, "client", false, null, null, null, null, source)

    private fun producerContext(
        file: VirtualFile,
        offset: Int,
        editor: Editor?,
    ): ConfigurationContext {
        val psi = checkNotNull(PsiManager.getInstance(project).findFile(file))
        val data =
            SimpleDataContext
                .builder()
                .add(CommonDataKeys.PROJECT, project)
                .add(CommonDataKeys.VIRTUAL_FILE, file)
                .add(CommonDataKeys.PSI_ELEMENT, checkNotNull(psi.findElementAt(offset)))
        if (editor != null) data.add(CommonDataKeys.EDITOR, editor)
        return ConfigurationContext.getFromContext(data.build())
    }

    private fun reply(
        owner: TargetRef,
        document: Document,
        actions: List<IntellijContextualAction>,
        span: SourceSpan,
    ) {
        val scope = IntellijActionScope(owner.workspace, span.uri, span, owner.module, owner)
        nativeReply("actionContext", IntellijActionContext(scope, actions)) {
            val selection = decode<IntellijActionSelection>(it)
            assertEquals(owner.workspace, selection.workspace)
            val source = checkNotNull(selection.subject.source)
            assertEquals(span.uri, source.uri)
            assertEquals(Range(0, document.textLength), source.range)
        }
    }

    private fun awaitEntries(
        file: VirtualFile,
        document: Document,
    ): List<IntellijGutterEntry> =
        interact {
            withTimeout(12_000) {
                var offered = emptyList<IntellijGutterEntry>()
                while (offered.isEmpty()) {
                    offered = withContext(Dispatchers.EDT) { entries.entries(file, document) }
                    if (offered.isEmpty()) delay(20)
                }
                offered
            }
        }

    private fun withSource(
        gameTarget: Boolean = false,
        run: (VirtualFile, Document, ProjectSnapshot) -> Unit,
    ) {
        val original = environmentPath("SARGA_INTELLIJ_COURSE_PROJECT").resolve(sourcePath)
        val root = Files.createTempDirectory("sarga-gutter-course-").toRealPath()
        val path = root.resolve("Course.sarga")
        Files.copy(original, path)
        val folder = checkNotNull(VfsUtil.findFile(root, true))
        val file = checkNotNull(VfsUtil.findFile(path, true))
        val workspace = WorkspaceRef("course", root.toUri(), 1)
        val ref = TargetRef(workspace, ":course", "course", "sdk", "graph-r1", SourceDialect.KOTLIN)
        val model =
            TargetModel(
                ref,
                listOf(root.toUri()),
                emptyList(),
                emptyList(),
                emptyList(),
                CapabilitySet(emptySet(), emptyMap(), "registered"),
                gameTarget =
                    if (gameTarget) {
                        PublishedGameTarget(
                            "unreal",
                            "5.8.4",
                            GameTarget(":course:course", "client", "macos", "arm64", "unreal-desktop", "tool-r1"),
                        )
                    } else {
                        null
                    },
            )
        val selected = ProjectSnapshot(workspace, ref.dialect, listOf(model), ref, emptyList())
        val adapter = project.service<IntellijAdapter>()
        val editors = FileEditorManager.getInstance(project)
        ModuleRootModificationUtil.addContentRoot(module, folder)
        try {
            adapter.projectChanged(ProjectChange(workspace.root, selected, false))
            UIUtil.dispatchAllInvocationEvents()
            val editor = checkNotNull(editors.openTextEditor(OpenFileDescriptor(project, file, 0), true))
            run(file, editor.document, selected)
        } finally {
            editors.closeFile(file)
            adapter.projectChanged(ProjectChange(workspace.root, null, false))
            UIUtil.dispatchAllInvocationEvents()
            ModuleRootModificationUtil.updateModel(module) { model ->
                model.contentEntries.firstOrNull { it.file == folder }?.let(model::removeContentEntry)
            }
            Files.delete(path)
            Files.delete(root)
        }
    }
}
