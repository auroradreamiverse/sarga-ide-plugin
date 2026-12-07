package aurora.dreamiverse.sarga.ide.adapter.languageserver

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.AnalysisResult
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.AuthoringClientApi
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.EditPlan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Page
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceEdit
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceMatch
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceSpan
import com.google.gson.Gson
import org.eclipse.lsp4j.CallHierarchyIncomingCallsParams
import org.eclipse.lsp4j.CallHierarchyItem
import org.eclipse.lsp4j.CallHierarchyOutgoingCallsParams
import org.eclipse.lsp4j.CallHierarchyPrepareParams
import org.eclipse.lsp4j.CodeActionContext
import org.eclipse.lsp4j.CodeActionKind
import org.eclipse.lsp4j.CodeActionParams
import org.eclipse.lsp4j.CompletionParams
import org.eclipse.lsp4j.DidChangeTextDocumentParams
import org.eclipse.lsp4j.DidCloseTextDocumentParams
import org.eclipse.lsp4j.DidOpenTextDocumentParams
import org.eclipse.lsp4j.DocumentFormattingParams
import org.eclipse.lsp4j.DocumentHighlightParams
import org.eclipse.lsp4j.DocumentRangeFormattingParams
import org.eclipse.lsp4j.DocumentSymbolParams
import org.eclipse.lsp4j.FoldingRangeRequestParams
import org.eclipse.lsp4j.FormattingOptions
import org.eclipse.lsp4j.HoverParams
import org.eclipse.lsp4j.InlayHintParams
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range
import org.eclipse.lsp4j.RenameParams
import org.eclipse.lsp4j.SignatureHelpParams
import org.eclipse.lsp4j.SymbolKind
import org.eclipse.lsp4j.TextDocumentContentChangeEvent
import org.eclipse.lsp4j.TextDocumentIdentifier
import org.eclipse.lsp4j.TextDocumentItem
import org.eclipse.lsp4j.VersionedTextDocumentIdentifier
import org.eclipse.lsp4j.WorkspaceSymbolParams
import org.eclipse.lsp4j.jsonrpc.ResponseErrorException
import org.eclipse.lsp4j.jsonrpc.messages.ResponseErrorCode
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Range as SourceRange

@EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
@EnabledIfEnvironmentVariable(named = "SARGA_HOME", matches = ".+")
@Timeout(AUTHORING_EVIDENCE_TIMEOUT_SECONDS)
class InvalidSdkEvidenceLanguageServerIntegrationTest {
    @TempDir
    lateinit var sandbox: Path

    @Test
    fun filtersStaleAnnotationsAndDeclinesTheEntireUnreviewableEdit() {
        val project = scaffoldAuthoringProject(sandbox).toRealPath()
        val path = project.resolve("src/main/sarga/example/Main.sarga")
        val saved = Files.readString(path)
        val source = saved + "\nfun ratedExposure(): Int {\n    val power = 2\n    return power\n}\n"
        val document = TextDocumentIdentifier(path.toUri().toString())
        SargaClientComposition().use { clients ->
            SargaWorkspaceService(clients.project) {}.use { workspaces ->
                selectProject(project, clients, workspaces)
                val editor = Editor()
                val authoring = StaleSdkEvidence(clients.authoring)
                SargaTextDocumentService(authoring, workspaces, Runnable::run) { editor }.use { service ->
                    service.versionedEdits = true
                    service.didOpen(
                        DidOpenTextDocumentParams(TextDocumentItem(document.uri, "sarga-kotlin", 1, source)),
                    )
                    assertTrue(
                        editor.diagnostics
                            .next()
                            .diagnostics
                            .isEmpty(),
                    )
                    assertReviewedAnnotations(service, document, source)
                    assertRejectedEdits(service, document, source)
                }
            }
        }
        assertTrue(Files.readString(path) == saved)
    }

    @Test
    fun withholdsGeneratedMemberActionsWhenTheirSdkEditsAreMissingOrStale() {
        val source = "package example\ninterface ShotTitle { fun title(): String }\nclass PreviewShot : ShotTitle {}\n"
        withReviewedEdits(source) { service, document, boundary ->
            val name = "PreviewShot"
            val line = source.lineSequence().single { it.startsWith("class") }
            val start = line.indexOf(name)
            val selected = Range(Position(2, start), Position(2, start + name.length))
            val context = CodeActionContext(emptyList(), listOf(CodeActionKind.RefactorRewrite))
            val request = CodeActionParams(document, selected, context)
            val valid =
                service
                    .codeAction(request)
                    .join()
                    .single()
                    .right
            assertEquals("Generate title", valid.title)
            assertTrue(
                valid.edit.documentChanges
                    .single()
                    .left.edits
                    .any { "override fun title" in it.left.newText },
            )

            val nameOffset = source.indexOf(name)
            val selectedName = SourceRange(nameOffset, nameOffset + name.length)
            val selection = AuthoringEditContextRequest(document.uri, 1, selectedName)
            val edits = SargaAuthoringRequests(service)
            val available = checkNotNull(edits.context(selection).join().value)
            assertTrue(available.candidates.any { it.label == "title" })
            val changedSpans: List<(SourceSpan) -> SourceSpan> =
                listOf(
                    { it.copy(uri = it.uri.resolve("OtherShot.sarga")) },
                    { it.copy(revision = 0) },
                    { it.copy(range = SourceRange(it.range.start, source.length + 1)) },
                )
            for (change in changedSpans) {
                boundary.alterContext = { analysis ->
                    analysis.copy(editCandidates = analysis.editCandidates.map { it.copy(source = change(it.source)) })
                }
                assertTrue(checkNotNull(edits.context(selection).join().value).candidates.isEmpty())
                assertTrue(service.codeAction(request).join().isEmpty())
            }
            boundary.alterContext = null

            val alterations: List<(SourceQuery, EditPlan) -> Result<EditPlan>> =
                listOf(
                    { _, _ -> workspaceFailure("sdk.connection", "The compiler edit provider disconnected.") },
                    { _, edit -> Result.success(edit.copy(changes = emptyList())) },
                    { query, edit ->
                        val expired =
                            edit.changes.map { change ->
                                change.copy(span = change.span.copy(revision = query.source.version - 1))
                            }
                        Result.success(edit.copy(changes = expired))
                    },
                )
            for (alter in alterations) {
                boundary.alter = { query, plan ->
                    assertEquals("generateMembers", query.action)
                    assertTrue(plan.changes.isNotEmpty())
                    alter(query, plan)
                }
                assertTrue(service.codeAction(request).join().isEmpty())
            }
            boundary.alter = null
            val recovered =
                service
                    .codeAction(request)
                    .join()
                    .single()
                    .right
            assertEquals(valid, recovered)
        }
    }

