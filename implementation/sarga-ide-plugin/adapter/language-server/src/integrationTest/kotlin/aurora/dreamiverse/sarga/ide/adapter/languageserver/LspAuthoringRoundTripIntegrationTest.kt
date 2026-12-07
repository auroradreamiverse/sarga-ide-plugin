package aurora.dreamiverse.sarga.ide.adapter.languageserver

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.EditorActionSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceSpan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import com.google.gson.Gson
import org.eclipse.lsp4j.CallHierarchyIncomingCallsParams
import org.eclipse.lsp4j.CallHierarchyOutgoingCallsParams
import org.eclipse.lsp4j.CallHierarchyPrepareParams
import org.eclipse.lsp4j.ClientCapabilities
import org.eclipse.lsp4j.CodeAction
import org.eclipse.lsp4j.CodeActionContext
import org.eclipse.lsp4j.CodeActionKind
import org.eclipse.lsp4j.CodeActionParams
import org.eclipse.lsp4j.CodeActionResolveSupportCapabilities
import org.eclipse.lsp4j.CompletionItem
import org.eclipse.lsp4j.CompletionParams
import org.eclipse.lsp4j.DeclarationParams
import org.eclipse.lsp4j.DefinitionParams
import org.eclipse.lsp4j.DiagnosticSeverity
import org.eclipse.lsp4j.DidChangeTextDocumentParams
import org.eclipse.lsp4j.DidChangeWatchedFilesParams
import org.eclipse.lsp4j.DidChangeWorkspaceFoldersParams
import org.eclipse.lsp4j.DidCloseTextDocumentParams
import org.eclipse.lsp4j.DidOpenTextDocumentParams
import org.eclipse.lsp4j.DidSaveTextDocumentParams
import org.eclipse.lsp4j.DocumentFormattingParams
import org.eclipse.lsp4j.DocumentHighlightParams
import org.eclipse.lsp4j.DocumentRangeFormattingParams
import org.eclipse.lsp4j.DocumentSymbolParams
import org.eclipse.lsp4j.FileChangeType
import org.eclipse.lsp4j.FileEvent
import org.eclipse.lsp4j.FoldingRangeRequestParams
import org.eclipse.lsp4j.FormattingOptions
import org.eclipse.lsp4j.HoverParams
import org.eclipse.lsp4j.ImplementationParams
import org.eclipse.lsp4j.InitializedParams
import org.eclipse.lsp4j.InlayHintParams
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range
import org.eclipse.lsp4j.ReferenceContext
import org.eclipse.lsp4j.ReferenceParams
import org.eclipse.lsp4j.RenameParams
import org.eclipse.lsp4j.SemanticTokensParams
import org.eclipse.lsp4j.SignatureHelpParams
import org.eclipse.lsp4j.TextDocumentContentChangeEvent
import org.eclipse.lsp4j.TextDocumentEdit
import org.eclipse.lsp4j.TextDocumentIdentifier
import org.eclipse.lsp4j.TextDocumentItem
import org.eclipse.lsp4j.TypeDefinitionParams
import org.eclipse.lsp4j.TypeHierarchyPrepareParams
import org.eclipse.lsp4j.TypeHierarchySubtypesParams
import org.eclipse.lsp4j.TypeHierarchySupertypesParams
import org.eclipse.lsp4j.VersionedTextDocumentIdentifier
import org.eclipse.lsp4j.WorkspaceFolder
import org.eclipse.lsp4j.WorkspaceFoldersChangeEvent
import org.eclipse.lsp4j.WorkspaceSymbolParams
import org.eclipse.lsp4j.jsonrpc.ResponseErrorException
import org.eclipse.lsp4j.jsonrpc.messages.ResponseErrorCode
import org.eclipse.lsp4j.services.TextDocumentService
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Range as SourceRange

@EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
@EnabledIfEnvironmentVariable(named = "SARGA_HOME", matches = ".+")
@Timeout(AUTHORING_TIMEOUT_SECONDS)
class LspAuthoringRoundTripIntegrationTest {
    @TempDir
    lateinit var sandbox: Path

    @Test
    fun usesOneUnsavedSourceRevisionForSdkAnalysisCompletionNavigationAndRename() {
        val project =
            Files.createSymbolicLink(
                sandbox.resolve("linked-studio"),
                scaffoldAuthoringProject(sandbox).toRealPath(),
            )
        val path = project.resolve("src/main/sarga/example/Main.sarga")
        val saved = Files.readString(path)
        val source = saved + BAND_AUTHORING_SOURCE
        val document = TextDocumentIdentifier(path.toUri().toString())
        session { server, editor ->
            val target = selectProject(server, editor, project)
            val features = registeredAuthoringFeatures(editor)
            val use = position(source, source.lastIndexOf("shadeValue") + 1)
            val service = server.textDocumentService
            val completed = assertUnsavedAuthoring(service, editor, document, source, use)
            assertReferences(service, document, source, use)
            assertTypedNavigation(service, document, source, use)
            assertInvalidPositionIsRejected(service, document, source)
            assertFormatAndFold(service, editor, document, source)
            assertRevisionChange(service, editor, document, source, completed)
            assertEquals(saved, Files.readString(path))
            assertGraphInvalidation(server, editor, project, target, features)
            service.didOpen(
                DidOpenTextDocumentParams(TextDocumentItem(document.uri, "sarga-kotlin", SOURCE_VERSION, source)),
            )
            assertEquals(SOURCE_VERSION, editor.diagnostics.next(RESPONSE_TIMEOUT_SECONDS).version)
            assertContentModified(service, completed)
            service.didClose(DidCloseTextDocumentParams(document))
            assertDetachedAliasIsIgnored(service, editor, document, project, source)
        }
    }

    @Test
    fun refusesRenameForAnEditorWithoutVersionedWorkspaceEdits() {
        val project = scaffoldAuthoringProject(sandbox).toRealPath()
        val path = project.resolve("src/main/sarga/example/Main.sarga")
        val saved = Files.readString(path)
        val source = saved + BAND_AUTHORING_SOURCE
        val document = TextDocumentIdentifier(path.toUri().toString())
        session { server, editor ->
            selectProject(server, editor, project, authoringCapabilities(supportsVersionedEdits = false))
            registeredAuthoringFeatures(editor, AUTHORING_FEATURES - setOf("rename", "codeAction"))
            val service = server.textDocumentService
            service.didOpen(
                DidOpenTextDocumentParams(TextDocumentItem(document.uri, "sarga-kotlin", SOURCE_VERSION, source)),
            )
            assertEquals(SOURCE_VERSION, editor.diagnostics.next().version)
            val use = position(source, source.lastIndexOf("shadeValue") + 1)
            assertNull(await(service.rename(RenameParams(document, use, "keyLightShade"))))
            val selection = Range(Position(0, 0), position(source, source.length))
            val action = CodeActionParams(document, selection, CodeActionContext(emptyList()))
            assertTrue(await(service.codeAction(action)).isEmpty())
            val request =
                AuthoringEditRequest(
                    document.uri,
                    SOURCE_VERSION,
                    "quickFix",
                    SourceRange(0, source.length),
                    EditorActionSelection(),
                )
            val preview = await(server.authoringEditPreview(request))
            assertNull(preview.value)
            assertEquals("authoring.edit-stale", preview.diagnostics.single().code)
            assertEquals(saved, Files.readString(path))
        }
    }

