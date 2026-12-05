package aurora.dreamiverse.sarga.ide.adapter.languageserver

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineSourceFormat
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineSourceSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Range
import org.eclipse.lsp4j.DidChangeTextDocumentParams
import org.eclipse.lsp4j.DidChangeWatchedFilesParams
import org.eclipse.lsp4j.DidOpenTextDocumentParams
import org.eclipse.lsp4j.FileChangeType
import org.eclipse.lsp4j.FileEvent
import org.eclipse.lsp4j.InitializedParams
import org.eclipse.lsp4j.TextDocumentContentChangeEvent
import org.eclipse.lsp4j.TextDocumentItem
import org.eclipse.lsp4j.VersionedTextDocumentIdentifier
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.APPEND
import java.security.MessageDigest
import java.util.HexFormat
import java.util.concurrent.TimeUnit

@Timeout(CONTEXT_TIMEOUT)
class ActionContextLanguageServerIntegrationTest {
    @TempDir
    lateinit var sandbox: Path

    @Test
    fun limitsAnUnownedFolderToProjectCreationAndRejectsAnAmbiguousSubject() {
        val folder = Files.createDirectory(sandbox.resolve("gallery")).toRealPath()
        val document = Files.writeString(folder.resolve("notes.txt"), "lighting reference")
        session { server, _ ->
            server.initialize(initialize(folder)).get(CONTEXT_TIMEOUT, TimeUnit.SECONDS)
            server.initialized(InitializedParams())
            val root = ActionContextSelection(ActionContextSubject(resource = folder.toUri()))
            val choices = server.actionContext(root).get(CONTEXT_TIMEOUT, TimeUnit.SECONDS)
            assertEquals(listOf("project.new"), choices.value?.actions?.map(ContextualAction::id))
            assertNull(choices.value?.scope?.workspace)

            val file = root.copy(subject = ActionContextSubject(resource = document.toUri()))
            val unrelated = server.actionContext(file).get(CONTEXT_TIMEOUT, TimeUnit.SECONDS)
            assertTrue(
                unrelated.value
                    ?.actions
                    .orEmpty()
                    .isEmpty(),
            )

            val malformed = ActionContextSubject(folder.toUri(), ActionContextSource(document.toUri(), 1, Range(0, 0)))
            val refused = server.actionContext(root.copy(subject = malformed)).get(CONTEXT_TIMEOUT, TimeUnit.SECONDS)
            assertEquals("actions.subject", refused.diagnostics.single().code)
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
    fun pinsTheClickedSourceAndRejectsOldDocumentAndWorkspaceRevisions() {
        val project = scaffoldAuthoringProject(sandbox).toRealPath()
        val declaration = writeTargetDeclaration(project)
        val file = project.resolve("src/main/sarga/example/Main.sarga")
        val text = Files.readString(file)
        val resource = file.toUri()
        session { server, editor ->
            server.initialize(initialize(sandbox)).get(CONTEXT_TIMEOUT, TimeUnit.SECONDS)
            server.initialized(InitializedParams())
            val snapshot = checkNotNull(editor.changes.next().project)
            val target = snapshot.targets.single { it.ref.target == "main" }.ref
            val documents = server.textDocumentService
            documents.didOpen(DidOpenTextDocumentParams(TextDocumentItem(resource.toString(), "sarga-kotlin", 1, text)))
            editor.diagnostics.next()

            val source = ActionContextSource(resource, 1, Range(0, 0))
            val request = ActionContextSelection(ActionContextSubject(source = source), snapshot.workspace)
            val context = checkNotNull(server.actionContext(request).get(CONTEXT_TIMEOUT, TimeUnit.SECONDS).value)
            assertEquals(resource, context.scope.source?.uri)
            assertEquals(1L, context.scope.source?.revision)
            val build = context.actions.single { it.id == "build.owning-target" }
            assertTrue(build.candidates.isNotEmpty())
            assertTrue(build.candidates.all { it.target == target })
            assertTrue(context.actions.any { it.id == "source.definition" })
            assertTrue(context.actions.none { it.id.startsWith("game.") })
            assertFalse(Files.exists(project.resolve(".gradle")))

            documents.didChange(
                DidChangeTextDocumentParams(
                    VersionedTextDocumentIdentifier(resource.toString(), 2),
                    listOf(TextDocumentContentChangeEvent("$text\n")),
                ),
            )
            editor.diagnostics.next()
            val oldSource = server.actionContext(request).get(CONTEXT_TIMEOUT, TimeUnit.SECONDS)
            assertEquals("actions.source-stale", oldSource.diagnostics.single().code)
            Files.writeString(declaration, "\n", APPEND)
            val changed = FileEvent(declaration.toUri().toString(), FileChangeType.Changed)
            server.workspaceService.didChangeWatchedFiles(DidChangeWatchedFilesParams(listOf(changed)))
            assertEquals(
                snapshot.workspace.revision + 1,
                editor.changes
                    .next()
                    .project
                    ?.workspace
                    ?.revision,
            )

            val currentSource = source.copy(version = 2)
            val previousProject = request.copy(subject = ActionContextSubject(source = currentSource))
            val stale = server.actionContext(previousProject).get(CONTEXT_TIMEOUT, TimeUnit.SECONDS)
            assertEquals("actions.workspace-stale", stale.diagnostics.single().code)
            assertNull(stale.value)
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "SARGA_REFERENCE_CHECKOUT", matches = ".+")
    @EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
    fun offersInstalledStandaloneActionsForTheExactSavedActingPreview() {
        val folder = Files.createDirectory(sandbox.resolve("standalone")).toRealPath()
        val reference = Path.of(checkNotNull(System.getenv("SARGA_REFERENCE_CHECKOUT")))
        val definition = reference.resolve("examples/blender/acting/pipelines/preview.yaml")
        val local = Files.copy(definition, folder.resolve("preview.yaml"))
        val digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(local)))
        val source = PipelineSourceSelection(local.toUri(), digest)
        val query =
            ActionContextSelection(ActionContextSubject(workflow = ActionWorkflowSelection(pipelineSource = source)))
        session { server, _ ->
            server.initialize(initialize(folder)).get(CONTEXT_TIMEOUT, TimeUnit.SECONDS)
            server.initialized(InitializedParams())
            val opened = server.actionContext(query).get(CONTEXT_TIMEOUT, TimeUnit.SECONDS)
            val context = checkNotNull(opened.value)
            assertNull(context.scope.preferredTarget)
            assertEquals(
                source,
                context.actions
                    .first()
                    .candidates
                    .single()
                    .workflow
                    ?.pipelineSource,
            )
            val convert = context.actions.single { it.id == "pipeline.convert" }
            assertEquals("pipeline.project-required", convert.diagnostic?.code)
            assertEquals(PipelineSourceFormat.entries, convert.candidates.map { it.workflow?.pipelineFormat })
            assertFalse(Files.exists(folder.resolve("build")))

            Files.writeString(local, "\n# Updated locally", APPEND)
            val old = server.actionContext(query).get(CONTEXT_TIMEOUT, TimeUnit.SECONDS)
            assertEquals("pipeline.source-changed", old.diagnostics.single().code)
        }
    }

    private fun writeTargetDeclaration(project: Path): Path =
        Files.writeString(
            project.resolve("sarga.project.json"),
            """
            {
              "schemaVersion": 1,
              "projects": [{"projectPath":":","directory":""}],
              "targets": [{
                "id": ":main",
                "kind": "MODEL",
                "providerClass": "example.MainModel",
                "sourceRoots": [{"id":"main","sargaRoot":"src/main/sarga","kotlinRoot":"src/main/kotlin"}]
              }]
            }
            """.trimIndent(),
        )
}

private const val CONTEXT_TIMEOUT = 60L