    @Test
    fun withholdsOrganizeImportsUntilItsSdkReviewCanBeConfirmed() {
        val source = "package example\nimport java.io.File\nimport java.net.URI\nfun shot(uri: URI) = uri.toString()\n"
        withReviewedEdits(source) { service, document, boundary ->
            val caret = Position(3, 5)
            val context = CodeActionContext(emptyList(), listOf(CodeActionKind.SourceOrganizeImports))
            val request = CodeActionParams(document, Range(caret, caret), context)
            service.authoringEdits.resolvesOrganizeImports = true
            val deferred =
                service
                    .codeAction(request)
                    .join()
                    .single()
                    .right
            assertNull(deferred.edit)
            assertEquals(CodeActionKind.SourceOrganizeImports, deferred.kind)

            for (revision in listOf(null, " ")) {
                boundary.alter = { _, plan -> Result.success(plan.copy(previewRevision = revision)) }
                assertTrue(service.codeAction(request).join().isEmpty())
            }
            boundary.alter = { _, plan -> Result.success(plan.copy(changes = emptyList())) }
            assertTrue(service.codeAction(request).join().isEmpty())

            service.authoringEdits.resolvesOrganizeImports = false
            var refusedReview = false
            boundary.alter = { query, plan ->
                if (query.actionSelection?.reviewedPreviewRevision == null) {
                    Result.success(plan)
                } else {
                    refusedReview = true
                    workspaceFailure("sdk.connection", "The SDK stopped before confirming the import review.")
                }
            }
            assertTrue(service.codeAction(request).join().isEmpty())
            assertTrue(refusedReview)
            boundary.alter = null
            val recovered =
                service
                    .codeAction(request)
                    .join()
                    .single()
                    .right
            val edit =
                recovered.edit.documentChanges
                    .single()
                    .left
            assertEquals(1, edit.textDocument.version)
            assertEquals(
                Range(Position(1, 0), Position(2, 0)),
                edit.edits
                    .single()
                    .left.range,
            )
        }
    }

    @Test
    fun keepsEditorRequestsSafeWhenTheAuthoringConnectionDropsAndRecovers() {
        val project = scaffoldAuthoringProject(sandbox).toRealPath()
        val path = project.resolve("src/main/sarga/example/Main.sarga")
        val saved = Files.readString(path)
        val text = "package example\nfun shotExposure(scale: Int) = scale\nfun reviewShot() = shotExposure(2)\n"
        val id = TextDocumentIdentifier(path.toUri().toString())
        val call = Position(2, 20)
        val selection = Range(Position(0, 0), Position(3, 0))
        val unavailable = workspaceFailure("sdk.connection", "The authoring SDK connection was interrupted.")
        SargaClientComposition().use { clients ->
            SargaWorkspaceService(clients.project) {}.use { workspaces ->
                selectProject(project, clients, workspaces)
                val editor = Editor()
                val client = clients.authoring
                var interrupted = true
                // Close only the request boundary. The installed SDK serves the same source after reconnect.
                val reconnecting =
                    object : AuthoringClientApi by client {
                        override fun update(source: SourceSnapshot) =
                            if (interrupted) unavailable else client.update(source)

                        override fun editContext(query: SourceQuery) =
                            if (interrupted) unavailable else client.editContext(query)

                        override fun edit(query: SourceQuery) = if (interrupted) unavailable else client.edit(query)

                        override fun complete(
                            source: SourceSnapshot,
                            offset: Int,
                        ) = if (interrupted) unavailable else client.complete(source, offset)

                        override fun navigate(query: SourceQuery) =
                            if (interrupted) unavailable else client.navigate(query)
                    }
                SargaTextDocumentService(reconnecting, workspaces, Runnable::run) { editor }.use { service ->
                    service.versionedEdits = true
                    service.didOpen(DidOpenTextDocumentParams(TextDocumentItem(id.uri, "sarga-kotlin", 1, text)))
                    val notice =
                        editor.diagnostics
                            .remove()
                            .diagnostics
                            .single()
                    assertEquals("sdk.connection", notice.code.left)
                    val completion = service.completion(CompletionParams(id, call)).join().right
                    assertTrue(completion.isIncomplete)
                    assertTrue(completion.items.isEmpty())
                    assertNull(service.hover(HoverParams(id, call)).join())
                    assertNull(service.signatureHelp(SignatureHelpParams(id, call)).join())
                    assertTrue(service.documentSymbol(DocumentSymbolParams(id)).join().isEmpty())
                    assertTrue(service.foldingRange(FoldingRangeRequestParams(id)).join().isEmpty())
                    assertTrue(service.inlayHint(InlayHintParams(id, selection)).join().isEmpty())
                    val formatting = FormattingOptions(INDENT_SIZE, true)
                    assertTrue(service.formatting(DocumentFormattingParams(id, formatting)).join().isEmpty())
                    assertTrue(
                        service
                            .rangeFormatting(
                                DocumentRangeFormattingParams(id, formatting, selection),
                            ).join()
                            .isEmpty(),
                    )
                    assertNull(service.rename(RenameParams(id, call, "keyLightExposure")).join())
                    assertTrue(
                        service
                            .codeAction(
                                CodeActionParams(id, selection, CodeActionContext(emptyList())),
                            ).join()
                            .isEmpty(),
                    )
                    val edit =
                        SargaAuthoringRequests(service)
                            .context(
                                AuthoringEditContextRequest(id.uri, 1, SourceRange(0, text.length)),
                            ).join()
                    assertNull(edit.value)
                    assertEquals(unavailable.diagnostics, edit.diagnostics)

                    interrupted = false
                    val next = VersionedTextDocumentIdentifier(id.uri, 2)
                    service.didChange(DidChangeTextDocumentParams(next, listOf(TextDocumentContentChangeEvent(text))))
                    val recovered = editor.diagnostics.remove()
                    assertEquals(2, recovered.version)
                    assertTrue(recovered.diagnostics.isEmpty())
                    val symbols = service.documentSymbol(DocumentSymbolParams(id)).join()
                    assertTrue(symbols.any { it.right?.name == "reviewShot" })
                    assertTrue(
                        service
                            .hover(
                                HoverParams(id, call),
                            ).join()
                            ?.contents
                            ?.right
                            ?.value
                            .orEmpty()
                            .contains("shotExposure"),
                    )
                    assertEquals(saved, Files.readString(path))
                }
            }
        }
    }