    @Nested
    inner class NativeCodeActions {
        @Test
        fun previewsExtractAndInlineWithoutChangingTheEditorBufferOrSavedSource() {
            val project = scaffoldAuthoringProject(sandbox).toRealPath()
            val path = project.resolve("src/main/sarga/example/Main.sarga")
            val saved = Files.readString(path)
            val source =
                """
                package example
                fun shotLabel(): String {
                    val label = "🎬"
                    return label
                }
                """.trimIndent()
            val document = TextDocumentIdentifier(path.toUri().toString())
            session { server, editor ->
                selectProject(server, editor, project)
                openRefactoringSource(server, editor, document, SOURCE_VERSION, source)
                val literal = authoredRange(source, "\"🎬\"")
                val extract =
                    AuthoringEditRequest(
                        document.uri,
                        SOURCE_VERSION,
                        "extract",
                        literal,
                        EditorActionSelection(declarationKind = "variable", name = "shotMarker"),
                    )
                val extraction = previewEdits(server, extract).single()
                assertEquals(SOURCE_VERSION, extraction.textDocument.version)
                val inserted = extraction.edits.map { it.left }
                assertTrue(inserted.any { "val shotMarker" in it.newText && "🎬" in it.newText })
                assertTrue(inserted.any { it.newText == "shotMarker" && it.range == editorRange(source, literal) })

                val use = authoredRange(source, "label", source.lastIndexOf("return"))
                val symbol = refactoringSymbol(server, document, use)
                val inline =
                    extract.copy(
                        action = "inline",
                        range = use,
                        selection = EditorActionSelection(symbolId = symbol, usage = "allInScope"),
                    )
                val inlined = previewEdits(server, inline).single()
                assertEquals(document.uri, inlined.textDocument.uri)
                assertEquals(SOURCE_VERSION, inlined.textDocument.version)
                val replacements = inlined.edits.map { it.left }
                assertTrue(replacements.any { "🎬" in it.newText && it.range == editorRange(source, use) })
                assertTrue(replacements.any { it.newText.isEmpty() })
                assertEquals(extraction, previewEdits(server, extract).single())
                assertEquals(saved, Files.readString(path))
            }
        }

        @Test
        fun reviewsTheMoveAgainstBothOpenDocumentVersionsAndRejectsAnOldDestination() {
            val project = scaffoldAuthoringProject(sandbox).toRealPath()
            val path = project.resolve("src/main/sarga/example/Main.sarga")
            val destination = path.resolveSibling("ShotLabels.sarga")
            val saved = Files.readString(path)
            val source = "package example\nprivate fun spareShot() = 2\nfun shotCount() = 4\n"
            val peer = "package example\n"
            val document = TextDocumentIdentifier(path.toUri().toString())
            val other = TextDocumentIdentifier(destination.toUri().toString())
            session { server, editor ->
                val target = selectProject(server, editor, project)
                openRefactoringSource(server, editor, document, SOURCE_VERSION, source)
                val peerVersion = SOURCE_VERSION + 1
                openRefactoringSource(server, editor, other, peerVersion, peer)
                val range = authoredRange(source, "spareShot")
                val insertion =
                    SourceSpan(destination.toUri(), peerVersion.toLong(), SourceRange(peer.length, peer.length))
                val selection =
                    EditorActionSelection(
                        symbolId = refactoringSymbol(server, document, range),
                        destination = insertion,
                    )
                val move = AuthoringEditRequest(document.uri, SOURCE_VERSION, "move", range, selection, target)
                val edits = previewEdits(server, move).associateBy { it.textDocument.uri }
                val removal = edits.getValue(document.uri)
                assertEquals(SOURCE_VERSION, removal.textDocument.version)
                assertEquals(
                    "",
                    removal.edits
                        .single()
                        .left.newText,
                )
                val added = edits.getValue(other.uri)
                assertEquals(peerVersion, added.textDocument.version)
                assertTrue(
                    "private fun spareShot() = 2" in
                        added.edits
                            .single()
                            .left.newText,
                )
                val span = insertion.copy(revision = peerVersion.toLong() - 1)
                val stale =
                    await(server.authoringEditPreview(move.copy(selection = selection.copy(destination = span))))
                assertNull(stale.value)
                assertEquals("sdk.editor-edits", stale.diagnostics.single().code)
                val otherGraph = target.copy(graphFingerprint = "earlier-shot-graph")
                val wrongTarget = await(server.authoringEditPreview(move.copy(target = otherGraph)))
                assertNull(wrongTarget.value)
                assertEquals("authoring.edit-stale", wrongTarget.diagnostics.single().code)
                val context = AuthoringEditContextRequest(document.uri, SOURCE_VERSION, range, otherGraph)
                val noContext = await(server.authoringEditContext(context))
                assertNull(noContext.value)
                assertEquals("authoring.edit-stale", noContext.diagnostics.single().code)
                assertEquals(saved, Files.readString(path))
                assertFalse(Files.exists(destination))
            }
        }

        private fun openRefactoringSource(
            server: TestServer,
            editor: Editor,
            document: TextDocumentIdentifier,
            version: Int,
            text: String,
        ) {
            server.textDocumentService.didOpen(
                DidOpenTextDocumentParams(TextDocumentItem(document.uri, "sarga-kotlin", version, text)),
            )
            val diagnostic = editor.diagnostics.next(RESPONSE_TIMEOUT_SECONDS)
            assertEquals(document.uri, diagnostic.uri)
            assertEquals(version, diagnostic.version)
            assertFalse(diagnostic.diagnostics.any { it.severity == DiagnosticSeverity.Error })
        }

        private fun authoredRange(
            source: String,
            token: String,
            from: Int = 0,
        ): SourceRange {
            val start = source.indexOf(token, from)
            check(start >= 0)
            return SourceRange(start, start + token.length)
        }

        private fun editorRange(
            source: String,
            range: SourceRange,
        ) = Range(position(source, range.start), position(source, range.end))

        private fun refactoringSymbol(
            server: TestServer,
            document: TextDocumentIdentifier,
            range: SourceRange,
        ): String {
            val found =
                await(server.authoringEditContext(AuthoringEditContextRequest(document.uri, SOURCE_VERSION, range)))
            return checkNotNull(found.value?.symbol?.symbolId) { found.diagnostics.joinToString { it.message } }
        }

        private fun previewEdits(
            server: TestServer,
            request: AuthoringEditRequest,
        ): List<TextDocumentEdit> {
            val reply = await(server.authoringEditPreview(request))
            val preview = checkNotNull(reply.value) { reply.diagnostics.joinToString { "${it.code}: ${it.message}" } }
            assertTrue(preview.revision?.isNotEmpty() == true)
            assertTrue(preview.diagnostics.none { it.severity == "error" })
            return preview.edit.documentChanges.map { it.left }
        }

        @Test
        fun scopesSdkDiagnosticsAndMemberEditsToTheSelectedDeclaration() {
            val project = scaffoldAuthoringProject(sandbox).toRealPath()
            val path = project.resolve("src/main/sarga/example/Main.sarga")
            val saved = Files.readString(path)
            val source =
                """
                package example
                interface ShotTitle { fun title(): String }
                class ReviewShot : ShotTitle { }
                interface RenderSize { fun width(): Int }
                class ReviewFrame : RenderSize { }
                fun approvedFrame() = 24
                """.trimIndent()
            val document = TextDocumentIdentifier(path.toUri().toString())
            session { server, editor ->
                selectProject(server, editor, project)
                val service = server.textDocumentService
                service.didOpen(
                    DidOpenTextDocumentParams(TextDocumentItem(document.uri, "sarga-kotlin", SOURCE_VERSION, source)),
                )
                assertEquals(SOURCE_VERSION, editor.diagnostics.next(RESPONSE_TIMEOUT_SECONDS).version)
                val refactor = CodeActionContext(emptyList(), listOf(CodeActionKind.RefactorRewrite))
                val selections = mapOf("ReviewShot" to "title", "ReviewFrame" to "width", "approvedFrame" to null)
                for ((name, required) in selections) {
                    val start = source.indexOf(name)
                    val range = SourceRange(start, start + name.length)
                    val context =
                        checkNotNull(
                            await(
                                server.authoringEditContext(
                                    AuthoringEditContextRequest(document.uri, SOURCE_VERSION, range),
                                ),
                            ).value,
                        )
                    val selected = Range(position(source, range.start), position(source, range.end))
                    val actions = await(service.codeAction(CodeActionParams(document, selected, refactor)))
                    if (required == null) {
                        assertTrue(context.diagnostics.isEmpty())
                        assertTrue(context.candidates.isEmpty())
                        assertTrue(actions.isEmpty())
                    } else {
                        assertTrue(context.diagnostics.isNotEmpty())
                        assertTrue(
                            context.diagnostics.all {
                                val span = checkNotNull(it.authored)
                                span.uri == path.toUri() && span.range.start <= range.end &&
                                    span.range.end >= range.start
                            },
                        )
                        assertEquals(listOf(required), context.candidates.map { it.label })
                        val action = actions.single().right
                        assertEquals("Generate $required", action.title)
                        val edit =
                            action.edit.documentChanges
                                .single()
                                .left
                        assertEquals(SOURCE_VERSION, edit.textDocument.version)
                        assertEquals(document.uri, edit.textDocument.uri)
                        assertTrue(edit.edits.any { "override fun $required" in it.left.newText })
                    }
                }
                assertEquals(saved, Files.readString(path))
            }
        }

        @Test
        fun returnsVersionedGeneratedMemberThroughStandardCodeAction() {
            val project = scaffoldAuthoringProject(sandbox).toRealPath()
            val path = project.resolve("src/main/sarga/example/Main.sarga")
            val saved = Files.readString(path)
            val source =
                saved + "\ninterface BandTitle { fun title(): String }\nclass BandShot : BandTitle { }\n" +
                    "interface BandLength { fun millimetres(): Int }\nclass BandDimensions : BandLength { }\n"
            val document = TextDocumentIdentifier(path.toUri().toString())
            session { server, editor ->
                selectProject(server, editor, project)
                registeredAuthoringFeatures(editor)
                val service = server.textDocumentService
                service.didOpen(
                    DidOpenTextDocumentParams(TextDocumentItem(document.uri, "sarga-kotlin", SOURCE_VERSION, source)),
                )
                assertEquals(SOURCE_VERSION, editor.diagnostics.next(RESPONSE_TIMEOUT_SECONDS).version)
                val start = source.lastIndexOf("BandShot")
                val selection = Range(position(source, start), position(source, start + "BandShot".length))
                val requested =
                    CodeActionParams(document, selection, CodeActionContext(emptyList(), listOf("refactor")))
                val action = await(service.codeAction(requested)).single().right
                assertEquals("Generate title", action.title)
                val match = CodeActionContext(emptyList(), listOf(CodeActionKind.RefactorRewrite))
                val exact = CodeActionParams(document, selection, match)
                assertEquals(action, await(service.codeAction(exact)).single().right)
                val edit =
                    action.edit.documentChanges
                        .single()
                        .left
                assertEquals(SOURCE_VERSION, edit.textDocument.version)
                assertTrue(edit.edits.any { "override fun title(): String" in it.left.newText })
                val offsets = SourceRange(start, start + "BandShot".length)
                assertReviewedMember(server, document, offsets, action)
                assertEquals(saved, Files.readString(path))
            }
        }

        private fun assertReviewedMember(
            server: TestServer,
            document: TextDocumentIdentifier,
            offsets: SourceRange,
            action: CodeAction,
        ) {
            val scope = AuthoringEditContextRequest(document.uri, SOURCE_VERSION, offsets)
            val context = checkNotNull(await(server.authoringEditContext(scope)).value)
            val candidate = context.candidates.single { it.kind == "generateMembers" && it.label == "title" }
            assertEquals(document.uri, candidate.source.uri.toString())
            assertTrue(context.diagnostics.all { it.authored?.uri.toString() == document.uri })
            context.symbol?.let { assertEquals(document.uri, it.source.uri.toString()) }
            val request =
                AuthoringEditRequest(
                    document.uri,
                    SOURCE_VERSION,
                    candidate.kind,
                    candidate.source.range,
                    EditorActionSelection(typeSymbolId = candidate.symbolId, memberIds = listOf(candidate.id)),
                )
            val preview = checkNotNull(await(server.authoringEditPreview(request)).value)
            assertEquals(action.edit, preview.edit)
            assertTrue(preview.revision?.isNotEmpty() == true)
            assertTrue(preview.diagnostics.none { it.severity == "error" })
            val staleContext = await(server.authoringEditContext(scope.copy(version = SOURCE_VERSION - 1)))
            assertNull(staleContext.value)
            assertEquals("authoring.edit-stale", staleContext.diagnostics.single().code)
            val stalePreview = await(server.authoringEditPreview(request.copy(version = SOURCE_VERSION - 1)))
            assertNull(stalePreview.value)
            assertEquals("authoring.edit-stale", stalePreview.diagnostics.single().code)
            val missing = await(server.authoringEditPreview(request.copy(selection = EditorActionSelection())))
            assertNull(missing.value)
            assertTrue(missing.diagnostics.isNotEmpty())
        }
    }

