package aurora.dreamiverse.sarga.ide.adapter.languageserver

import org.eclipse.lsp4j.CallHierarchyCapabilities
import org.eclipse.lsp4j.ClientCapabilities
import org.eclipse.lsp4j.CodeActionResolveSupportCapabilities
import org.eclipse.lsp4j.DidChangeWorkspaceFoldersParams
import org.eclipse.lsp4j.InitializedParams
import org.eclipse.lsp4j.SemanticTokensCapabilities
import org.eclipse.lsp4j.SymbolCapabilities
import org.eclipse.lsp4j.TypeHierarchyCapabilities
import org.eclipse.lsp4j.WorkspaceFolder
import org.eclipse.lsp4j.WorkspaceFoldersChangeEvent
import org.eclipse.lsp4j.jsonrpc.ResponseErrorException
import org.eclipse.lsp4j.jsonrpc.messages.ResponseErrorCode
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletionException
import java.util.concurrent.TimeUnit

@EnabledIfEnvironmentVariable(named = "SARGA_PACKAGE_ARTEFACT_PROJECT", matches = ".+")
class EditorRegistrationLanguageServerIntegrationTest {
    @TempDir
    lateinit var sandbox: Path

    @ParameterizedTest(name = "versioned edits {0}, resolve property {1}, expected code action {2}")
    @CsvSource(
        "true, edit, deferred",
        "true, command, immediate",
        "true, none, immediate",
        "false, edit, unavailable",
        "false, command, unavailable",
        "false, none, unavailable",
    )
    fun advertisesOnlyTheCodeActionsTheEditorCanApply(
        versioned: Boolean,
        property: String,
        expected: String,
    ) {
        val course = course()
        val editor = Editor()
        val capabilities = authoringCapabilities(versioned)
        if (property != "none") {
            capabilities.textDocument.codeAction.resolveSupport = CodeActionResolveSupportCapabilities(listOf(property))
        }
        val request = initialize(course).apply { this.capabilities = capabilities }
        SargaClientComposition().use { clients ->
            SargaLanguageServer(clients, Runnable::run) { }.use { server ->
                server.connect(editor)
                server.initialize(request).get(60, TimeUnit.SECONDS)
                server.initialized(InitializedParams())
                val registrations =
                    editor.registrations
                        .remove()
                        .registrations
                        .associateBy { it.method }
                assertTrue("textDocument/completion" in registrations)
                val action = registrations["textDocument/codeAction"]
                val options = action?.registerOptions as? Map<*, *>
                assertEquals(expected != "unavailable", action != null)
                assertEquals(expected == "deferred", options?.get("resolveProvider") == true)
                assertEquals(versioned, "textDocument/rename" in registrations)
            }
        }
    }

    @Test
    fun registersNavigationForAnAddedWorkspaceAndWithdrawsItsExactRegistrationsOnRemoval() {
        val folder = Files.createDirectory(sandbox.resolve("editor-home")).toRealPath()
        val course = course()
        val editor = Editor()
        val capabilities =
            authoringCapabilities(supportsVersionedEdits = true).apply {
                workspace.symbol = SymbolCapabilities().apply { dynamicRegistration = true }
                textDocument.typeHierarchy = TypeHierarchyCapabilities().apply { dynamicRegistration = true }
                textDocument.callHierarchy = CallHierarchyCapabilities().apply { dynamicRegistration = true }
            }
        val request = initialize(folder).apply { this.capabilities = capabilities }
        val project = WorkspaceFolder(course.toUri().toString(), "Course")
        val navigation =
            setOf("workspace/symbol", "textDocument/prepareTypeHierarchy", "textDocument/prepareCallHierarchy")
        SargaClientComposition().use { clients ->
            SargaLanguageServer(clients, Runnable::run) { }.use { server ->
                server.connect(editor)
                server.initialize(request).get(60, TimeUnit.SECONDS)
                server.initialized(InitializedParams())
                val watcher =
                    editor.registrations
                        .remove()
                        .registrations
                        .single()
                assertEquals("workspace/didChangeWatchedFiles", watcher.method)
                server.workspaceService.didChangeWorkspaceFolders(
                    DidChangeWorkspaceFoldersParams(WorkspaceFoldersChangeEvent(listOf(project), emptyList())),
                )
                val added =
                    editor.registrations
                        .remove()
                        .registrations
                        .associate { it.method to it.id }
                assertTrue(added.keys.containsAll(navigation))
                assertFalse(watcher.method in added)
                assertEquals(course.toUri(), editor.changes.remove().root)
                server.workspaceService.didChangeWorkspaceFolders(
                    DidChangeWorkspaceFoldersParams(WorkspaceFoldersChangeEvent(emptyList(), listOf(project))),
                )
                val removed =
                    editor.unregistrations
                        .remove()
                        .unregisterations
                        .associate { it.method to it.id }
                assertEquals(added, removed)
                assertEquals(course.toUri(), editor.changes.remove().root)
                assertTrue(editor.registrations.isEmpty())
            }
        }
    }