    @Test
    fun discardsTheActualSdkCompletionWhenAnEditArrivesBeforeDelivery() {
        val project = scaffoldAuthoringProject(sandbox).toRealPath()
        val path = project.resolve("src/main/sarga/example/Main.sarga")
        val source = Files.readString(path) + "\nfun sceneExposure() = 2\nfun reviewExposure() = sceneExposure()\n"
        val item = TextDocumentItem(path.toUri().toString(), "sarga-kotlin", 1, source)
        SargaClientComposition().use { clients ->
            SargaWorkspaceService(clients.project) {}.use { workspaces ->
                selectProject(project, clients, workspaces)
                val editor = Editor()
                val delivery = HeldCompletion(clients.authoring)
                Executors.newVirtualThreadPerTaskExecutor().use { executor ->
                    SargaTextDocumentService(delivery, workspaces, executor) { editor }.use { service ->
                        assertCompletionRace(item, service, editor, delivery)
                    }
                }
            }
        }
    }

    @Test
    fun rejectsNavigationPagesThatChangeRevisionOrRepeatAContinuation() =
        withNavigation { service, navigation, call, _ ->
            navigation.change = { query, page ->
                if (query.action == "callHierarchy") {
                    if (query.cursor == null) {
                        page.copy(next = "second-call-page")
                    } else {
                        page.copy(revision = "later-call-revision")
                    }
                } else {
                    page
                }
            }
            assertContentModified(service.callHierarchyIncomingCalls(CallHierarchyIncomingCallsParams(call)))

            navigation.change = { query, page ->
                if (query.action == "workspaceSymbols") page.copy(next = "repeated-symbol-page") else page
            }
            assertContentModified(service.workspaceSymbols(WorkspaceSymbolParams("reviewThumbnail")))

            navigation.change = null
            val stable = service.callHierarchyIncomingCalls(CallHierarchyIncomingCallsParams(call))
            assertEquals(listOf("reviewThumbnail"), stable.get(RESPONSE_SECONDS, TimeUnit.SECONDS).map { it.from.name })
        }

    @Test
    fun refusesBlankRepeatedAndInterruptedHierarchyContinuations() =
        withNavigation { service, navigation, call, _ ->
            val request = CallHierarchyIncomingCallsParams(call)
            for (token in listOf(" ", "repeated-hierarchy-page")) {
                navigation.change = { query, page ->
                    if (query.action == "callHierarchy") page.copy(next = token) else page
                }
                assertContentModified(service.callHierarchyIncomingCalls(request))
            }

            navigation.change = { query, page ->
                if (query.action == "callHierarchy" && query.cursor == null) {
                    page.copy(next = "pending-call-page")
                } else {
                    page
                }
            }
            navigation.interrupted = { query -> query.action == "callHierarchy" && query.cursor != null }
            assertContentModified(service.callHierarchyIncomingCalls(request))
            navigation.change = null
            navigation.interrupted = { query -> query.action == "callHierarchy" }
            assertTrue(service.callHierarchyIncomingCalls(request).get(RESPONSE_SECONDS, TimeUnit.SECONDS).isEmpty())

            navigation.interrupted = null
            val recovered = service.callHierarchyIncomingCalls(request).get(RESPONSE_SECONDS, TimeUnit.SECONDS)
            assertEquals(listOf("reviewThumbnail"), recovered.map { it.from.name })
            assertEquals(1, recovered.single().fromRanges.size)
        }