    @Test
    fun registersOnlyTheFeatureTheEditorSupports() {
        val project = scaffoldAuthoringProject(sandbox).toRealPath()
        val options =
            Gson().fromJson(
                """{"workspace":{"didChangeWatchedFiles":{"dynamicRegistration":true},"workspaceEdit":{"documentChanges":true}},
                "textDocument":{"hover":{"dynamicRegistration":true},"completion":{"dynamicRegistration":false},
                "semanticTokens":{"dynamicRegistration":false},"rename":{"dynamicRegistration":false}}}""",
                ClientCapabilities::class.java,
            )
        session { server, editor ->
            selectProject(server, editor, project, options)
            registeredAuthoringFeatures(editor, setOf("hover"))
        }
    }

    @Test
    fun withdrawsDiagnosticsFromAnOpenBufferWhenItsBuildGraphChanges() {
        val real = scaffoldAuthoringProject(sandbox).toRealPath()
        val project = Files.createSymbolicLink(sandbox.resolve("studio-graph"), real)
        val authored = project.resolve("src/main/sarga/example/Main.sarga")
        val saved = Files.readString(authored)
        val invalid = saved + "\nval cameraExposure: Int = \"bright\"\n"
        val document = TextDocumentIdentifier(authored.toUri().toString())
        session { server, editor ->
            selectProject(server, editor, project)
            val features = registeredAuthoringFeatures(editor)
            val service = server.textDocumentService
            service.didOpen(
                DidOpenTextDocumentParams(TextDocumentItem(document.uri, "sarga-kotlin", SOURCE_VERSION, invalid)),
            )
            val current = editor.diagnostics.next(COLD_ANALYSIS_TIMEOUT_SECONDS)
            assertTrue(current.diagnostics.any { it.severity == DiagnosticSeverity.Error })
            val settings = project.resolve("build.gradle.kts")
            Files.writeString(settings, "\n// Graph configuration changed.\n", StandardOpenOption.APPEND)
            val event = FileEvent(settings.toUri().toString(), FileChangeType.Changed)
            server.workspaceService.didChangeWatchedFiles(DidChangeWatchedFilesParams(listOf(event)))
            val revoked =
                editor.unregistrations
                    .next()
                    .unregisterations
                    .map { it.method }
                    .toSet()
            assertEquals(features, revoked)
            val cleared = editor.diagnostics.next()
            assertEquals(document.uri, cleared.uri)
            assertEquals(SOURCE_VERSION, cleared.version)
            assertTrue(cleared.diagnostics.isEmpty())
            val unbound = await(service.completion(CompletionParams(document, Position(0, 0))))
            assertTrue(unbound.left.isEmpty())
            assertEquals(saved, Files.readString(authored))
        }
    }

    @Test
    fun reanalyzesAnOpenStoryboardSourceWhenItsProjectAppearsAndDisappears() {
        val template = scaffoldAuthoringProject(sandbox).toRealPath()
        val root = Files.createDirectory(sandbox.resolve("canvas")).toRealPath()
        val project = Files.createDirectory(root.resolve("storyboard-tools"))
        val source = Files.createDirectories(project.resolve("src/main/sarga/example")).resolve("Main.sarga")
        val disk = "package example\nfun posterExposure(): Int = 2\n"
        Files.writeString(source, disk)
        val overlay = disk.replace("= 2", "= missingPosterExposure")
        val document = TextDocumentIdentifier(source.toUri().toString())
        val missing = position(overlay, overlay.indexOf("missingPosterExposure"))

        session { server, editor ->
            await(server.initialize(initialize(root)))
            server.initialized(InitializedParams())
            editor.registrations.next()
            val service = server.textDocumentService
            val opened = TextDocumentItem(document.uri, "sarga-kotlin", SOURCE_VERSION, overlay)
            service.didOpen(DidOpenTextDocumentParams(opened))
            val unowned = editor.diagnostics.next()
            assertTrue(unowned.diagnostics.isEmpty())

            for (file in listOf("gradle.properties", "sarga.build.json")) {
                Files.copy(template.resolve(file), project.resolve(file))
            }
            val declaration =
                Files.writeString(
                    project.resolve("sarga.project.json"),
                    """
                    {
                      "schemaVersion": 1,
                      "projects": [{"projectPath": ":", "directory": ""}],
                      "targets": [{
                        "id": ":main",
                        "kind": "MODEL",
                        "providerClass": "example.MainModel",
                        "sourceRoots": [{"id": "main", "sargaRoot": "src/main/sarga", "kotlinRoot": "src/main/kotlin"}]
                      }]
                    }
                    """.trimIndent(),
                )
            val declarationUri = declaration.toUri()
            val published = FileEvent(declarationUri.toString(), FileChangeType.Created)
            server.workspaceService.didChangeWatchedFiles(DidChangeWatchedFilesParams(listOf(published)))
            val discovered = checkNotNull(editor.changes.next().project)
            assertEquals(project.toUri(), discovered.workspace.root)
            val diagnostics = editor.diagnostics.next(COLD_ANALYSIS_TIMEOUT_SECONDS)
            assertEquals(document.uri, diagnostics.uri)
            assertEquals(SOURCE_VERSION, diagnostics.version)
            assertTrue(
                diagnostics.diagnostics.any { it.code?.left == "UNRESOLVED_REFERENCE" && it.range.start == missing },
            )

            val folder = WorkspaceFolder(root.toUri().toString(), root.fileName.toString())
            val removed = WorkspaceFoldersChangeEvent(emptyList(), listOf(folder))
            server.workspaceService.didChangeWorkspaceFolders(DidChangeWorkspaceFoldersParams(removed))
            assertNull(editor.changes.next().project)
            val withdrawn = editor.diagnostics.next()
            assertEquals(document.uri, withdrawn.uri)
            assertEquals(SOURCE_VERSION, withdrawn.version)
            assertTrue(withdrawn.diagnostics.isEmpty())
            val stale = await(server.currentProject(discovered.workspace))
            assertEquals("workspace.revision", stale.diagnostics.single().code)

            val added = WorkspaceFoldersChangeEvent(listOf(folder), emptyList())
            server.workspaceService.didChangeWorkspaceFolders(DidChangeWorkspaceFoldersParams(added))
            val rediscovered = checkNotNull(editor.changes.next().project)
            assertEquals(project.toUri(), rediscovered.workspace.root)
            val registered = editor.diagnostics.next(COLD_ANALYSIS_TIMEOUT_SECONDS)
            assertEquals(SOURCE_VERSION, registered.version)
            assertTrue(
                registered.diagnostics.any { it.code?.left == "UNRESOLVED_REFERENCE" && it.range.start == missing },
            )
            assertEquals(disk, Files.readString(source))
            assertFalse(Files.exists(project.resolve(".gradle")))
        }
    }