    @ParameterizedTest(name = "completion {0}, semantic tokens {1}")
    @CsvSource("true, false", "false, true", "false, false")
    fun requestsOnlyTheDynamicMethodsThatTheEditorChooses(
        completion: Boolean,
        tokens: Boolean,
    ) {
        val course = course()
        val editor = Editor()
        val capabilities =
            authoringCapabilities(supportsVersionedEdits = true).apply {
                this.textDocument.completion.dynamicRegistration = completion
                textDocument.semanticTokens =
                    SemanticTokensCapabilities().apply {
                        dynamicRegistration = tokens
                    }
                workspace.symbol = SymbolCapabilities().apply { dynamicRegistration = false }
                textDocument.callHierarchy = CallHierarchyCapabilities().apply { dynamicRegistration = true }
            }
        val request =
            initialize(course).apply {
                this.capabilities = capabilities
                workspaceFolders =
                    listOf(WorkspaceFolder("file:%", "Invalid"), WorkspaceFolder(course.toUri().toString(), "Course"))
            }
        SargaClientComposition().use { clients ->
            SargaLanguageServer(clients, Runnable::run) { }.use { server ->
                server.connect(editor)
                server.initialized(InitializedParams())
                val initialized = server.initialize(request).get(60, TimeUnit.SECONDS).capabilities
                assertTrue(initialized.workspaceSymbolProvider.left)
                assertNull(initialized.callHierarchyProvider)
                assertTrue(editor.changes.isEmpty())
                assertTrue(editor.registrations.isEmpty())
                server.initialized(InitializedParams())
                assertEquals(course.toUri(), editor.changes.remove().root)
                val registrations =
                    editor.registrations
                        .remove()
                        .registrations
                        .associateBy { it.method }
                assertEquals(completion, "textDocument/completion" in registrations)
                assertEquals(tokens, "textDocument/semanticTokens" in registrations)
                assertTrue("textDocument/prepareCallHierarchy" in registrations)
                assertFalse("workspace/symbol" in registrations)
                server.initialized(InitializedParams())
                assertTrue(editor.changes.isEmpty())
                assertTrue(editor.registrations.isEmpty())
            }
        }
    }

    @Test
    fun opensTheProjectForAnEditorWithNoAdvertisedCapabilities() {
        val course = course()
        val editor = Editor()
        val request = initialize(course).apply { capabilities = ClientCapabilities() }
        SargaClientComposition().use { clients ->
            SargaLanguageServer(clients, Runnable::run) { }.use { server ->
                server.connect(editor)
                val initialized = server.initialize(request).get(60, TimeUnit.SECONDS)
                assertEquals("Sarga", initialized.serverInfo.name)
                server.initialized(InitializedParams())
                assertEquals(course.toUri(), editor.changes.remove().root)
                assertTrue(editor.registrations.isEmpty())
            }
        }
    }

    @Test
    fun keepsWorkspaceWatchingWhenTheEditorHasNoDocumentCapabilities() {
        val course = course()
        val editor = Editor()
        val capabilities = authoringCapabilities(supportsVersionedEdits = false).apply { textDocument = null }
        val request = initialize(course).apply { this.capabilities = capabilities }
        SargaClientComposition().use { clients ->
            SargaLanguageServer(clients, Runnable::run) { }.use { server ->
                server.connect(editor)
                server.initialize(request).get(60, TimeUnit.SECONDS)
                server.initialized(InitializedParams())
                val methods =
                    editor.registrations
                        .remove()
                        .registrations
                        .map { it.method }
                assertEquals(listOf("workspace/didChangeWatchedFiles"), methods)
                assertEquals(course.toUri(), editor.changes.remove().root)
            }
        }
    }

    @Test
    fun reoffersRequestedMethodsAfterTheEditorRejectsRegistration() {
        val project = course()
        val folder = Files.createDirectory(sandbox.resolve("unregistered")).toRealPath()
        val editor = Editor(rejectInitialRegistration = true)
        val capabilities = authoringCapabilities(supportsVersionedEdits = true)
        val request = initialize(folder).apply { this.capabilities = capabilities }
        SargaClientComposition().use { clients ->
            SargaLanguageServer(clients, Runnable::run) { }.use { server ->
                server.connect(editor)
                server.initialize(request).get(60, TimeUnit.SECONDS)
                server.initialized(InitializedParams())
                val refused =
                    editor.registrations
                        .remove()
                        .registrations
                        .single()
                assertEquals("workspace/didChangeWatchedFiles", refused.method)
                val added = WorkspaceFolder(project.toUri().toString(), "Course")
                server.workspaceService.didChangeWorkspaceFolders(
                    DidChangeWorkspaceFoldersParams(WorkspaceFoldersChangeEvent(listOf(added), emptyList())),
                )
                val accepted =
                    editor.registrations
                        .remove()
                        .registrations
                        .associateBy { it.method }
                assertEquals(refused.id, accepted.getValue(refused.method).id)
                assertTrue("textDocument/completion" in accepted)
                assertTrue("textDocument/codeAction" in accepted)
                assertTrue(editor.unregistrations.isEmpty())
            }
        }
    }

    @ParameterizedTest(name = "initialized before repeated request: {0}")
    @ValueSource(booleans = [false, true])
    fun rejectsLateInitializationWithoutPublishingAnotherProject(initialized: Boolean) {
        val project = course()
        val editor = Editor()
        val request = initialize(project).apply { capabilities = authoringCapabilities(supportsVersionedEdits = true) }
        SargaClientComposition().use { clients ->
            SargaLanguageServer(clients, Runnable::run) { }.use { server ->
                server.connect(editor)
                if (initialized) server.initialize(request).join() else server.shutdown().join()
                val reason = assertThrows(CompletionException::class.java) { server.initialize(request).join() }
                val response = assertInstanceOf(ResponseErrorException::class.java, reason.cause)
                assertEquals(ResponseErrorCode.InvalidRequest.value, response.responseError.code)
                server.initialized(InitializedParams())
                val events = editor.changes.map { it.root }
                assertEquals(if (initialized) listOf(project.toUri()) else emptyList(), events)
            }
        }
    }

    private fun course(): Path = Path.of(checkNotNull(System.getenv("SARGA_PACKAGE_ARTEFACT_PROJECT"))).toRealPath()
}