    @Test
    fun skipsUnresolvedHierarchyEntriesAndDoesNotExpandASelectionWithoutASymbol() =
        withNavigation { service, navigation, call, _ ->
            val request = CallHierarchyIncomingCallsParams(call)
            val gson = Gson()
            val original = call.data
            for (symbol in listOf(null, " ")) {
                call.data = gson.toJsonTree(original).asJsonObject.apply { addProperty("symbolId", symbol) }
                assertTrue(
                    service.callHierarchyIncomingCalls(request).get(RESPONSE_SECONDS, TimeUnit.SECONDS).isEmpty(),
                )
            }
            call.data = original

            navigation.change = { query, page ->
                if (query.action == "callHierarchy" && query.symbolId != null) {
                    val actual = page.items.single { it.label == "reviewThumbnail" }
                    val missing = actual.source.copy(uri = actual.source.uri.resolve("UnlistedThumbnail.sarga"))
                    page.copy(
                        items = page.items + listOf(actual.copy(symbolId = null), actual.copy(source = missing)),
                    )
                } else {
                    page
                }
            }
            val retrieved = service.callHierarchyIncomingCalls(request).get(RESPONSE_SECONDS, TimeUnit.SECONDS)
            assertEquals("reviewThumbnail", retrieved.single().from.name)
            assertEquals(1, retrieved.single().fromRanges.size)
        }

    @Test
    fun dropsUnverifiableWorkspaceSymbolsAndRejectsAnInconsistentPageRevision() =
        withNavigation { service, navigation, _, _ ->
            val request = WorkspaceSymbolParams("reviewThumbnail")
            navigation.change = { query, page ->
                if (query.action == "workspaceSymbols") {
                    val actual = page.items.single { it.label == "reviewThumbnail" }
                    val missing = actual.source.copy(uri = actual.source.uri.resolve("UnlistedThumbnail.sarga"))
                    page.copy(items = page.items + actual.copy(label = "previousShot", source = missing))
                } else {
                    page
                }
            }
            val projected = service.workspaceSymbols(request).get(RESPONSE_SECONDS, TimeUnit.SECONDS)
            val names = projected.map({ matches -> matches.map { it.name } }, { matches -> matches.map { it.name } })
            assertEquals(listOf("reviewThumbnail"), names)

            navigation.change = { query, page ->
                if (query.action != "workspaceSymbols") {
                    page
                } else if (query.cursor == null) {
                    page.copy(next = "another-workspace-symbol-page")
                } else {
                    page.copy(revision = "later-symbol-revision")
                }
            }
            assertContentModified(service.workspaceSymbols(request))
        }

    @Test
    fun rejectsWorkspaceSymbolsIfTheProjectClosesAfterTheSdkResponds() {
        val project = scaffoldAuthoringProject(sandbox).toRealPath()
        val path = project.resolve("src/main/sarga/example/Main.sarga")
        val uri = path.toUri().toString()
        val saved = Files.readString(path)
        val source = "package example\nfun exposureForPreview() = 32\n"
        SargaClientComposition().use { clients ->
            SargaWorkspaceService(clients.project) {}.use { workspaces ->
                selectProject(project, clients, workspaces)
                val editor = Editor()
                val response = NavigationEvidence(clients.authoring)
                response.change = { query, page ->
                    if (query.action == "workspaceSymbols") {
                        assertTrue(page.items.any { it.label == "exposureForPreview" })
                        workspaces.remove(project.toUri())
                    }
                    page
                }
                SargaTextDocumentService(response, workspaces, Runnable::run) { editor }.use { service ->
                    service.didOpen(DidOpenTextDocumentParams(TextDocumentItem(uri, "sarga-kotlin", 1, source)))
                    assertEquals(1, editor.diagnostics.next().version)
                    val request = WorkspaceSymbolParams("exposureForPreview")
                    assertContentModified(service.workspaceSymbols(request))
                    val closed = service.workspaceSymbols(request).get(RESPONSE_SECONDS, TimeUnit.SECONDS)
                    assertTrue(closed.map({ it.isEmpty() }, { it.isEmpty() }))
                    assertEquals(saved, Files.readString(path))
                }
            }
        }
    }

    @Test
    fun rejectsCallLocationsOutsideTheSourceRevisionThatOwnsTheInvocation() =
        withNavigation { service, navigation, call, source ->
            val changes: List<(SourceSpan) -> SourceSpan> =
                listOf(
                    { span -> span.copy(uri = span.uri.resolve("OtherShot.sarga")) },
                    { span -> span.copy(revision = 0) },
                    { span -> span.copy(contentDigest = "0".repeat(64)) },
                    { span -> span.copy(range = SourceRange(source.length + 1, source.length + 2)) },
                )
            val request = CallHierarchyIncomingCallsParams(call)
            for (change in changes) {
                navigation.change = { query, page ->
                    if (query.action == "callHierarchy") {
                        val items = page.items.map { it.copy(invocationRanges = it.invocationRanges.map(change)) }
                        page.copy(items = items)
                    } else {
                        page
                    }
                }
                assertContentModified(service.callHierarchyIncomingCalls(request))
            }
            navigation.change = null
            val current = service.callHierarchyIncomingCalls(request).get(RESPONSE_SECONDS, TimeUnit.SECONDS).single()
            assertEquals("reviewThumbnail", current.from.name)
            assertEquals(1, current.fromRanges.size)
        }

