package aurora.dreamiverse.sarga.ide.adapter.languageserver

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineConversionSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineSourceFormat
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineSourceSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Range
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceSpan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import com.google.gson.Gson
import org.eclipse.lsp4j.DidCloseTextDocumentParams
import org.eclipse.lsp4j.DidOpenTextDocumentParams
import org.eclipse.lsp4j.InitializedParams
import org.eclipse.lsp4j.TextDocumentIdentifier
import org.eclipse.lsp4j.TextDocumentItem
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

@Timeout(90)
@EnabledIfEnvironmentVariable(named = "SARGA_PACKAGE_ARTEFACT_PROJECT", matches = ".+")
class EditorSelectionLanguageServerIntegrationTest {
    @TempDir
    lateinit var sandbox: Path

    @Test
    fun refusesPipelineSourceWithoutASavedLocalFile() {
        withCourse { server, target ->
            val source = pipelineSource()
            val expected = target.workspace
            for (resource in listOf(
                URI.create("untitled:/CoursePreview.yaml"),
                URI.create("file://remote/CoursePreview.yaml"),
            )) {
                val changed = withWireUri(source, "uri", resource)
                val menu = ActionContextSubject(workflow = ActionWorkflowSelection(pipelineSource = changed))
                denied("actions.pipeline-source", server.actionContext(ActionContextSelection(menu, expected)))
                denied("actions.pipeline-source", server.inspectPipelineSource(PipelineSourceQuery(expected, changed)))
                denied("actions.pipeline-source", server.validatePipelineSource(PipelineSourceQuery(expected, changed)))
            }
        }
    }

    @Test
    fun refusesAliasesAndDirectoriesInSavedPipelineSourceReads() {
        withCourse { server, _ ->
            val source = pipelineSource()
            val directory = sandbox.toRealPath()
            val saved = Files.copy(Path.of(source.uri), directory.resolve("course-preview.yaml"))
            val alias = Files.createSymbolicLink(directory.resolve("preview-link.yaml"), saved)
            val output = Files.createDirectory(directory.resolve("generated.yaml"))
            val workspace =
                value(
                    server.actionContext(
                        ActionContextSelection(
                            ActionContextSubject(
                                workflow = ActionWorkflowSelection(pipelineSource = source.copy(uri = saved.toUri())),
                            ),
                        ),
                    ),
                ).actions.first().candidates.single().workflow?.pipelineWorkspace
            for (file in listOf(alias, output, directory.resolve("missing.yaml"))) {
                val query = PipelineSourceQuery(checkNotNull(workspace), source.copy(uri = file.toUri()))
                denied("pipeline.source-changed", server.inspectPipelineSource(query))
                val selection = ActionContextSubject(workflow = ActionWorkflowSelection(pipelineSource = query.source))
                denied(
                    "pipeline.source-changed",
                    server.actionContext(ActionContextSelection(selection, query.workspace)),
                )
            }
            assertEquals(source.contentDigest, digest(saved))
        }
    }

    @Test
    fun allowsInspectingAValidSaveButRejectsANonUtf8SaveWithItsExactDigest() {
        withCourse { server, _ ->
            val file = Files.copy(Path.of(pipelineSource().uri), sandbox.toRealPath().resolve("course-preview.yaml"))
            val current = PipelineSourceSelection(file.toUri(), digest(file))
            val menu = ActionContextSubject(workflow = ActionWorkflowSelection(pipelineSource = current))
            val scope = value(server.actionContext(ActionContextSelection(menu)))
            val workspace =
                checkNotNull(
                    scope.actions
                        .first()
                        .candidates
                        .single()
                        .workflow
                        ?.pipelineWorkspace,
                )
            val inspect = PipelineSourceQuery(workspace, current)
            assertEquals(Files.readString(file), value(server.inspectPipelineSource(inspect)).text)
            Files.write(file, byteArrayOf(0xc3.toByte(), 0x28))
            denied("pipeline.source-changed", server.inspectPipelineSource(inspect))
            val malformed = inspect.copy(source = current.copy(contentDigest = digest(file)))
            denied("pipeline.source-format", server.inspectPipelineSource(malformed))
        }
    }

    @Test
    fun rejectsPipelineConversionDestinationsThatWouldOverwriteTheSourceOrWriteRemotely() {
        withCourse { server, target ->
            val source = pipelineSource()
            val output = Path.of(source.uri).resolveSibling("CoursePreview.sarga").toUri()
            val reviewed = PipelineConversionSelection(target.workspace, source, PipelineSourceFormat.SARGA, output)
            for (destination in listOf(source.uri, URI.create("vscode-remote://desktop/CoursePreview.sarga"))) {
                val request = withWireUri(reviewed, "output", destination)
                denied("pipeline.output", server.previewPipelineConversion(request))
            }
            assertEquals(source.contentDigest, digest(Path.of(source.uri)))
        }
    }