    private fun assertDetachedAliasIsIgnored(
        service: TextDocumentService,
        editor: Editor,
        document: TextDocumentIdentifier,
        link: Path,
        source: String,
    ) {
        assertTrue(
            editor.diagnostics
                .next()
                .diagnostics
                .isEmpty(),
        )
        val unrelated = Files.createDirectory(sandbox.resolve("other-studio"))
        Files.delete(link)
        Files.createSymbolicLink(link, unrelated)
        service.didOpen(
            DidOpenTextDocumentParams(TextDocumentItem(document.uri, "sarga-kotlin", SOURCE_VERSION, source)),
        )
        val unbound = editor.diagnostics.next()
        assertEquals(document.uri, unbound.uri)
        assertTrue(unbound.diagnostics.isEmpty())
        val completion = await(service.completion(CompletionParams(document, Position(0, 0))))
        assertTrue(completion.left.isEmpty())
    }

    @Nested
    inner class NativeNavigation {
        @Test
        fun workspaceSymbolSearchUsesSavedAndUnsavedCompilerDeclarations() {
            val project = scaffoldAuthoringProject(sandbox)
            val authored = project.resolve("src/main/sarga/example/Main.sarga").toRealPath()
            val saved = "package example\nfun savedLensExposure() = 4\n"
            Files.writeString(authored, saved)
            session { server, editor ->
                val options = authoringCapabilities(supportsVersionedEdits = true)
                options.workspace.symbol =
                    org.eclipse.lsp4j
                        .SymbolCapabilities()
                        .apply { dynamicRegistration = true }
                selectProject(server, editor, project, options)
                editor.registrations.next()
                val registration =
                    editor.registrations
                        .next()
                        .registrations
                        .single { it.method == "workspace/symbol" }
                assertEquals("sarga-workspace-symbols", registration.id)

                fun search(): List<Pair<String, String>> =
                    await(server.workspaceService.symbol(WorkspaceSymbolParams("LensExposure"))).map(
                        { symbols -> symbols.map { it.name to it.location.uri } },
                        { symbols ->
                            symbols.map { symbol ->
                                val uri = symbol.location.map({ it.uri }, { it.uri })
                                symbol.name to uri
                            }
                        },
                    )

                val uri = authored.toUri().toString()
                assertEquals(listOf("savedLensExposure" to uri), search())
                val buffer = saved.replace("savedLensExposure", "unsavedLensExposure")
                server.textDocumentService.didOpen(
                    DidOpenTextDocumentParams(TextDocumentItem(uri, "sarga-kotlin", 1, buffer)),
                )
                editor.diagnostics.next()
                assertEquals(listOf("unsavedLensExposure" to uri), search())
                assertEquals(saved, Files.readString(authored))
            }
        }

        @Test
        fun returnsEveryStoryboardPreviewCallerAcrossSdkPages() {
            val project = scaffoldAuthoringProject(sandbox)
            val authored = project.resolve("src/main/sarga/example/Main.sarga").toRealPath()
            val document = TextDocumentIdentifier(authored.toUri().toString())
            val names = (1..55).map { "previewStoryboardShot$it" }
            val renderer = "fun renderShotThumbnail() = 32"
            val saved =
                buildString {
                    appendLine("package example")
                    appendLine(renderer)
                    for (name in names) appendLine("fun $name() = renderShotThumbnail()")
                }
            Files.writeString(authored, saved)
            session { server, editor ->
                val options = authoringCapabilities(supportsVersionedEdits = true)
                options.textDocument.callHierarchy = org.eclipse.lsp4j.CallHierarchyCapabilities(true)
                selectProject(server, editor, project, options)
                val symbols =
                    await(server.workspaceService.symbol(WorkspaceSymbolParams("previewStoryboardShot")))
                        .map({ results -> results.map { it.name } }, { results -> results.map { it.name } })
                assertEquals(names.size, symbols.size)
                assertEquals(names.toSet(), symbols.toSet())

                val service = server.textDocumentService
                val overlay = saved.replace("renderShotThumbnail() = 32", "renderShotThumbnail() = 64")
                val opened = TextDocumentItem(document.uri, "sarga-kotlin", SOURCE_VERSION, overlay)
                service.didOpen(DidOpenTextDocumentParams(opened))
                assertEquals(SOURCE_VERSION, editor.diagnostics.next().version)
                val caret = position(overlay, overlay.indexOf("renderShotThumbnail") + 1)
                val anchor = await(service.prepareCallHierarchy(CallHierarchyPrepareParams(document, caret))).single()
                val incoming = await(service.callHierarchyIncomingCalls(CallHierarchyIncomingCallsParams(anchor)))
                val calls = incoming.associateBy { it.from.name }
                assertEquals(names.size, incoming.size)
                assertEquals(names.toSet(), calls.keys)
                for ((name, call) in calls) {
                    val statement = "fun $name() = "
                    val start = overlay.indexOf(statement) + statement.length
                    val end = start + "renderShotThumbnail()".length
                    val range = Range(position(overlay, start), position(overlay, end))
                    assertEquals(listOf(range), call.fromRanges)
                    assertEquals(document.uri, call.from.uri)
                }
                val beyondDocument = Position(overlay.lineSequence().count() + 1, 0)
                val missing = CallHierarchyPrepareParams(document, beyondDocument)
                assertTrue(await(service.prepareCallHierarchy(missing)).isEmpty())
                assertEquals(saved, Files.readString(authored))
            }
        }

        @Test
        fun expandsNativeTypeAndCallTreesAndRejectsAnOldAnchor() {
            val project = scaffoldAuthoringProject(sandbox)
            val authored = project.resolve("src/main/sarga/example/Main.sarga").toRealPath()
            val source = Files.readString(authored) + BAND_AUTHORING_SOURCE
            session { server, editor ->
                val options = authoringCapabilities(supportsVersionedEdits = true)
                options.textDocument.typeHierarchy = org.eclipse.lsp4j.TypeHierarchyCapabilities(true)
                options.textDocument.callHierarchy = org.eclipse.lsp4j.CallHierarchyCapabilities(true)
                selectProject(server, editor, project, options)
                editor.registrations.next()
                val methods =
                    editor.registrations
                        .next()
                        .registrations
                        .map { it.method }
                assertTrue("textDocument/prepareTypeHierarchy" in methods)
                assertTrue("textDocument/prepareCallHierarchy" in methods)
                val service = server.textDocumentService
                val doc = TextDocumentIdentifier(authored.toUri().toString())
                service.didOpen(DidOpenTextDocumentParams(TextDocumentItem(doc.uri, "sarga-kotlin", 1, source)))
                editor.diagnostics.next(COLD_ANALYSIS_TIMEOUT_SECONDS)

                val lens = position(source, source.indexOf("class StudioLens") + "class ".length + 1)
                val type = await(service.prepareTypeHierarchy(TypeHierarchyPrepareParams(doc, lens))).single()
                assertEquals("StudioLens", type.name)
                val parents = await(service.typeHierarchySupertypes(TypeHierarchySupertypesParams(type)))
                assertEquals(listOf("LensCalibration"), parents.map { it.name })
                val descendants = await(service.typeHierarchySubtypes(TypeHierarchySubtypesParams(parents.single())))
                assertEquals(listOf("StudioLens"), descendants.map { it.name })

                val call = position(source, source.indexOf("shadeValue()") + 1)
                val selected = await(service.prepareCallHierarchy(CallHierarchyPrepareParams(doc, call))).single()
                assertEquals("shadeValue", selected.name)
                val callers = await(service.callHierarchyIncomingCalls(CallHierarchyIncomingCallsParams(selected)))
                assertEquals(listOf("frameShade"), callers.map { it.from.name })
                val called =
                    await(service.callHierarchyOutgoingCalls(CallHierarchyOutgoingCallsParams(callers.single().from)))
                assertEquals(listOf("shadeValue"), called.map { it.to.name })

                val original = selected.data
                val anchor = Gson().toJsonTree(original).asJsonObject
                val withoutSymbol = anchor.deepCopy().apply { remove("symbolId") }
                val withoutUri = anchor.deepCopy().apply { remove("uri") }
                val blankUri = anchor.deepCopy().apply { addProperty("uri", " ") }
                val legacyAnchor = listOf("shadeValue", SOURCE_VERSION)
                val incoming = CallHierarchyIncomingCallsParams(selected)
                for (incomplete in listOf(withoutSymbol, withoutUri, blankUri, legacyAnchor)) {
                    selected.data = incomplete
                    assertTrue(await(service.callHierarchyIncomingCalls(incoming)).isEmpty())
                }
                selected.data =
                    anchor.deepCopy().apply {
                        getAsJsonObject("target").addProperty("graphFingerprint", "earlier-call-graph")
                    }
                val oldGraph =
                    assertThrows(ExecutionException::class.java) {
                        await(service.callHierarchyIncomingCalls(incoming))
                    }
                val graphError = assertInstanceOf(ResponseErrorException::class.java, oldGraph.cause)
                assertEquals(ResponseErrorCode.ContentModified.value, graphError.responseError.code)
                selected.data = original

                val changed = TextDocumentContentChangeEvent(source + "\n")
                val identifier = VersionedTextDocumentIdentifier(doc.uri, 2)
                service.didChange(DidChangeTextDocumentParams(identifier, listOf(changed)))
                editor.diagnostics.next()
                val failure =
                    assertThrows(ExecutionException::class.java) {
                        await(service.typeHierarchySupertypes(TypeHierarchySupertypesParams(type)))
                    }
                val error = assertInstanceOf(ResponseErrorException::class.java, failure.cause)
                assertEquals(ResponseErrorCode.ContentModified.value, error.responseError.code)
            }
        }
    }