    @ParameterizedTest(name = "later buffer event: {0}")
    @ValueSource(strings = ["edit", "close", "close-project"])
    fun discardsQueuedDiagnosticsForAnOlderBuffer(event: String) {
        val root = scaffoldAuthoringProject(sandbox).toRealPath()
        val path = root.resolve("src/main/sarga/example/Main.sarga")
        val saved = Files.readString(path)
        val invalid = saved + "\nfun stageLighting() = missingLightingRig()\n"
        val document = TextDocumentIdentifier(path.toUri().toString())
        val queued = ArrayDeque<Runnable>()
        val editor = Editor()
        SargaClientComposition().use { clients ->
            SargaWorkspaceService(clients.project) {}.use { workspaces ->
                selectProject(root, clients, workspaces)
                SargaTextDocumentService(clients.authoring, workspaces, queued::addLast) { editor }.use { service ->
                    service.didOpen(
                        DidOpenTextDocumentParams(TextDocumentItem(document.uri, "sarga-kotlin", 1, invalid)),
                    )
                    queued.removeFirst().run()
                    assertTrue(
                        editor.diagnostics
                            .remove()
                            .diagnostics
                            .any { "missingLightingRig" in it.message.toString() },
                    )

                    service.projectChanged(URI.create("untitled:StageLighting"))
                    service.projectChanged(root.resolveSibling("unrelated-project").toUri())
                    assertTrue(queued.isEmpty())
                    service.projectChanged(root.toUri())
                    assertEquals(1, queued.size)
                    if (event == "edit") {
                        val changed = VersionedTextDocumentIdentifier(document.uri, 2)
                        service.didChange(
                            DidChangeTextDocumentParams(changed, listOf(TextDocumentContentChangeEvent(saved))),
                        )
                        queued.removeFirst().run()
                        assertTrue(editor.diagnostics.isEmpty())
                        queued.removeFirst().run()
                        val diagnostics = editor.diagnostics.remove()
                        assertEquals(2, diagnostics.version)
                        assertTrue(diagnostics.diagnostics.isEmpty())
                    } else if (event == "close-project") {
                        workspaces.remove(root.toUri())
                        service.projectChanged(root.toUri())
                        repeat(2) { queued.removeFirst().run() }
                        repeat(2) {
                            val cleared = editor.diagnostics.remove()
                            assertEquals(1, cleared.version)
                            assertTrue(cleared.diagnostics.isEmpty())
                        }
                    } else {
                        service.didClose(DidCloseTextDocumentParams(document))
                        assertTrue(
                            editor.diagnostics
                                .remove()
                                .diagnostics
                                .isEmpty(),
                        )
                        queued.removeFirst().run()
                        assertTrue(editor.diagnostics.isEmpty())
                    }
                    assertTrue(queued.isEmpty())
                }
            }
        }
        assertEquals(saved, Files.readString(path))
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "SARGA_PACKAGE_ARTEFACT_PROJECT", matches = ".+")
    fun declinesQuickFixesForNonAttributableCompilerDiagnostics() {
        val root = Path.of(checkNotNull(System.getenv("SARGA_PACKAGE_ARTEFACT_PROJECT"))).toRealPath()
        val authored = root.resolve("src/main/sarga/example/Course.sarga")
        val disk = Files.readString(authored)
        val overlay =
            "package example\nfun makeTarget(): UnrealTargetSpec? = null\n" +
                "fun makeProject(): UnrealProjectApi? = null\n"
        val document = TextDocumentIdentifier(authored.toUri().toString())
        val editor = Editor()
        SargaClientComposition().use { clients ->
            SargaWorkspaceService(clients.project) {}.use { workspaces ->
                val opened = value(workspaces.open(root.toUri()))
                val target = opened.targets.single { it.ref.target == "course" }.ref
                value(workspaces.select(target))
                val boundary = ReviewedEditBoundary(clients.authoring)
                SargaTextDocumentService(boundary, workspaces, Runnable::run) { editor }.use { service ->
                    service.versionedEdits = true
                    service.didOpen(
                        DidOpenTextDocumentParams(TextDocumentItem(document.uri, "sarga-kotlin", 1, overlay)),
                    )
                    assertEquals(1, editor.diagnostics.remove().version)
                    val declaration = "UnrealTargetSpec"
                    val line = overlay.lineSequence().elementAt(1)
                    val start = line.indexOf(declaration)
                    val selected = Range(Position(1, start), Position(1, start + declaration.length))
                    val request =
                        CodeActionParams(
                            document,
                            selected,
                            CodeActionContext(emptyList(), listOf(CodeActionKind.QuickFix)),
                        )
                    val valid =
                        service
                            .codeAction(request)
                            .join()
                            .single()
                            .right
                    assertEquals(selected, valid.diagnostics.single().range)
                    val alterations: List<(Diagnostic) -> Diagnostic> =
                        listOf(
                            { it.copy(diagnosticId = null) },
                            { it.copy(authored = null) },
                            { diagnostic ->
                                val span = checkNotNull(diagnostic.authored)
                                diagnostic.copy(authored = span.copy(uri = span.uri.resolve("UnrelatedShot.sarga")))
                            },
                            { diagnostic ->
                                val span = checkNotNull(diagnostic.authored)
                                diagnostic.copy(authored = span.copy(range = SourceRange(0, 0)))
                            },
                            { it.copy(fixIds = emptyList()) },
                        )
                    for (hide in alterations) {
                        boundary.alterContext = { analysis ->
                            assertTrue(analysis.diagnostics.any { it.diagnosticId != null && it.fixIds.isNotEmpty() })
                            analysis.copy(
                                diagnostics = analysis.diagnostics.map { if (it.fixIds.isEmpty()) it else hide(it) },
                            )
                        }
                        assertTrue(service.codeAction(request).join().isEmpty())
                    }
                    boundary.alterContext = null
                    assertEquals(
                        valid,
                        service
                            .codeAction(request)
                            .join()
                            .single()
                            .right,
                    )
                }
            }
        }
        assertEquals(disk, Files.readString(authored))
    }

