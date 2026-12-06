package aurora.dreamiverse.sarga.ide.adapter.languageserver

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.EditorActionSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import com.google.gson.Gson
import org.eclipse.lsp4j.CallHierarchyPrepareParams
import org.eclipse.lsp4j.ClientCapabilities
import org.eclipse.lsp4j.CompletionParams
import org.eclipse.lsp4j.DidOpenTextDocumentParams
import org.eclipse.lsp4j.InitializedParams
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.SemanticTokensParams
import org.eclipse.lsp4j.TextDocumentIdentifier
import org.eclipse.lsp4j.TextDocumentItem
import org.eclipse.lsp4j.TypeHierarchyPrepareParams
import org.eclipse.lsp4j.WorkspaceSymbolParams
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Range as SourceRange

@EnabledIfEnvironmentVariable(named = "SARGA_LSP_LEGACY_PROJECT", matches = ".+")
class LegacySdkLanguageServerIntegrationTest {
    @Test
    fun keepsSdkAuthoringUnavailableWhenAnOlderSdkDoesNotProvideIt() {
        val root = Path.of(checkNotNull(System.getenv("SARGA_LSP_LEGACY_PROJECT"))).toRealPath()
        session { server, editor ->
            val params = initialize(root).apply { capabilities = legacyClient() }
            server.initialize(params).get(LEGACY_RESPONSE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            server.initialized(InitializedParams())
            val workspace = checkNotNull(editor.changes.next().project).workspace
            assertEquals(
                "workspace/didChangeWatchedFiles",
                editor.registrations
                    .next()
                    .registrations
                    .single()
                    .method,
            )
            val approved = ActionGrant(workspace, "gradle.import", true, "", "Review the older SDK starter")
            val imported =
                server
                    .refresh(
                        WorkflowRequest(approved),
                    ).get(LEGACY_RESPONSE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            val graph = checkNotNull(imported.value) { imported.diagnostics.joinToString { it.message } }
            val target = graph.targets.single { it.ref.target == "main" }.ref
            val reply = server.selectTarget(target).get(LEGACY_RESPONSE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            val selected = checkNotNull(reply.value) { reply.diagnostics.joinToString { it.message } }
            assertEquals(
                "sdk.unsupported",
                selected.capabilities.unavailable
                    .getValue("source analysis")
                    .code,
            )
            assertEquals(
                "sdk.unsupported",
                selected.capabilities.unavailable
                    .getValue("contextual completion")
                    .code,
            )
            verifyEditorFallback(server, editor, root)
            verifyContextualFallback(server, root, target)
        }
    }

    private fun verifyEditorFallback(
        server: TestServer,
        editor: Editor,
        root: Path,
    ) {
        val file = root.resolve("src/main/sarga/example/Main.sarga")
        val source = Files.readString(file)
        val document = TextDocumentIdentifier(file.toUri().toString())
        val service = server.textDocumentService
        service.didOpen(DidOpenTextDocumentParams(TextDocumentItem(document.uri, "sarga-kotlin", 1, source)))
        assertTrue(
            editor.diagnostics
                .next()
                .diagnostics
                .isEmpty(),
        )
        val caret = Position(0, 0)
        val completed = await(service.completion(CompletionParams(document, caret)))
        assertNotNull(completed.right)
        assertTrue(completed.right.items.isEmpty())
        assertTrue(completed.right.isIncomplete)
        assertTrue(await(service.prepareCallHierarchy(CallHierarchyPrepareParams(document, caret))).isEmpty())
        assertTrue(await(service.prepareTypeHierarchy(TypeHierarchyPrepareParams(document, caret))).isEmpty())
        assertTrue(await(service.semanticTokensFull(SemanticTokensParams(document))).data.isEmpty())
        val symbols = await(server.workspaceService.symbol(WorkspaceSymbolParams("MainModel")))
        assertTrue(symbols.map({ it.isEmpty() }, { it.isEmpty() }))
        assertNull(editor.registrations.poll(REGISTRATION_GRACE_SECONDS, TimeUnit.SECONDS))
        assertEquals(source, Files.readString(file))
    }

    private fun verifyContextualFallback(
        server: TestServer,
        root: Path,
        target: TargetRef,
    ) {
        val path = root.resolve("src/main/sarga/example/Main.sarga")
        val offset = SourceRange(0, 0)
        val editorSource = ActionContextSource(path.toUri(), 1, offset)
        val context = ActionContextSelection(ActionContextSubject(source = editorSource), target.workspace)
        val offered = await(server.actionContext(context))
        val menu = checkNotNull(offered.value) { offered.diagnostics.joinToString { it.message } }
        val build =
            menu.actions
                .single { it.id == "build.owning-target" }
                .candidates
                .single()
        assertEquals(target, build.target)
        assertNull(build.buildAction)
        assertNull(build.diagnostic)
        val navigation = menu.actions.single { it.id == "source.definition" }
        assertTrue(navigation.candidates.none { it.diagnostic == null })

        val selected = checkNotNull(menu.scope.source)
        val sourceResults = await(server.artefacts(ArtefactQuery(target, null, null, null, source = selected)))
        val receipts = checkNotNull(sourceResults.value) { sourceResults.diagnostics.joinToString { it.message } }
        assertTrue(receipts.items.isEmpty())
        assertNull(receipts.next)
        val resultChoices = menu.actions.single { it.id == "results.source" }.candidates
        val resultAvailability = resultChoices.single { it.target == target }.diagnostic
        val pipelines = await(server.sourcePipelines(SourcePipelineQuery(target, selected)))
        if (resultAvailability == null) {
            val uses = checkNotNull(pipelines.value) { pipelines.diagnostics.joinToString { it.message } }
            assertTrue(uses.items.isEmpty())
            assertNull(uses.next)
        } else {
            assertNull(pipelines.value)
            assertTrue(resultAvailability in pipelines.diagnostics)
        }

        val edit = AuthoringEditRequest(path.toUri().toString(), 1, "organizeImports", offset, EditorActionSelection())
        val review = await(server.authoringEditPreview(edit))
        assertNull(review.value)
        assertEquals("authoring.edit-stale", review.diagnostics.single().code)
    }

    private fun <T> await(reply: CompletableFuture<T>): T = reply.get(LEGACY_RESPONSE_TIMEOUT_SECONDS, TimeUnit.SECONDS)

    private fun legacyClient(): ClientCapabilities =
        Gson().fromJson(
            """{"workspace":{"didChangeWatchedFiles":{"dynamicRegistration":true}},
            "textDocument":{"completion":{"dynamicRegistration":true},"definition":{"dynamicRegistration":true},
            "semanticTokens":{"dynamicRegistration":true}}}""",
            ClientCapabilities::class.java,
        )
}

private const val LEGACY_RESPONSE_TIMEOUT_SECONDS = 45L
private const val REGISTRATION_GRACE_SECONDS = 1L
