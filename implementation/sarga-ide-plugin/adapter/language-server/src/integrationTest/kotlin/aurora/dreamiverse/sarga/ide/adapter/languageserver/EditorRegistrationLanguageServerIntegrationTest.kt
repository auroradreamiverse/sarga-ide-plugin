package aurora.dreamiverse.sarga.ide.adapter.languageserver

import org.eclipse.lsp4j.CallHierarchyCapabilities
import org.eclipse.lsp4j.CodeActionResolveSupportCapabilities
import org.eclipse.lsp4j.DidChangeWorkspaceFoldersParams
import org.eclipse.lsp4j.InitializedParams
import org.eclipse.lsp4j.SymbolCapabilities
import org.eclipse.lsp4j.TypeHierarchyCapabilities
import org.eclipse.lsp4j.WorkspaceFolder
import org.eclipse.lsp4j.WorkspaceFoldersChangeEvent
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import java.nio.file.Files
import java.nio.file.Path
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

    private fun course(): Path = Path.of(checkNotNull(System.getenv("SARGA_PACKAGE_ARTEFACT_PROJECT"))).toRealPath()
}