    @Test
    fun keepsNavigationUsableAfterTheSdkLosesAReadOnlyRequest() =
        withNavigation { service, navigation, call, _ ->
            val lookup = CallHierarchyPrepareParams(TextDocumentIdentifier(call.uri), call.selectionRange.start)
            val symbols = WorkspaceSymbolParams("renderThumbnail")
            navigation.interrupted = { it.action == "declaration" || it.action == "workspaceSymbols" }
            assertTrue(service.prepareCallHierarchy(lookup).join().isEmpty())
            assertTrue(service.workspaceSymbols(symbols).join().map({ it.isEmpty() }, { it.isEmpty() }))
            navigation.interrupted = null
            assertEquals(
                call.name,
                service
                    .prepareCallHierarchy(lookup)
                    .join()
                    .single()
                    .name,
            )
            val restored =
                service.workspaceSymbols(symbols).join().map(
                    { matches -> matches.map { it.name } },
                    { matches -> matches.map { it.name } },
                )
            assertEquals(listOf(call.name), restored)
        }

    @Test
    fun filtersUnavailableDiagnosticsFromAReviewedAuthoringContext() {
        val text = "package example\nfun shotFallback() = unresolvedLightingRig()\n"
        withReviewedEdits(text) { service, document, boundary ->
            val name = "unresolvedLightingRig"
            val start = text.indexOf(name)
            val requested = SourceRange(start, start + name.length)
            val edit = SargaAuthoringRequests(service)
            val request = AuthoringEditContextRequest(document.uri, 1, requested)
            val valid = checkNotNull(edit.context(request).join().value)
            assertTrue(valid.diagnostics.any { it.authored?.range?.start == requested.start })
            val unavailableSpans: List<(SourceSpan) -> SourceSpan?> =
                listOf(
                    { null },
                    { it.copy(range = SourceRange(0, 0)) },
                    { it.copy(uri = URI.create(document.uri).resolve("OtherRig.sarga")) },
                    { it.copy(revision = 0) },
                    { it.copy(range = SourceRange(it.range.start, text.length + 1)) },
                )
            for (unavailable in unavailableSpans) {
                boundary.alterContext = { analysis ->
                    val diagnostics =
                        analysis.diagnostics.map { record ->
                            record.copy(authored = record.authored?.let(unavailable))
                        }
                    analysis.copy(diagnostics = diagnostics)
                }
                val unlocated = checkNotNull(edit.context(request).join().value)
                assertTrue(unlocated.diagnostics.isEmpty())
            }
            boundary.alterContext = null
            assertEquals(valid, edit.context(request).join().value)
        }
    }

    @Test
    fun omitsAnOutgoingCallWhenItsCalleeLosesItsSdkSymbolIdentity() =
        withNavigation { service, navigation, call, _ ->
            val selectCaller = CallHierarchyPrepareParams(TextDocumentIdentifier(call.uri), Position(2, 7))
            val caller = service.prepareCallHierarchy(selectCaller).join().single()
            assertEquals("reviewThumbnail", caller.name)
            val outgoing = CallHierarchyOutgoingCallsParams(caller)
            val original = service.callHierarchyOutgoingCalls(outgoing).join().single()
            assertEquals(call.name, original.to.name)
            assertTrue(original.fromRanges.isNotEmpty())
            navigation.change = { query, page ->
                if (query.action == "callHierarchy") {
                    page.copy(items = page.items.map { it.copy(symbolId = null) })
                } else {
                    page
                }
            }
            assertTrue(service.callHierarchyOutgoingCalls(outgoing).join().isEmpty())
            navigation.change = null
            assertEquals(original, service.callHierarchyOutgoingCalls(outgoing).join().single())
        }

    private fun withReviewedEdits(
        source: String,
        exercise: (SargaTextDocumentService, TextDocumentIdentifier, ReviewedEditBoundary) -> Unit,
    ) {
        val project = scaffoldAuthoringProject(sandbox).toRealPath()
        val path = project.resolve("src/main/sarga/example/Main.sarga")
        val saved = Files.readString(path)
        val document = TextDocumentIdentifier(path.toUri().toString())
        SargaClientComposition().use { clients ->
            SargaWorkspaceService(clients.project) {}.use { workspaces ->
                selectProject(project, clients, workspaces)
                val editor = Editor()
                val boundary = ReviewedEditBoundary(clients.authoring)
                SargaTextDocumentService(boundary, workspaces, Runnable::run) { editor }.use { service ->
                    service.versionedEdits = true
                    service.didOpen(
                        DidOpenTextDocumentParams(TextDocumentItem(document.uri, "sarga-kotlin", 1, source)),
                    )
                    assertEquals(1, editor.diagnostics.next().version)
                    exercise(service, document, boundary)
                }
            }
        }
        assertEquals(saved, Files.readString(path))
    }