    @Nested
    inner class V11Authoring {
        @Test
        fun resolvesOrganizeImportsForTheReviewedEditorVersion() {
            val project = scaffoldAuthoringProject(sandbox)
            val path = project.resolve("src/main/sarga/example/Main.sarga").toRealPath()
            val saved = Files.readString(path)
            val source =
                """
                package example
                import java.io.File
                import java.net.URI as Url
                import java.time.Instant
                fun label(input: Url) = "${'$'}input at ${'$'}{Instant.EPOCH}"
                """.trimIndent()
            val document = TextDocumentIdentifier(path.toUri().toString())
            session { server, editor ->
                val options = authoringCapabilities(supportsVersionedEdits = true)
                options.textDocument.codeAction.resolveSupport = CodeActionResolveSupportCapabilities(listOf("edit"))
                selectProject(server, editor, project, options)
                editor.registrations.next()
                val registered =
                    editor.registrations.next().registrations.single {
                        it.method ==
                            "textDocument/codeAction"
                    }
                assertTrue(
                    Gson()
                        .toJsonTree(registered.registerOptions)
                        .asJsonObject
                        .get("resolveProvider")
                        .asBoolean,
                )
                val service = server.textDocumentService
                openSource(service, editor, document, source)
                val caret = Position(4, 4)
                val context = CodeActionContext(emptyList(), listOf(CodeActionKind.SourceOrganizeImports))
                val request = CodeActionParams(document, Range(caret, caret), context)
                val pending = await(service.codeAction(request)).single().right
                assertNull(pending.edit)
                assertIncompleteReviewDoesNotEdit(service, pending)
                assertChangedReviewIsRefused(service, pending)
                val reviewed = await(service.resolveCodeAction(pending))
                val edit =
                    reviewed.edit.documentChanges
                        .single()
                        .left
                assertEquals(SOURCE_VERSION, edit.textDocument.version)
                val removal = edit.edits.single().left
                assertEquals(Range(Position(1, 0), Position(2, 0)), removal.range)
                assertEquals("", removal.newText)
                assertEquals(saved, Files.readString(path))

                val version = VersionedTextDocumentIdentifier(document.uri, SOURCE_VERSION + 1)
                val updated = source.replace(" at ", " around ")
                service.didChange(DidChangeTextDocumentParams(version, listOf(TextDocumentContentChangeEvent(updated))))
                assertEquals(version.version, editor.diagnostics.next().version)
                assertStaleOrganize(server, pending, document, updated)
            }
        }

        @Test
        fun reviewsOrganizeImportsForEditorsWithoutDeferredCodeActionResolution() {
            val project = scaffoldAuthoringProject(sandbox)
            val path = project.resolve("src/main/sarga/example/Main.sarga").toRealPath()
            val saved = Files.readString(path)
            val source =
                """
                package example
                import java.io.File
                import java.net.URI as Url
                fun label(input: Url) = input.toString()
                """.trimIndent()
            val document = TextDocumentIdentifier(path.toUri().toString())
            session { server, editor ->
                selectProject(server, editor, project)
                val service = server.textDocumentService
                openSource(service, editor, document, source)
                val caret = Position(3, 4)
                val context = CodeActionContext(emptyList(), listOf(CodeActionKind.SourceOrganizeImports))
                val request = CodeActionParams(document, Range(caret, caret), context)
                val reviewed = await(service.codeAction(request)).single().right
                val edit = reviewed.edit.documentChanges.single().left
                assertNull(reviewed.data)
                assertEquals(SOURCE_VERSION, edit.textDocument.version)
                val removal = edit.edits.single().left
                assertEquals(Range(Position(1, 0), Position(2, 0)), removal.range)
                assertEquals("", removal.newText)
                assertEquals(reviewed, await(service.resolveCodeAction(reviewed)))

                val updated = source.lineSequence().filterIndexed { index, _ -> index != 1 }.joinToString("\n")
                val next = VersionedTextDocumentIdentifier(document.uri, SOURCE_VERSION + 1)
                service.didChange(DidChangeTextDocumentParams(next, listOf(TextDocumentContentChangeEvent(updated))))
                assertEquals(next.version, editor.diagnostics.next().version)
                val newCaret = Position(2, 4)
                assertTrue(await(service.codeAction(CodeActionParams(document, Range(newCaret, newCaret), context))).isEmpty())
                assertEquals(saved, Files.readString(path))
            }
        }

        @Test
        fun honorsTheAdvertisedJavaEditorCapabilities() {
            val project = scaffoldAuthoringProject(sandbox).toRealPath()
            val path = project.resolve("src/main/sarga/example/Main.sarga")
            val java =
                """
                package example;
                import java.util.Objects;
                import java.io.File;
                record MainModel(int first, int last) {
                    int count() { return last - first + 1; }
                    int preview() { return this.count(); }
                }
                """.trimIndent()
            Files.writeString(path, java)
            Files.writeString(project.resolve("gradle.properties"), "\nsarga.dialect=java\n", StandardOpenOption.APPEND)
            Files.writeString(
                project.resolve("sarga.project.json"),
                """
                {
                  "schemaVersion":1,
                  "dialect":"java",
                  "projects":[{"projectPath":":","directory":""}],
                  "targets":[{
                    "id":":main",
                    "kind":"MODEL",
                    "providerClass":"example.MainModel",
                    "sourceRoots":[
                      {"id":"main","sargaRoot":"src/main/sarga","kotlinRoot":"src/main/kotlin","dialect":"java"}
                    ]
                  }]
                }
                """.trimIndent(),
            )
            val document = TextDocumentIdentifier(path.toUri().toString())
            session { server, editor ->
                val options = authoringCapabilities(supportsVersionedEdits = true)
                await(server.initialize(initialize(project).apply { capabilities = options }))
                server.initialized(InitializedParams())
                val snapshot = checkNotNull(await(server.openProject(OpenProject(project.toUri()))).value)
                assertEquals(SourceDialect.JAVA, snapshot.dialect)
                val target = snapshot.targets.single().ref
                val selected = checkNotNull(await(server.selectTarget(target)).value)
                assertTrue("editor.complete" in selected.capabilities.available)
                val service = server.textDocumentService
                val opened = TextDocumentItem(document.uri, "sarga-java", SOURCE_VERSION, java)
                service.didOpen(DidOpenTextDocumentParams(opened))
                val diagnostics = editor.diagnostics.next(RESPONSE_TIMEOUT_SECONDS)
                assertEquals(SOURCE_VERSION, diagnostics.version)
                assertTrue(diagnostics.diagnostics.none { it.severity == DiagnosticSeverity.Error })

                val invocation = java.lastIndexOf("count")
                val countUse = position(java, invocation + 3)
                val completions = await(service.completion(CompletionParams(document, countUse)))
                val completion = completions.right.items.single { it.label == "count" }
                val replacement = completion.textEdit.left
                assertEquals("count", replacement.newText)
                assertEquals(Range(position(java, invocation), position(java, invocation + 5)), replacement.range)
                val definition = await(service.definition(DefinitionParams(document, countUse))).left
                if ("editor.navigate" in selected.capabilities.available) {
                    val location = definition.single()
                    assertEquals(document.uri, location.uri)
                    assertEquals(position(java, java.indexOf("count")), location.range.start)
                } else {
                    assertTrue(definition.isEmpty())
                }
                val hover = await(service.hover(HoverParams(document, countUse)))
                if ("editor.describe" in selected.capabilities.available) {
                    assertTrue(checkNotNull(hover).contents.right.value.contains("count()"))
                } else {
                    assertNull(hover)
                }

                val caret = position(java, java.indexOf("preview"))
                val context = CodeActionContext(emptyList(), listOf(CodeActionKind.SourceOrganizeImports))
                val actions = await(service.codeAction(CodeActionParams(document, Range(caret, caret), context)))
                if ("editor.edits.preview.organizeImports" in selected.capabilities.available) {
                    val pending = actions.single().right
                    val workspaceEdit = pending.edit ?: await(service.resolveCodeAction(pending)).edit
                    val edit = workspaceEdit.documentChanges.single().left
                    assertEquals(document.uri, edit.textDocument.uri)
                    assertEquals(SOURCE_VERSION, edit.textDocument.version)
                    val sorted = edit.edits.single().left
                    assertEquals(Range(Position(1, 0), Position(2, "import java.io.File;".length)), sorted.range)
                    assertEquals("import java.io.File;\nimport java.util.Objects;", sorted.newText)
                } else {
                    assertTrue(actions.isEmpty())
                }
                val offset = java.indexOf("count")
                val range = SourceRange(offset, offset)
                val requested = AuthoringEditContextRequest(document.uri, SOURCE_VERSION, range, target)
                assertNotNull(await(server.authoringEditContext(requested)).value)
                val foreign = requested.copy(target = target.copy(graphFingerprint = "earlier-java-graph"))
                val stale = await(server.authoringEditContext(foreign))
                assertNull(stale.value)
                assertEquals("authoring.edit-stale", stale.diagnostics.single().code)
                assertEquals(java, Files.readString(path))
            }
        }

        @Test
        fun mapsRepeatedAndUnsavedCrossFileCallsToTheirCallerDocuments() {
            val project = scaffoldAuthoringProject(sandbox)
            val directory = project.resolve("src/main/sarga/example").toRealPath()
            val main = directory.resolve("Main.sarga")
            val other = directory.resolve("Other.sarga")
            val savedOther = "package example\nfun otherFile() = 0\n"
            Files.writeString(other, savedOther)
            val primary = "package example\nfun draw() = 1\nfun sameFile() = draw() + draw()\n"
            val unsaved = "package example\nfun otherFile() = draw()\n"
            val primaryDocument = TextDocumentIdentifier(main.toUri().toString())
            val otherDocument = TextDocumentIdentifier(other.toUri().toString())
            session { server, editor ->
                selectProject(server, editor, project)
                val service = server.textDocumentService
                openSource(service, editor, primaryDocument, primary)
                openSource(service, editor, otherDocument, unsaved)
                val subject =
                    await(service.prepareCallHierarchy(CallHierarchyPrepareParams(primaryDocument, Position(1, 5))))
                val incoming =
                    await(service.callHierarchyIncomingCalls(CallHierarchyIncomingCallsParams(subject.single())))
                val byName = incoming.associateBy { it.from.name }
                val same = checkNotNull(byName["sameFile"])
                val distinct = checkNotNull(byName["otherFile"])
                assertEquals(primaryDocument.uri, same.from.uri)
                assertEquals(otherDocument.uri, distinct.from.uri)
                val first = primary.indexOf("draw()", primary.indexOf("sameFile"))
                val second = primary.lastIndexOf("draw()")
                val expected = listOf(callRange(primary, first), callRange(primary, second))
                assertEquals(expected, same.fromRanges)
                val otherRange = callRange(unsaved, unsaved.indexOf("draw()"))
                assertEquals(listOf(otherRange), distinct.fromRanges)
                val outgoing =
                    await(service.callHierarchyOutgoingCalls(CallHierarchyOutgoingCallsParams(distinct.from)))
                assertEquals(primaryDocument.uri, outgoing.single().to.uri)
                assertEquals("draw", outgoing.single().to.name)
                assertEquals(listOf(otherRange), outgoing.single().fromRanges)
                assertEquals(savedOther, Files.readString(other))
            }
        }

        private fun callRange(
            source: String,
            offset: Int,
        ) = Range(position(source, offset), position(source, offset + "draw()".length))

        private fun openSource(
            service: TextDocumentService,
            editor: Editor,
            document: TextDocumentIdentifier,
            source: String,
        ) {
            val item = TextDocumentItem(document.uri, "sarga-kotlin", SOURCE_VERSION, source)
            service.didOpen(DidOpenTextDocumentParams(item))
            assertEquals(SOURCE_VERSION, editor.diagnostics.next(RESPONSE_TIMEOUT_SECONDS).version)
        }

        private fun assertIncompleteReviewDoesNotEdit(
            service: TextDocumentService,
            pending: CodeAction,
        ) {
            val review = Gson().toJsonTree(pending.data).asJsonObject
            val foreign =
                CodeAction("Import an external symbol").apply {
                    kind = CodeActionKind.QuickFix
                    data = review
                }
            val passedThrough = await(service.resolveCodeAction(foreign))
            assertEquals(foreign.kind, passedThrough.kind)
            assertEquals(review, Gson().toJsonTree(passedThrough.data))
            assertNull(passedThrough.edit)
            for (field in listOf("uri", "previewRevision")) {
                val missing = review.deepCopy().apply { remove(field) }
                val blank = review.deepCopy().apply { addProperty(field, " ") }
                for (incomplete in listOf(missing, blank)) {
                    assertUnresolvedReview(service, pending, incomplete)
                }
            }
            assertUnresolvedReview(service, pending, listOf("externalCodeAction", SOURCE_VERSION))
            val invalidUri = review.deepCopy().apply { addProperty("uri", "file:%") }
            assertUnresolvedReview(service, pending, invalidUri)
        }

        private fun assertUnresolvedReview(
            service: TextDocumentService,
            pending: CodeAction,
            review: Any,
        ) {
            val request =
                CodeAction(pending.title).apply {
                    kind = pending.kind
                    data = review
                }
            val returned = await(service.resolveCodeAction(request))
            assertEquals(request.kind, returned.kind)
            assertEquals(Gson().toJsonTree(review), Gson().toJsonTree(returned.data))
            assertNull(returned.edit)
        }

        private fun assertChangedReviewIsRefused(
            service: TextDocumentService,
            pending: CodeAction,
        ) {
            val review = Gson().toJsonTree(pending.data).asJsonObject
            val previousGraph =
                review.deepCopy().apply {
                    getAsJsonObject("target").addProperty("graphFingerprint", "previous-authoring-graph")
                }
            val previousPreview =
                review.deepCopy().apply {
                    addProperty("previewRevision", "previous-review-revision")
                }
            for (stale in listOf(previousGraph, previousPreview)) {
                val request =
                    CodeAction(pending.title).apply {
                        kind = pending.kind
                        data = stale
                    }
                val rejected =
                    assertThrows(ExecutionException::class.java) {
                        await(service.resolveCodeAction(request))
                    }
                val error = assertInstanceOf(ResponseErrorException::class.java, rejected.cause)
                assertEquals(ResponseErrorCode.ContentModified.value, error.responseError.code)
                assertNull(request.edit)
            }
        }

        private fun assertStaleOrganize(
            server: TestServer,
            pending: CodeAction,
            document: TextDocumentIdentifier,
            updated: String,
        ) {
            val failure =
                assertThrows(ExecutionException::class.java) {
                    await(server.textDocumentService.resolveCodeAction(pending))
                }
            val response = assertInstanceOf(ResponseErrorException::class.java, failure.cause)
            assertEquals(ResponseErrorCode.ContentModified.value, response.responseError.code)

            val data = Gson().toJsonTree(pending.data).asJsonObject
            val previous = data.get("previewRevision").asString
            val request =
                AuthoringEditRequest(
                    document.uri,
                    SOURCE_VERSION + 1,
                    "organizeImports",
                    SourceRange(0, updated.length),
                    EditorActionSelection(reviewedPreviewRevision = previous),
                )
            val stale = await(server.authoringEditPreview(request))
            assertNull(stale.value)
            assertEquals("STALE_DOCUMENT", stale.diagnostics.single().code)
        }
    }

