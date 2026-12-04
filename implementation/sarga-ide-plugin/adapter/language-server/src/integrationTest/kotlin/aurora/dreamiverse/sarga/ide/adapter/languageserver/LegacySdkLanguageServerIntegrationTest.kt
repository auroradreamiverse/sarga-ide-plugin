package aurora.dreamiverse.sarga.ide.adapter.languageserver

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import com.google.gson.Gson
import org.eclipse.lsp4j.ClientCapabilities
import org.eclipse.lsp4j.CompletionParams
import org.eclipse.lsp4j.DidOpenTextDocumentParams
import org.eclipse.lsp4j.InitializedParams
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.TextDocumentIdentifier
import org.eclipse.lsp4j.TextDocumentItem
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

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
        val completed =
            service
                .completion(CompletionParams(document, Position(0, 0)))
                .get(LEGACY_RESPONSE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        assertNotNull(completed.right)
        assertTrue(completed.right.items.isEmpty())
        assertTrue(completed.right.isIncomplete)
        assertNull(editor.registrations.poll(REGISTRATION_GRACE_SECONDS, TimeUnit.SECONDS))
        assertEquals(source, Files.readString(file))
    }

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