    private fun withNavigation(
        exercise: (SargaTextDocumentService, NavigationEvidence, CallHierarchyItem, String) -> Unit,
    ) {
        val project = scaffoldAuthoringProject(sandbox).toRealPath()
        val path = project.resolve("src/main/sarga/example/Main.sarga")
        val saved = Files.readString(path)
        val source = "package example\nfun renderThumbnail() = 32\nfun reviewThumbnail() = renderThumbnail()\n"
        val document = TextDocumentIdentifier(path.toUri().toString())
        SargaClientComposition().use { clients ->
            SargaWorkspaceService(clients.project) {}.use { workspaces ->
                selectProject(project, clients, workspaces)
                val editor = Editor()
                val navigation = NavigationEvidence(clients.authoring)
                SargaTextDocumentService(navigation, workspaces, Runnable::run) { editor }.use { service ->
                    val item = TextDocumentItem(document.uri, "sarga-kotlin", 1, source)
                    service.didOpen(DidOpenTextDocumentParams(item))
                    assertEquals(1, editor.diagnostics.next().version)
                    val prepared = service.prepareCallHierarchy(CallHierarchyPrepareParams(document, Position(1, 7)))
                    val call = prepared.get(RESPONSE_SECONDS, TimeUnit.SECONDS).single()
                    assertEquals("renderThumbnail", call.name)
                    exercise(service, navigation, call, source)
                }
            }
        }
        assertEquals(saved, Files.readString(path))
    }

    private fun assertContentModified(request: CompletableFuture<*>) {
        val rejected = assertThrows(ExecutionException::class.java) { request.get(RESPONSE_SECONDS, TimeUnit.SECONDS) }
        val error = assertInstanceOf(ResponseErrorException::class.java, rejected.cause)
        assertEquals(ResponseErrorCode.ContentModified.value, error.responseError.code)
    }

    private fun assertCompletionRace(
        item: TextDocumentItem,
        service: SargaTextDocumentService,
        editor: Editor,
        delivery: HeldCompletion,
    ) {
        val document = TextDocumentIdentifier(item.uri)
        service.didOpen(DidOpenTextDocumentParams(item))
        assertEquals(1, editor.diagnostics.next(COLD_ANALYSIS_TIMEOUT_SECONDS).version)
        val call = item.text.lineSequence().first { it.contains("reviewExposure") }
        val line = item.text.substringBefore(call).count { it == '\n' }
        val position = Position(line, call.indexOf("sceneExposure") + 1)
        val pending = service.completion(CompletionParams(document, position))
        try {
            assertTrue(delivery.ready.await(RESPONSE_SECONDS, TimeUnit.SECONDS))
            assertTrue(delivery.receivedSdkSymbol)
            val next = VersionedTextDocumentIdentifier(document.uri, item.version + 1)
            service.didChange(
                DidChangeTextDocumentParams(next, listOf(TextDocumentContentChangeEvent(item.text + "\n"))),
            )
            assertEquals(next.version, editor.diagnostics.next().version)
        } finally {
            delivery.release.countDown()
        }
        val failed = assertThrows(ExecutionException::class.java) { pending.get(RESPONSE_SECONDS, TimeUnit.SECONDS) }
        val protocol = assertInstanceOf(ResponseErrorException::class.java, failed.cause)
        assertEquals(ResponseErrorCode.ContentModified.value, protocol.responseError.code)
    }

    private fun selectProject(
        project: Path,
        clients: SargaClientComposition,
        workspaces: SargaWorkspaceService,
    ) {
        val workspace = value(workspaces.open(project.toUri())).workspace
        val grant = ActionGrant(workspace, "gradle.import", true, "", "Review the studio authoring project")
        val operation = clients.project.refresh(workspace, grant)
        val imported = operation.events().use { value(checkNotNull(it.toList().last().terminal)) }
        workspaces.accept(imported)
        val target = imported.targets.single { it.ref.target == "main" }.ref
        assertTrue("source analysis" in value(workspaces.select(target)).capabilities.available)
    }

    private fun assertReviewedAnnotations(
        service: SargaTextDocumentService,
        document: TextDocumentIdentifier,
        source: String,
    ) {
        val symbols = service.documentSymbol(DocumentSymbolParams(document)).get(RESPONSE_SECONDS, TimeUnit.SECONDS)
        assertTrue(symbols.any { it.right?.name == "ratedExposure" })
        assertFalse(symbols.any { it.right?.name == STALE_MARKER })
        assertEquals(SymbolKind.Object, symbols.single { it.right?.name == PROVIDER_MARKER }.right.kind)
        val usage = source.lineSequence().indexOfFirst { it.contains("return power") }
        val position = Position(usage, source.lineSequence().elementAt(usage).indexOf("power") + 1)
        val highlights = service.documentHighlight(DocumentHighlightParams(document, position))
        val retained = highlights.get(RESPONSE_SECONDS, TimeUnit.SECONDS).single()
        assertEquals(usage, retained.range.start.line)
        val folds = service.foldingRange(FoldingRangeRequestParams(document)).get(RESPONSE_SECONDS, TimeUnit.SECONDS)
        assertTrue(folds.isNotEmpty())
        val bound = Range(Position(0, 0), Position(source.count { it == '\n' }, 0))
        val hints = service.inlayHint(InlayHintParams(document, bound)).get(RESPONSE_SECONDS, TimeUnit.SECONDS)
        assertTrue(hints.any { it.label.left.contains("Int") })
        assertFalse(hints.any { it.label.left == STALE_MARKER })
    }

    private fun assertRejectedEdits(
        service: SargaTextDocumentService,
        document: TextDocumentIdentifier,
        source: String,
    ) {
        val options = FormattingOptions(INDENT_SIZE, true)
        val format =
            service
                .formatting(
                    DocumentFormattingParams(document, options),
                ).get(RESPONSE_SECONDS, TimeUnit.SECONDS)
        assertTrue(format.isEmpty())
        val range = Range(Position(0, 0), Position(source.count { it == '\n' }, 0))
        val rangeFormat = service.rangeFormatting(DocumentRangeFormattingParams(document, options, range))
        assertTrue(rangeFormat.get(RESPONSE_SECONDS, TimeUnit.SECONDS).isEmpty())
        val rename = service.rename(RenameParams(document, Position(0, 0), "studioExposure"))
        assertNull(rename.get(RESPONSE_SECONDS, TimeUnit.SECONDS))
        val action = CodeActionParams(document, range, CodeActionContext(emptyList()))
        assertTrue(service.codeAction(action).get(RESPONSE_SECONDS, TimeUnit.SECONDS).isEmpty())
    }

