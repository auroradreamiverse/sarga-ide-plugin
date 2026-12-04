package aurora.dreamiverse.sarga.ide.adapter.languageserver

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import com.google.gson.Gson
import org.eclipse.lsp4j.ClientCapabilities
import org.eclipse.lsp4j.CompletionItem
import org.eclipse.lsp4j.CompletionParams
import org.eclipse.lsp4j.DefinitionParams
import org.eclipse.lsp4j.DiagnosticSeverity
import org.eclipse.lsp4j.DidChangeTextDocumentParams
import org.eclipse.lsp4j.DidChangeWatchedFilesParams
import org.eclipse.lsp4j.DidCloseTextDocumentParams
import org.eclipse.lsp4j.DidOpenTextDocumentParams
import org.eclipse.lsp4j.DocumentSymbolParams
import org.eclipse.lsp4j.FileChangeType
import org.eclipse.lsp4j.FileEvent
import org.eclipse.lsp4j.HoverParams
import org.eclipse.lsp4j.InitializedParams
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.RenameParams
import org.eclipse.lsp4j.SemanticTokensParams
import org.eclipse.lsp4j.TextDocumentContentChangeEvent
import org.eclipse.lsp4j.TextDocumentIdentifier
import org.eclipse.lsp4j.TextDocumentItem
import org.eclipse.lsp4j.VersionedTextDocumentIdentifier
import org.eclipse.lsp4j.jsonrpc.ResponseErrorException
import org.eclipse.lsp4j.jsonrpc.messages.ResponseErrorCode
import org.eclipse.lsp4j.services.TextDocumentService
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
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit

@EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
@EnabledIfEnvironmentVariable(named = "SARGA_HOME", matches = ".+")
@Timeout(AUTHORING_TIMEOUT_SECONDS)
class LspAuthoringRoundTripIntegrationTest {
    @TempDir
    lateinit var sandbox: Path

    @Test
    fun usesOneUnsavedSourceRevisionForSdkAnalysisCompletionNavigationAndRename() {
        val project = Files.createSymbolicLink(sandbox.resolve("linked-studio"), scaffold().toRealPath())
        val path = project.resolve("src/main/sarga/example/Main.sarga")
        val saved = Files.readString(path)
        val source = saved + "\nfun shadeValue() = 1\nfun frameShade() = shadeValue()\n"
        val document = TextDocumentIdentifier(path.toUri().toString())
        session { server, editor ->
            val target = selectProject(server, editor, project)
            val features = registeredAuthoringFeatures(editor)
            val use = position(source, source.lastIndexOf("shadeValue") + 1)
            val service = server.textDocumentService
            val completed = assertUnsavedAuthoring(service, editor, document, source, use)
            assertRevisionChange(service, editor, document, source, completed)
            assertEquals(saved, Files.readString(path))
            assertGraphInvalidation(server, editor, project, target, features)
        }
    }

    private fun selectProject(
        server: TestServer,
        editor: Editor,
        project: Path,
    ): TargetRef {
        val params = initialize(project).apply { capabilities = authoringCapabilities() }
        await(server.initialize(params))
        server.initialized(InitializedParams())
        val workspace = checkNotNull(editor.changes.next().project).workspace
        val grant = ActionGrant(workspace, "gradle.import", true, "", "reviewed authoring project")
        val response = await(server.refresh(WorkflowRequest(grant)))
        val imported = checkNotNull(response.value) { response.diagnostics.joinToString { it.message } }
        val target = imported.targets.single { it.ref.target == "main" }.ref
        val selection = await(server.selectTarget(target))
        val active = checkNotNull(selection.value) { selection.diagnostics.joinToString { it.message } }
        assertTrue("editor.complete" in active.capabilities.available)
        return target
    }

    private fun registeredAuthoringFeatures(editor: Editor): Set<String> {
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
        val advertised = setOf("completion", "semanticTokens", "definition", "hover", "rename", "documentSymbol")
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
        service.didOpen(
            DidOpenTextDocumentParams(TextDocumentItem(document.uri, "sarga-kotlin", SOURCE_VERSION, source)),
        )
        val diagnostic = editor.diagnostics.next()
        assertEquals(document.uri, diagnostic.uri)
        assertEquals(SOURCE_VERSION, diagnostic.version)
        assertFalse(diagnostic.diagnostics.any { it.severity == DiagnosticSeverity.Error })

        val completions = await(service.completion(CompletionParams(document, use)))
        val completed = completions.right.items.single { it.label == "shadeValue" }
        val resolved = await(service.resolveCompletionItem(completed))
        assertEquals(completed.label, resolved.label)
        assertEquals("shadeValue", resolved.textEdit.left.newText)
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
        service.didChange(
            DidChangeTextDocumentParams(
                VersionedTextDocumentIdentifier(document.uri, nextVersion),
                listOf(TextDocumentContentChangeEvent(source + "\n")),
            ),
        )
        assertEquals(nextVersion, editor.diagnostics.next().version)
        val failure = assertThrows(ExecutionException::class.java) { await(service.resolveCompletionItem(completed)) }
        val changed = assertInstanceOf(ResponseErrorException::class.java, failure.cause)
        assertEquals(ResponseErrorCode.ContentModified.value, changed.responseError.code)
        service.didClose(DidCloseTextDocumentParams(document))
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

    private fun scaffold(): Path {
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

    private fun authoringCapabilities(): ClientCapabilities =
        Gson().fromJson(
            """{"workspace":{"didChangeWatchedFiles":{"dynamicRegistration":true},"workspaceEdit":{"documentChanges":true}},
              "textDocument":{"completion":{"dynamicRegistration":true,"completionItem":{"snippetSupport":true}},
              "semanticTokens":{"dynamicRegistration":true},"definition":{"dynamicRegistration":true},
              "hover":{"dynamicRegistration":true},"rename":{"dynamicRegistration":true},
              "documentSymbol":{"dynamicRegistration":true}}}""",
            ClientCapabilities::class.java,
        )

    private fun position(
        source: String,
        offset: Int,
    ): Position {
        val before = source.substring(0, offset)
        return Position(before.count { it == '\n' }, before.substringAfterLast('\n').length)
    }

    private fun <T> await(reply: CompletableFuture<T>): T = reply.get(RESPONSE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
}

private const val AUTHORING_TIMEOUT_SECONDS = 180L
private const val RESPONSE_TIMEOUT_SECONDS = 45L

private const val SOURCE_VERSION = 7