    private fun selectProject(
        server: TestServer,
        editor: Editor,
        project: Path,
        editorCapabilities: ClientCapabilities = authoringCapabilities(supportsVersionedEdits = true),
    ): TargetRef {
        val params = initialize(sandbox, project).apply { capabilities = editorCapabilities }
        await(server.initialize(params))
        server.initialized(InitializedParams())
        val actual = project.toRealPath().toUri()
        val discovered = generateSequence { editor.changes.next() }.first { it.root == actual }
        val workspace = checkNotNull(discovered.project).workspace
        val grant = ActionGrant(workspace, "gradle.import", true, "", "reviewed authoring project")
        val response = await(server.refresh(WorkflowRequest(grant)))
        val imported = checkNotNull(response.value) { response.diagnostics.joinToString { it.message } }
        val target = imported.targets.single { it.ref.target == "main" }.ref
        val selection = await(server.selectTarget(target))
        val active = checkNotNull(selection.value) { selection.diagnostics.joinToString { it.message } }
        assertTrue("editor.complete" in active.capabilities.available)
        return target
    }

    private fun registeredAuthoringFeatures(
        editor: Editor,
        advertised: Set<String> = AUTHORING_FEATURES,
    ): Set<String> {
        val watched =
            editor.registrations
                .next()
                .registrations
                .single()
        assertEquals("workspace/didChangeWatchedFiles", watched.method)
        val features =
            editor.registrations
                .next()
                .registrations
                .map { it.method }
                .toSet()
        assertEquals(advertised.map { "textDocument/$it" }.toSet(), features)
        return features
    }

