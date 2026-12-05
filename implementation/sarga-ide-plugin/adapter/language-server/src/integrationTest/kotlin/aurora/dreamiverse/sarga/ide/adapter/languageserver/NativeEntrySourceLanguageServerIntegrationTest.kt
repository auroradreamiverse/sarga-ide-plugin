package aurora.dreamiverse.sarga.ide.adapter.languageserver

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildAction
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Range
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import org.eclipse.lsp4j.DidChangeTextDocumentParams
import org.eclipse.lsp4j.DidOpenTextDocumentParams
import org.eclipse.lsp4j.InitializedParams
import org.eclipse.lsp4j.TextDocumentContentChangeEvent
import org.eclipse.lsp4j.TextDocumentItem
import org.eclipse.lsp4j.VersionedTextDocumentIdentifier
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

@Timeout(NATIVE_SOURCE_TEST_SECONDS)
@EnabledIfEnvironmentVariable(named = "SARGA_LSP_V9_COURSE_PROJECT", matches = ".+")
class NativeEntrySourceLanguageServerIntegrationTest {
    @Test
    fun bindsCourseRunAndDebugToTheSavedAuthoredPointBeforePackaging() {
        val project = Path.of(checkNotNull(System.getenv("SARGA_LSP_V9_COURSE_PROJECT"))).toRealPath()
        val path = project.resolve("src/main/sarga/example/Course.sarga")
        val source = Files.readString(path)
        val point = source.indexOf("val calls").also { check(it >= 0) } + "val ".length
        session { server, editor ->
            await(server.initialize(initialize(project)))
            server.initialized(InitializedParams())
            val opened = checkNotNull(editor.changes.next().project)
            val target = opened.targets.single { it.ref.target == "course" }.ref
            val documents = server.textDocumentService
            val document = TextDocumentItem(path.toUri().toString(), "sarga-kotlin", 1, source)
            documents.didOpen(DidOpenTextDocumentParams(document))
            editor.diagnostics.next()

            val sourceSelection = ActionContextSource(path.toUri(), 1, Range(point, point))
            val selection = ActionContextSelection(ActionContextSubject(source = sourceSelection), opened.workspace)
            val context = value(server.actionContext(selection))
            val run =
                context.actions
                    .single { it.id == "game.run" }
                    .candidates
                    .single()
            val debug =
                context.actions
                    .single { it.id == "game.debug" }
                    .candidates
                    .single()
            val built = value(server.buildActions(target)).single { it.id == "unreal-package-course" }
            assertNativeEntry(run, target, built, sourceSelection)
            assertNativeEntry(debug, target, built, sourceSelection)

            val savedSelection = ActionContextSelection(ActionContextSubject(resource = path.toUri()), opened.workspace)
            val saved =
                value(server.actionContext(savedSelection))
                    .actions
                    .single { it.id == "game.run" }
                    .candidates
                    .single()
            assertNotNull(saved.nativeEntryLocation?.contentDigest)
            assertNull(saved.nativeEntryLocation?.revision)

            val helper = path.resolveSibling("Support.sarga")
            val supporting = ActionContextSelection(ActionContextSubject(resource = helper.toUri()), opened.workspace)
            assertOwningBuildOnly(value(server.actionContext(supporting)), "supporting source")

            val changed = source.replace("class CoursePlan", "class ChangedPlan")
            check(changed != source)
            documents.didChange(
                DidChangeTextDocumentParams(
                    VersionedTextDocumentIdentifier(document.uri, 2),
                    listOf(TextDocumentContentChangeEvent(changed)),
                ),
            )
            editor.diagnostics.next()
            val modified = selection.copy(subject = ActionContextSubject(source = sourceSelection.copy(version = 2)))
            assertOwningBuildOnly(value(server.actionContext(modified)), "unsaved source")
            assertEquals(source, Files.readString(path))
        }
    }

    private fun assertNativeEntry(
        choice: ContextualActionCandidate,
        target: TargetRef,
        build: BuildAction,
        source: ActionContextSource,
    ) {
        assertEquals(target, choice.target)
        assertEquals(":course-play", choice.entryId)
        assertEquals("editor", choice.role)
        assertEquals(build, choice.buildAction)
        val location = checkNotNull(choice.nativeEntryLocation)
        assertEquals(source.uri, location.uri)
        assertEquals(source.range, location.range)
        assertEquals(source.version?.toLong(), location.revision)
    }

    private fun assertOwningBuildOnly(
        context: ActionContextResult,
        description: String,
    ) {
        assertTrue(context.actions.any { it.id == "build.owning-target" }, description)
        assertTrue(context.actions.none { it.id == "game.run" || it.id == "game.debug" }, description)
    }

    private fun <T> await(reply: CompletableFuture<T>): T = reply.get(NATIVE_SOURCE_RPC_SECONDS, TimeUnit.SECONDS)

    private fun <T> value(reply: CompletableFuture<WorkflowReply<T>>): T =
        await(reply).let { checkNotNull(it.value) { it.diagnostics.joinToString { diagnostic -> diagnostic.message } } }
}

private const val NATIVE_SOURCE_TEST_SECONDS = 120L
private const val NATIVE_SOURCE_RPC_SECONDS = 60L