    @Test
    fun rejectsConflictingProjectViewSelectionsBeforeReadingReceipts() {
        withCourse { server, target ->
            val file = Path.of(target.workspace.root).resolve("course-package-preview.yaml")
            val scope = SourceSpan(file.toUri(), null, Range(0, Files.readString(file).length), digest(file))
            val query = ProjectViewQuery(target.workspace, target, source = scope)
            denied("project.view-filter", server.projectStoryboards(query))
            denied(
                "workspace.target",
                server.projectResults(query.copy(target = target.copy(target = "retired-review"))),
            )
            val prior = target.workspace.copy(revision = target.workspace.revision + 1)
            denied("workspace.revision", server.projectResults(query.copy(workspace = prior)))
            denied(
                "project.view-cursor",
                server.projectResults(query.copy(cursor = "expired-in-an-earlier-editor-session")),
            )
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "SARGA_PACKAGE_ARTEFACT_RECEIPT", matches = ".+")
    fun rejectsLostOwnersAndExpiredProjectRevisionsWhenOpeningSavedResults() {
        withCourse { server, target ->
            val receipt = packageReceipt(server, target).ref
            assertEquals(receipt, value(server.openArtefact(receipt)).ref)
            val staleTarget = target.copy(workspace = target.workspace.copy(revision = target.workspace.revision + 1))
            val retired = target.copy(target = "archive-course")
            denied("workspace.target", server.openArtefact(receipt.copy(target = null)))
            denied("workspace.target", server.openArtefact(receipt.copy(target = retired)))
            denied("workspace.revision", server.openArtefact(receipt.copy(target = staleTarget)))
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "SARGA_PACKAGE_ARTEFACT_RECEIPT", matches = ".+")
    fun rejectsAmbiguousEvidenceAndItsExpiredOwnerBeforeOfferingActions() {
        withCourse { server, target ->
            val receipt = packageReceipt(server, target).ref
            val exact = ActionEvidenceSelection(result = receipt)
            val malformed =
                listOf(
                    ActionEvidenceSelection() to "actions.evidence",
                    exact.copy(asset = receipt) to "actions.evidence",
                    exact.copy(result = receipt.copy(target = null)) to "actions.evidence",
                    exact.copy(
                        result = receipt.copy(target = target.copy(target = "old-course")),
                    ) to "workspace.target",
                )
            for ((evidence, code) in malformed) {
                denied(
                    code,
                    server.actionContext(
                        ActionContextSelection(ActionContextSubject(evidence = evidence), target.workspace),
                    ),
                )
            }
            val prior = target.workspace.copy(revision = target.workspace.revision + 1)
            denied(
                "actions.workspace-stale",
                server.actionContext(ActionContextSelection(ActionContextSubject(evidence = exact), prior)),
            )
        }
    }

    @Test
    fun acceptsTheCurrentOpenSourceAndRejectsRangesFromAnEarlierBufferVersion() {
        withCourse { server, target ->
            val source = Path.of(target.workspace.root).resolve("src/main/sarga/example/Course.sarga")
            val uri = source.toUri()
            val text = Files.readString(source)
            val version = 21
            val documents = server.textDocumentService
            documents.didOpen(
                DidOpenTextDocumentParams(TextDocumentItem(uri.toString(), "sarga-kotlin", version, text)),
            )
            val current = ActionContextSource(uri, version, Range(0, 0))
            val exact = ActionContextSelection(ActionContextSubject(source = current), target.workspace)
            for (changed in listOf(
                current.copy(range = null),
                current.copy(version = null),
                current.copy(version = version - 1),
                current.copy(
                    range =
                        Range(
                            text.length + 1,
                            text.length + 1,
                        ),
                ),
            )) {
                denied(
                    "actions.source-stale",
                    server.actionContext(exact.copy(subject = ActionContextSubject(source = changed))),
                )
            }
            val missingResource = exact.copy(subject = ActionContextSubject(source = current.copy(uri = null)))
            denied("actions.resource", server.actionContext(missingResource))
            val menu = value(server.actionContext(exact))
            assertEquals(version.toLong(), menu.scope.source?.revision)
            assertNotNull(menu.actions.singleOrNull { it.id == "build.owning-target" })
            documents.didClose(DidCloseTextDocumentParams(TextDocumentIdentifier(uri.toString())))
            denied("actions.source-stale", server.actionContext(exact))
            assertEquals(text, Files.readString(source))
        }
    }

    private fun withCourse(exercise: (TestServer, TargetRef) -> Unit) {
        val course = Path.of(checkNotNull(System.getenv("SARGA_PACKAGE_ARTEFACT_PROJECT"))).toRealPath()
        session { server, _ ->
            server.initialize(initialize(course)).get(60, TimeUnit.SECONDS)
            server.initialized(InitializedParams())
            val project = value(server.openProject(OpenProject(course.toUri())))
            exercise(server, project.targets.single { it.ref.target == "course" }.ref)
        }
    }

    private fun pipelineSource(): PipelineSourceSelection {
        val file =
            Path
                .of(checkNotNull(System.getenv("SARGA_PACKAGE_ARTEFACT_PROJECT")))
                .toRealPath()
                .resolve("course-package-preview.yaml")
        return PipelineSourceSelection(file.toUri(), digest(file))
    }

    private fun packageReceipt(
        server: TestServer,
        target: TargetRef,
    ): ArtefactView =
        value(server.artefacts(ArtefactQuery(target, null, null, null, limit = 100))).items.single {
            it.ref.receiptId == System.getenv("SARGA_PACKAGE_ARTEFACT_RECEIPT")
        }

    private fun digest(file: Path): String =
        HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file)))

    // Editor requests are deserialized and therefore do not pass through the Kotlin constructor checks.
    private inline fun <reified T> withWireUri(
        valid: T,
        key: String,
        uri: URI,
    ): T {
        val gson = Gson()
        val wire = gson.toJsonTree(valid).asJsonObject.apply { addProperty(key, uri.toASCIIString()) }
        return gson.fromJson(wire, T::class.java)
    }

    private fun <T> value(reply: CompletableFuture<WorkflowReply<T>>): T =
        reply.get(60, TimeUnit.SECONDS).let { checkNotNull(it.value) { it.diagnostics.joinToString { it.message } } }

    private fun denied(
        code: String,
        reply: CompletableFuture<out WorkflowReply<*>>,
    ) {
        val response = reply.get(60, TimeUnit.SECONDS)
        assertNull(response.value)
        assertEquals(code, response.diagnostics.single().code)
    }
}