    private fun assertUnsavedAuthoring(
        service: TextDocumentService,
        editor: Editor,
        document: TextDocumentIdentifier,
        source: String,
        use: Position,
    ): CompletionItem {
        sendUnsupportedDocumentNotifications(service, document)
        service.didOpen(
            DidOpenTextDocumentParams(TextDocumentItem(document.uri, "sarga-kotlin", SOURCE_VERSION, source)),
        )
        val diagnostic = editor.diagnostics.next(RESPONSE_TIMEOUT_SECONDS)
        assertEquals(document.uri, diagnostic.uri)
        assertEquals(SOURCE_VERSION, diagnostic.version)
        assertFalse(diagnostic.diagnostics.any { it.severity == DiagnosticSeverity.Error })

        val completions = await(service.completion(CompletionParams(document, use)))
        val completed = completions.right.items.single { it.label == "shadeValue" }
        val local = CompletionItem("editor suggestion")
        assertEquals(local, await(service.resolveCompletionItem(local)))
        val resolved = await(service.resolveCompletionItem(completed))
        assertEquals(completed.label, resolved.label)
        assertEquals("shadeValue", resolved.textEdit.left.newText)
        assertUnavailableCompletionIsPreserved(service, completed)
        val declaration = await(service.definition(DefinitionParams(document, use))).left.single()
        assertEquals(document.uri, declaration.uri)
        assertEquals(position(source, source.indexOf("shadeValue")), declaration.range.start)
        assertTrue(await(service.documentSymbol(DocumentSymbolParams(document))).any { it.right?.name == "shadeValue" })
        assertTrue(await(service.semanticTokensFull(SemanticTokensParams(document))).data.isNotEmpty())
        val hover = checkNotNull(await(service.hover(HoverParams(document, use))))
        assertTrue(
            hover.contents.right.value
                .contains("shadeValue"),
        )
        assertRename(service, document, use)
        return completed
    }

    private fun assertRevisionChange(
        service: TextDocumentService,
        editor: Editor,
        document: TextDocumentIdentifier,
        source: String,
        completed: CompletionItem,
    ) {
        val nextVersion = SOURCE_VERSION + 1
        val invalid = source + "val previewExposure: Int = \"bright\"\n"
        service.didChange(
            DidChangeTextDocumentParams(
                VersionedTextDocumentIdentifier(document.uri, nextVersion),
                listOf(TextDocumentContentChangeEvent(invalid)),
            ),
        )
        val diagnostic = editor.diagnostics.next()
        assertEquals(document.uri, diagnostic.uri)
        assertEquals(nextVersion, diagnostic.version)
        val line = position(invalid, invalid.indexOf("previewExposure")).line
        assertTrue(
            diagnostic.diagnostics.any { it.severity == DiagnosticSeverity.Error && it.range.start.line == line },
        )
        assertContentModified(service, completed)
        val restored = nextVersion + 1
        service.didChange(
            DidChangeTextDocumentParams(
                VersionedTextDocumentIdentifier(document.uri, restored),
                listOf(TextDocumentContentChangeEvent(source)),
            ),
        )
        val saved = editor.diagnostics.next()
        assertEquals(restored, saved.version)
        assertFalse(saved.diagnostics.any { it.severity == DiagnosticSeverity.Error })
        service.didClose(DidCloseTextDocumentParams(document))
        val lookup = await(service.completion(CompletionParams(document, Position(0, 0))))
        assertTrue(lookup.left.isEmpty())
        assertTrue(
            editor.diagnostics
                .next()
                .diagnostics
                .isEmpty(),
        )
    }

    private fun assertGraphInvalidation(
        server: TestServer,
        editor: Editor,
        project: Path,
        target: TargetRef,
        features: Set<String>,
    ) {
        val script = project.resolve("build.gradle.kts")
        Files.writeString(script, "\n// Reviewed build settings changed.\n", StandardOpenOption.APPEND)
        val event = FileEvent(script.toUri().toString(), FileChangeType.Changed)
        server.workspaceService.didChangeWatchedFiles(DidChangeWatchedFilesParams(listOf(event)))
        val unregistered =
            editor.unregistrations
                .next()
                .unregisterations
                .map { it.method }
                .toSet()
        assertEquals(features, unregistered)
        val invalidated = await(server.buildActions(target))
        assertEquals("workspace.graph-changed", invalidated.diagnostics.single().code)
        assertNull(invalidated.value)

        val grant = ActionGrant(target.workspace, "gradle.import", true, "", "Reimport the changed build")
        val response = await(server.refresh(WorkflowRequest(grant)))
        val imported = checkNotNull(response.value) { response.diagnostics.joinToString { it.message } }
        val refreshed = imported.targets.single { it.ref.target == target.target }.ref
        assertEquals(target.workspace.revision + 1, refreshed.workspace.revision)
        assertEquals("workspace.revision", await(server.buildActions(target)).diagnostics.single().code)
        assertEquals(refreshed, await(server.selectTarget(refreshed)).value?.ref)
        val restored =
            editor.registrations
                .next()
                .registrations
                .map { it.method }
                .toSet()
        assertEquals(features, restored)
    }

    private fun assertRename(
        service: TextDocumentService,
        document: TextDocumentIdentifier,
        use: Position,
    ) {
        val preview = checkNotNull(await(service.rename(RenameParams(document, use, "keyLightShade"))))
        val changes = preview.documentChanges.map { it.left }
        assertTrue(changes.isNotEmpty())
        for (change in changes) {
            assertEquals(document.uri, change.textDocument.uri)
            assertEquals(SOURCE_VERSION, change.textDocument.version)
            assertTrue(change.edits.all { it.left.newText == "keyLightShade" })
        }
    }
}

internal fun authoringCapabilities(supportsVersionedEdits: Boolean): ClientCapabilities {
    val textDocument =
        AUTHORING_FEATURES.associateWith { feature ->
            if (feature == "completion") {
                mapOf("dynamicRegistration" to true, "completionItem" to mapOf("snippetSupport" to true))
            } else {
                mapOf("dynamicRegistration" to true)
            }
        }
    val workspace =
        mapOf(
            "didChangeWatchedFiles" to mapOf("dynamicRegistration" to true),
            "workspaceEdit" to mapOf("documentChanges" to supportsVersionedEdits),
        )
    val capabilities = mapOf("workspace" to workspace, "textDocument" to textDocument)
    val json = Gson()
    return json.fromJson(json.toJsonTree(capabilities), ClientCapabilities::class.java)
}

private fun assertUnavailableCompletionIsPreserved(
    service: TextDocumentService,
    completion: CompletionItem,
) {
    val cached = Gson().toJsonTree(completion.data).asJsonObject
    cached.addProperty("id", "removed-camera-shading-suggestion")
    val item = CompletionItem("Previously offered camera shading").apply { data = cached }
    val unchanged = await(service.resolveCompletionItem(item))
    assertEquals(item, unchanged)
    assertNull(unchanged.textEdit)
    val foreignIdentity = CompletionItem("Completion from another extension").apply { data = listOf("completion") }
    val foreign = await(service.resolveCompletionItem(foreignIdentity))
    assertEquals(foreignIdentity.label, foreign.label)
    assertNull(foreign.textEdit)
}

private fun assertContentModified(
    service: TextDocumentService,
    completion: CompletionItem,
) {
    val failure = assertThrows(ExecutionException::class.java) { await(service.resolveCompletionItem(completion)) }
    val error = assertInstanceOf(ResponseErrorException::class.java, failure.cause)
    assertEquals(ResponseErrorCode.ContentModified.value, error.responseError.code)
}

private fun sendUnsupportedDocumentNotifications(
    service: TextDocumentService,
    valid: TextDocumentIdentifier,
) {
    val resources = listOf("untitled:NewSargaScene.sarga", "file:%", valid.uri.removeSuffix(".sarga") + ".md")
    for (resource in resources) {
        val ignored = TextDocumentIdentifier(resource)
        service.didOpen(DidOpenTextDocumentParams(TextDocumentItem(resource, "sarga-kotlin", SOURCE_VERSION, "draft")))
        service.didChange(
            DidChangeTextDocumentParams(
                VersionedTextDocumentIdentifier(resource, SOURCE_VERSION + 1),
                listOf(TextDocumentContentChangeEvent("unused")),
            ),
        )
        service.didSave(DidSaveTextDocumentParams(ignored))
        service.didClose(DidCloseTextDocumentParams(ignored))
    }
    service.didOpen(DidOpenTextDocumentParams(TextDocumentItem(valid.uri, "sarga-kotlin", -1, "unversioned draft")))
}