    private fun <T> value(result: Result<T>): T =
        when (result) {
            is Result.Success -> result.value
            is Result.Failure -> error(result.diagnostics.joinToString { "${it.code}: ${it.message}" })
        }
}

// Interrupt or invalidate an edit only after the installed SDK has returned a real preview for it.
private class ReviewedEditBoundary(
    private val authoring: AuthoringClientApi,
) : AuthoringClientApi by authoring {
    var alter: ((SourceQuery, EditPlan) -> Result<EditPlan>)? = null
    var alterContext: ((AnalysisResult) -> AnalysisResult)? = null

    override fun editContext(query: SourceQuery): Result<AnalysisResult> {
        val context = authoring.editContext(query)
        val change = alterContext ?: return context
        return when (context) {
            is Result.Failure -> context
            is Result.Success -> Result.success(change(context.value))
        }
    }

    override fun edit(query: SourceQuery): Result<EditPlan> {
        val edit = authoring.edit(query)
        val change = alter ?: return edit
        return when (edit) {
            is Result.Failure -> edit
            is Result.Success -> change(query, edit.value)
        }
    }
}

// The SDK normally validates this metadata before projecting it into adapter contracts.
private class StaleSdkEvidence(
    private val authoring: AuthoringClientApi,
) : AuthoringClientApi by authoring {
    override fun update(source: SourceSnapshot): Result<AnalysisResult> =
        when (val result = authoring.update(source)) {
            is Result.Failure -> result
            is Result.Success -> Result.success(withStaleAnnotations(result.value))
        }

    override fun navigate(query: SourceQuery): Result<Page<SourceMatch>> {
        val native = authoring.navigate(query)
        if (native !is Result.Success || query.action != "documentHighlight") return native
        val match = native.value.items.single()
        val expired = match.copy(source = match.source.copy(revision = query.source.version - 1))
        val otherFile = match.copy(source = match.source.copy(uri = match.source.uri.resolve("AnotherShot.sarga")))
        return Result.success(native.value.copy(items = native.value.items + listOf(expired, otherFile)))
    }

    override fun edit(query: SourceQuery): Result<EditPlan> {
        val source = query.source
        val original = SourceSpan(source.uri, source.version, SourceRange(0, 0))
        val expired = original.copy(revision = source.version - 1)
        val edits = listOf(SourceEdit(original, "// reviewed\\n"), SourceEdit(expired, "// expired\\n"))
        return Result.success(EditPlan(source.target, edits, emptyList()))
    }

    private fun withStaleAnnotations(analysis: AnalysisResult): AnalysisResult {
        val source = analysis.source
        val original = SourceSpan(source.uri, source.version, SourceRange(0, 0))
        val older = original.copy(revision = source.version - 1)
        val beyondEnd = SourceRange(source.text.length, source.text.length + 1)
        val wrongFile = original.copy(uri = source.uri.resolve("AnotherShot.sarga"))
        val rejected =
            listOf(older, original.copy(range = beyondEnd), wrongFile)
                .map { SourceMatch(STALE_MARKER, "function", it, null) }
        return analysis.copy(
            outline = analysis.outline + rejected + SourceMatch(PROVIDER_MARKER, "providerType", original, null),
            hints = analysis.hints + rejected,
            folds = analysis.folds + listOf(beyondEnd, original.range),
        )
    }
}

// A healthy SDK does not emit incompatible page revisions, repeated cursors, or invalid spans.
private class NavigationEvidence(
    private val authoring: AuthoringClientApi,
) : AuthoringClientApi by authoring {
    var change: ((SourceQuery, Page<SourceMatch>) -> Page<SourceMatch>)? = null
    var interrupted: ((SourceQuery) -> Boolean)? = null

    override fun navigate(query: SourceQuery): Result<Page<SourceMatch>> {
        if (interrupted?.invoke(query) == true) {
            return workspaceFailure("sdk.connection", "The SDK stopped returning navigation pages.")
        }
        val transform = change ?: return authoring.navigate(query)
        return when (val actual = authoring.navigate(query.copy(cursor = null))) {
            is Result.Failure -> actual
            is Result.Success -> Result.success(transform(query, actual.value))
        }
    }
}

private class HeldCompletion(
    private val authoring: AuthoringClientApi,
) : AuthoringClientApi by authoring {
    val ready = CountDownLatch(1)
    val release = CountDownLatch(1)
    var receivedSdkSymbol = false
        private set

    override fun complete(
        source: SourceSnapshot,
        offset: Int,
    ) = authoring.complete(source, offset).also { result ->
        receivedSdkSymbol = result is Result.Success && result.value.items.any { it.label == "sceneExposure" }
        ready.countDown()
        check(
            release.await(RESPONSE_SECONDS, TimeUnit.SECONDS),
        ) { "The editor did not release its pending completion." }
    }
}

private const val PROVIDER_MARKER = "specialized studio role"
private const val STALE_MARKER = "prior shot"
private const val AUTHORING_EVIDENCE_TIMEOUT_SECONDS = 120L
private const val RESPONSE_SECONDS = 30L
private const val INDENT_SIZE = 4