private fun assertReferences(
    service: TextDocumentService,
    document: TextDocumentIdentifier,
    source: String,
    use: Position,
) {
    val expectedUse = position(source, source.lastIndexOf("shadeValue"))
    val expectedDefinition = position(source, source.indexOf("shadeValue"))
    val usages = await(service.references(ReferenceParams(document, use, ReferenceContext(false))))
    assertEquals(document.uri, usages.single().uri)
    assertEquals(expectedUse, usages.single().range.start)
    val references = await(service.references(ReferenceParams(document, use, ReferenceContext(true))))
    assertTrue(references.all { it.uri == document.uri })
    assertEquals(setOf(expectedUse, expectedDefinition), references.map { it.range.start }.toSet())
    val highlights = await(service.documentHighlight(DocumentHighlightParams(document, use)))
    assertEquals(expectedUse, highlights.single().range.start)
}

private fun assertTypedNavigation(
    service: TextDocumentService,
    document: TextDocumentIdentifier,
    source: String,
    use: Position,
) {
    val declaration = await(service.declaration(DeclarationParams(document, use))).left.single()
    assertEquals(document.uri, declaration.uri)
    assertEquals(position(source, source.indexOf("shadeValue")), declaration.range.start)

    val baseType = position(source, source.indexOf("LensCalibration") + 1)
    val concrete = position(source, source.indexOf("StudioLens"))
    val matches = await(service.implementation(ImplementationParams(document, baseType))).left
    assertTrue(matches.any { it.uri == document.uri && it.range.start == concrete })
    val returnedType = position(source, source.lastIndexOf("LensCalibration") + 1)
    val definition = await(service.typeDefinition(TypeDefinitionParams(document, returnedType))).left.single()
    assertEquals(position(source, source.indexOf("LensCalibration")), definition.range.start)

    val call = position(source, source.lastIndexOf("focalPower(") + 1)
    val signature = checkNotNull(await(service.signatureHelp(SignatureHelpParams(document, call))))
    assertTrue(signature.signatures.any { it.label.contains("focalPower") && it.label.contains("Int") })

    val outside = position(source, source.length)
    assertNull(await(service.hover(HoverParams(document, outside))))
    assertNull(await(service.signatureHelp(SignatureHelpParams(document, outside))))
    val extensionName = "calibratedPower"
    val extension = position(source, source.lastIndexOf(extensionName) + 1)
    val description = checkNotNull(await(service.hover(HoverParams(document, extension))))
    assertTrue(
        description.contents.right.value
            .contains(extensionName),
        description.contents.right.value,
    )

    val hint =
        await(service.inlayHint(InlayHintParams(document, Range(Position(0, 0), position(source, source.length)))))
    assertTrue(hint.any { it.label.left.contains("Int") })
    val anchor = hint.first { it.label.left.contains("Int") }.position
    val emptyWindow = Range(anchor, anchor)
    assertTrue(await(service.inlayHint(InlayHintParams(document, emptyWindow))).isEmpty())
    val lineStart = Position(anchor.line, 0)
    val windowEnd = Position(anchor.line + 1, 0)
    val retained = await(service.inlayHint(InlayHintParams(document, Range(lineStart, windowEnd))))
    assertEquals(hint.filter { it.position.line == anchor.line }, retained)
}

private fun assertInvalidPositionIsRejected(
    service: TextDocumentService,
    document: TextDocumentIdentifier,
    source: String,
) {
    val last = position(source, source.length)
    val invalid = Position(last.line + 1, 0)
    val unseen = await(service.completion(CompletionParams(document, invalid)))
    assertTrue(unseen.left.isEmpty())
    assertTrue(await(service.definition(DefinitionParams(document, invalid))).left.isEmpty())
    assertTrue(await(service.references(ReferenceParams(document, invalid, ReferenceContext(true)))).isEmpty())
    assertTrue(await(service.documentHighlight(DocumentHighlightParams(document, invalid))).isEmpty())
    assertNull(await(service.hover(HoverParams(document, invalid))))
    assertNull(await(service.signatureHelp(SignatureHelpParams(document, invalid))))
    assertNull(await(service.rename(RenameParams(document, invalid, "keyLightShade"))))
    val beyondSource = Range(last, invalid)
    val options = FormattingOptions(INDENT_SIZE, true)
    assertTrue(await(service.rangeFormatting(DocumentRangeFormattingParams(document, options, beyondSource))).isEmpty())
    val caret = Range(last, last)
    assertTrue(await(service.rangeFormatting(DocumentRangeFormattingParams(document, options, caret))).isEmpty())
    assertTrue(await(service.inlayHint(InlayHintParams(document, beyondSource))).isEmpty())
    val context = CodeActionContext(emptyList())
    assertTrue(await(service.codeAction(CodeActionParams(document, beyondSource, context))).isEmpty())
    assertTrue(await(service.codeAction(CodeActionParams(document, Range(last, last), context))).isEmpty())
}

private fun assertFormatAndFold(
    service: TextDocumentService,
    editor: Editor,
    document: TextDocumentIdentifier,
    source: String,
) {
    val trailingSpaces = source.indexOf("   \n}")
    val trailingStart = position(source, trailingSpaces)
    val trailingEnd = position(source, source.indexOf('\n', trailingSpaces))
    val options = FormattingOptions(INDENT_SIZE, true)
    val format = await(service.formatting(DocumentFormattingParams(document, options)))
    val selected = Range(trailingStart, trailingEnd)
    val lineOfFunction = position(source, source.indexOf("fun frameShade")).line
    val closingBrace = position(source, source.indexOf('}', trailingSpaces)).line
    val editorRange = Range(Position(trailingStart.line, 0), Position(closingBrace, 0))
    val rangeFormat = await(service.rangeFormatting(DocumentRangeFormattingParams(document, options, editorRange)))
    assertTrue(format.any { it.range == selected && it.newText.isEmpty() })
    assertEquals(selected, rangeFormat.single().range)
    assertEquals("", rangeFormat.single().newText)
    assertTrue(format.any { it.range.start.line < lineOfFunction && it.newText.isEmpty() })
    val point = Range(trailingStart, trailingStart)
    assertTrue(await(service.rangeFormatting(DocumentRangeFormattingParams(document, options, point))).isEmpty())
    val folds = await(service.foldingRange(FoldingRangeRequestParams(document)))
    assertTrue(folds.any { it.startLine == lineOfFunction && it.endLine == closingBrace })
    service.didSave(DidSaveTextDocumentParams(document))
    assertEquals(SOURCE_VERSION, editor.diagnostics.next().version)
}

private fun position(
    source: String,
    offset: Int,
): Position {
    val before = source.substring(0, offset)
    return Position(before.count { it == '\n' }, before.substringAfterLast('\n').length)
}

private fun <T> await(reply: CompletableFuture<T>): T = reply.get(RESPONSE_TIMEOUT_SECONDS, TimeUnit.SECONDS)

private const val AUTHORING_TIMEOUT_SECONDS = 180L
private const val RESPONSE_TIMEOUT_SECONDS = 45L

private const val SOURCE_VERSION = 7
private const val INDENT_SIZE = 4

private const val BAND_AUTHORING_SOURCE =
    "\nfun shadeValue() = 1   \nfun frameShade(): Int {\n    return shadeValue()   \n}\n" +
        "interface LensCalibration { fun focalPower(value: Int): Int }\n" +
        "class StudioLens : LensCalibration { override fun focalPower(value: Int) = value }\n" +
        "fun recordingLens(): LensCalibration {\n    val calibrated = StudioLens()\n" +
        "    val reading = calibrated.focalPower(4)\n" +
        "    check(reading > 0)\n    return calibrated\n}\n" +
        "fun LensCalibration.calibratedPower(setting: Int) = focalPower(setting)\n" +
        "fun verifyCalibration() = recordingLens().calibratedPower(1)\n"

private val AUTHORING_FEATURES =
    setOf(
        "completion",
        "semanticTokens",
        "definition",
        "hover",
        "rename",
        "codeAction",
        "documentSymbol",
        "rangeFormatting",
        "signatureHelp",
        "declaration",
        "typeDefinition",
        "implementation",
        "references",
        "documentHighlight",
        "foldingRange",
        "inlayHint",
        "formatting",
    )

internal fun scaffoldAuthoringProject(sandbox: Path): Path {
    val project = sandbox.resolve("preview-studio")
    val sdk = checkNotNull(System.getenv("SARGA_SDK_EXECUTABLE"))
    val log = sandbox.resolve("init.log")
    val init =
        ProcessBuilder(sdk, "init", project.toString())
            .directory(sandbox.toFile())
            .redirectErrorStream(true)
            .redirectOutput(log.toFile())
            .start()
    try {
        assertTrue(init.waitFor(AUTHORING_TIMEOUT_SECONDS, TimeUnit.SECONDS))
        assertEquals(0, init.exitValue(), Files.readString(log))
    } finally {
        if (init.isAlive) init.destroyForcibly()
    }
    val model = project.resolve("src/main/sarga/example/Main.sarga")
    val typed =
        Files.readString(model).replace(
            "aurora.dreamiverse.sarga.creative.foundation.",
            "aurora.dreamiverse.sarga.libraries.foundation.",
        )
    Files.writeString(model, typed)
    return project
}
