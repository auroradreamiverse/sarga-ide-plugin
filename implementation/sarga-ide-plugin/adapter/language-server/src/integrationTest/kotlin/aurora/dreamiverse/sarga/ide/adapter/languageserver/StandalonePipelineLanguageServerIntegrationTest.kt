package aurora.dreamiverse.sarga.ide.adapter.languageserver

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineConversionSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineSourceFormat
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineSourceSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import org.eclipse.lsp4j.InitializedParams
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.APPEND
import java.security.MessageDigest
import java.util.HexFormat
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

@Timeout(STANDALONE_PIPELINE_SECONDS)
@EnabledIfEnvironmentVariable(named = "SARGA_REFERENCE_CHECKOUT", matches = ".+")
@EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
class StandalonePipelineLanguageServerIntegrationTest {
    @TempDir
    lateinit var sandbox: Path

    @Test
    fun inspectsTheSavedDefinitionInABareFolderAndShowsTheConversionPrerequisite() {
        val root = Files.createDirectory(sandbox.resolve("standalone")).toRealPath()
        val source = copyActingSource(root)
        session { server, _ ->
            await(server.initialize(initialize(root)))
            server.initialized(InitializedParams())
            val context = standalone(server, source)
            val query = sourceQuery(context)
            val view = value(server.inspectPipelineSource(query))
            assertEquals(source, view.source)
            assertEquals(Files.readString(Path.of(source.uri)), view.text)
            assertNull(context.scope.workspace)
            assertNull(context.scope.preferredTarget)
            val selection =
                PipelineConversionSelection(
                    query.workspace,
                    source,
                    PipelineSourceFormat.SARGA,
                    root.resolve("Preview.sarga").toUri(),
                )
            assertEquals("pipeline.project-required", failure(server.previewPipelineConversion(selection)))
            assertEquals(
                "pipeline.project-required",
                context.actions
                    .single { it.id == "pipeline.convert" }
                    .diagnostic
                    ?.code,
            )
            assertFalse(Files.exists(Path.of(selection.output)))
            Files.writeString(Path.of(source.uri), "\n# Revised saved definition\n", APPEND)
            assertEquals("pipeline.source-changed", failure(server.inspectPipelineSource(query)))
        }
    }

    @Test
    fun reviewsAndConvertsTheExactDefinitionWithoutAnExecutableTarget() {
        val starter = scaffoldAuthoringProject(sandbox)
        val root = Files.createDirectory(sandbox.resolve("definitions")).toRealPath()
        Files.copy(starter.resolve("sarga.build.json"), root.resolve("sarga.build.json"))
        val source = copyActingSource(root)
        session { server, editor ->
            await(server.initialize(initialize(root)))
            server.initialized(InitializedParams())
            assertEquals(
                root.toUri(),
                editor.changes
                    .next()
                    .project
                    ?.workspace
                    ?.root,
            )
            val context = standalone(server, source)
            val query = sourceQuery(context)
            assertEquals(root.toUri(), context.scope.workspace?.root)
            assertNull(context.scope.preferredTarget)
            verifyValidation(server, query, context)

            val output = root.resolve("ActingPreview.sarga")
            val selection =
                PipelineConversionSelection(query.workspace, source, PipelineSourceFormat.SARGA, output.toUri())
            val olderProject = query.workspace.copy(revision = query.workspace.revision + 1)
            assertEquals(
                "actions.workspace-stale",
                failure(server.previewPipelineConversion(selection.copy(workspace = olderProject))),
            )
            if (context.actions.single { it.id == "pipeline.convert" }.diagnostic != null) {
                assertEquals("pipeline.convert-unavailable", failure(server.previewPipelineConversion(selection)))
                assertFalse(Files.exists(output))
                assertEquals(source.contentDigest, digest(Path.of(source.uri)))
                return@session
            }
            val review = value(server.previewPipelineConversion(selection))
            assertEquals(selection, review.selection)
            assertEquals(selection.approvalFingerprint, review.approvalFingerprint)
            val grant =
                ActionGrant(
                    query.workspace,
                    PipelineConversionSelection.ACTION,
                    true,
                    review.approvalFingerprint,
                    "Convert the saved preview",
                )
            assertEquals(
                "pipeline.unapproved",
                failure(server.convertPipelineSource(Confirmed(review, grant.copy(trusted = false)))),
            )
            val moved = selection.copy(output = root.resolve("Other.sarga").toUri())
            val swapped = value(server.previewPipelineConversion(moved))
            assertEquals("pipeline.unapproved", failure(server.convertPipelineSource(Confirmed(swapped, grant))))
            assertFalse(Files.exists(output))
            assertFalse(Files.exists(Path.of(moved.output)))

            val converted = value(server.convertPipelineSource(Confirmed(review, grant)))
            assertEquals(output.toUri(), converted.uri)
            assertEquals(digest(output), converted.identity)
            assertEquals(PipelineSourceFormat.SARGA.id, converted.format)
            assertNull(converted.target)
            assertTrue(Files.readString(output).contains("example.acting.preview"))
            assertEquals(source.contentDigest, digest(Path.of(source.uri)))
            assertFalse(Files.exists(root.resolve("build/sarga/ide")))
            if (context.actions.single { it.id == "pipeline.validate" }.diagnostic == null) {
                verifySavedValidation(server, query, output)
            }

            Files.writeString(Path.of(source.uri), "\n", APPEND)
            assertEquals("pipeline.source-changed", failure(server.convertPipelineSource(Confirmed(review, grant))))
            assertEquals(converted.identity, digest(output))
        }
    }

    @Test
    fun refusesARecheckWhenAnOwnedDefinitionMovesToAnotherWorkspaceRevision() {
        val project = scaffoldAuthoringProject(sandbox).toRealPath()
        val source = copyActingSource(project)
        SargaClientComposition().use { clients ->
            SargaWorkspaceService(clients.project) {}.use { workspaces ->
                val old = (workspaces.open(project.toUri()) as Result.Success).value.workspace
                val scopes = PipelineSourceScopes(workspaces)
                val binding = (scopes.resolve(source, old) as Result.Success).value
                assertEquals(Result.success(Unit), scopes.recheck(binding, source))
                workspaces.remove(project.toUri())
                val opened = (workspaces.open(project.toUri()) as Result.Success).value.workspace
                assertEquals(old.root, opened.root)
                val replaced = scopes.recheck(binding, source) as Result.Failure
                assertEquals("actions.workspace-stale", replaced.diagnostics.single().code)
                val latest = (scopes.resolve(source, opened) as Result.Success).value
                assertEquals(Result.success(Unit), scopes.recheck(latest, source))
            }
        }
    }

    @ParameterizedTest(name = "rechecks the selected saved pipeline after it is {0}")
    @ValueSource(strings = ["edited", "deleted", "replaced by a symlink", "replaced by a directory"])
    fun rechecksTheSavedDefinitionAfterTheEditorChangesIt(input: String) {
        val root = sandbox.toRealPath()
        val source = copyActingSource(root)
        val path = Path.of(source.uri)
        val authored = Files.readAllBytes(path)
        SargaClientComposition().use { clients ->
            SargaWorkspaceService(clients.project) {}.use { workspaces ->
                val scopes = PipelineSourceScopes(workspaces)
                val binding = (scopes.resolve(source, null) as Result.Success).value
                when (input) {
                    "edited" -> {
                        Files.writeString(path, "\n# Save while validation is pending\n", APPEND)
                    }

                    "deleted" -> {
                        Files.delete(path)
                    }

                    "replaced by a symlink" -> {
                        val replacement = Files.move(path, path.resolveSibling("other-preview.yaml"))
                        Files.createSymbolicLink(path, replacement)
                    }

                    "replaced by a directory" -> {
                        Files.delete(path)
                        Files.createDirectory(path)
                    }
                }
                val expired = scopes.recheck(binding, source) as Result.Failure
                assertEquals("pipeline.source-changed", expired.diagnostics.single().code)
                Files.deleteIfExists(path)
                Files.write(path, authored)
                assertEquals(Result.success(Unit), scopes.recheck(binding, source))
            }
        }
    }

    @Test
    fun refusesOtherWorkspaceAndUnreadableSelectionsBeforeReviewingAConversion() {
        val template = scaffoldAuthoringProject(sandbox)
        val first = Files.createDirectory(sandbox.resolve("acting-studio")).toRealPath()
        val second = Files.createDirectory(sandbox.resolve("review-studio")).toRealPath()
        val identity = template.resolve("sarga.build.json")
        for (root in listOf(first, second)) {
            Files.copy(identity, root.resolve("sarga.build.json"))
        }
        val source = copyActingSource(first)
        val otherSource = copyActingSource(second)
        assertEquals(source.contentDigest, otherSource.contentDigest)

        session { server, editor ->
            await(server.initialize(initialize(first, second)))
            server.initialized(InitializedParams())
            assertEquals(
                setOf(first.toUri(), second.toUri()),
                List(2) {
                    editor.changes
                        .next()
                        .project
                        ?.workspace
                        ?.root
                }.toSet(),
            )
            val context = standalone(server, source)
            val actual = sourceQuery(context)
            val other = sourceQuery(standalone(server, otherSource))
            assertEquals(first.toUri(), actual.workspace.root)
            assertEquals(second.toUri(), other.workspace.root)
            val subject = ActionContextSubject(workflow = ActionWorkflowSelection(pipelineSource = source))
            val crossWorkspace = ActionContextSelection(subject, other.workspace)
            assertEquals("actions.workspace-stale", failure(server.actionContext(crossWorkspace)))
            val foreign = actual.copy(source = otherSource)
            assertEquals("actions.workspace-stale", failure(server.validatePipelineSource(foreign)))

            val sourcePath = Path.of(source.uri)
            val alias = Files.createSymbolicLink(first.resolve("alias.yaml"), sourcePath)
            val missing = first.resolve("missing.yaml")
            val candidates = listOf(alias, missing)
            for (candidate in candidates) {
                val changed = actual.copy(source = source.copy(uri = candidate.toUri()))
                assertEquals("pipeline.source-changed", failure(server.inspectPipelineSource(changed)))
            }
            val undecodable = Files.write(first.resolve("invalid-encoding.yaml"), byteArrayOf(0xC3.toByte(), 0x28))
            val invalid = PipelineSourceSelection(undecodable.toUri(), digest(undecodable))
            assertEquals("pipeline.source-format", failure(server.inspectPipelineSource(actual.copy(source = invalid))))

            val output = first.resolve("ActingPreview.sarga")
            val selection =
                PipelineConversionSelection(actual.workspace, source, PipelineSourceFormat.SARGA, output.toUri())
            if (context.actions.single { it.id == "pipeline.convert" }.diagnostic != null) {
                assertEquals("pipeline.convert-unavailable", failure(server.previewPipelineConversion(selection)))
                assertFalse(Files.exists(output))
                assertEquals(source.contentDigest, digest(Path.of(source.uri)))
                return@session
            }
            val review = value(server.previewPipelineConversion(selection))
            val grant =
                ActionGrant(
                    actual.workspace,
                    PipelineConversionSelection.ACTION,
                    true,
                    review.approvalFingerprint,
                    "Review the Acting Preview",
                )
            val staleSdk = review.copy(sdk = "another-sdk")
            assertEquals("pipeline.unapproved", failure(server.convertPipelineSource(Confirmed(staleSdk, grant))))
            assertFalse(Files.exists(output))
            assertEquals(source.contentDigest, digest(sourcePath))
        }
    }

    private fun standalone(
        server: TestServer,
        source: PipelineSourceSelection,
    ): ActionContextResult {
        val subject = ActionContextSubject(workflow = ActionWorkflowSelection(pipelineSource = source))
        return value(server.actionContext(ActionContextSelection(subject)))
    }

    private fun sourceQuery(context: ActionContextResult): PipelineSourceQuery {
        val selected =
            checkNotNull(
                context.actions
                    .single { it.id == "pipeline.open-definition" }
                    .candidates
                    .single()
                    .workflow,
            )
        return PipelineSourceQuery(checkNotNull(selected.pipelineWorkspace), checkNotNull(selected.pipelineSource))
    }

    private fun verifyValidation(
        server: TestServer,
        query: PipelineSourceQuery,
        context: ActionContextResult,
    ) {
        val action = context.actions.single { it.id == "pipeline.validate" }
        if (action.diagnostic == null) {
            assertTrue(value(server.validatePipelineSource(query)).none { it.severity == "error" })
        } else {
            assertEquals("sdk.unsupported", failure(server.validatePipelineSource(query)))
        }
    }

    private fun verifySavedValidation(
        server: TestServer,
        query: PipelineSourceQuery,
        output: Path,
    ) {
        val converted = PipelineSourceSelection(output.toUri(), digest(output))
        val malformed = Files.writeString(output.resolveSibling("invalid.yaml"), "schema_version: [\n")
        val invalid = PipelineSourceSelection(malformed.toUri(), digest(malformed))
        val before = inventory(output.parent)

        assertTrue(value(server.validatePipelineSource(query.copy(source = converted))).isEmpty())
        val failed = await(server.validatePipelineSource(query.copy(source = invalid)))
        assertNull(failed.value)
        val diagnostic = failed.diagnostics.single()
        assertEquals("sdk.command", diagnostic.code)
        assertTrue(diagnostic.message.contains("invalid.yaml"))
        assertTrue(diagnostic.message.contains("Invalid YAML"))
        assertEquals(
            "pipeline.source-changed",
            failure(
                server.validatePipelineSource(
                    query.copy(source = converted.copy(contentDigest = invalid.contentDigest)),
                ),
            ),
        )
        assertEquals(before, inventory(output.parent))
    }

    private fun inventory(root: Path): Map<Path, String?> =
        Files.walk(root).use { paths ->
            paths.toList().associate { path ->
                root.relativize(path) to
                    if (Files.isRegularFile(path)) digest(path) else null
            }
        }

    private fun copyActingSource(root: Path): PipelineSourceSelection {
        val reference = Path.of(checkNotNull(System.getenv("SARGA_REFERENCE_CHECKOUT")))
        val file =
            Files.copy(
                reference.resolve("examples/blender/acting/pipelines/preview.yaml"),
                root.resolve("preview.yaml"),
            )
        return PipelineSourceSelection(file.toUri(), digest(file))
    }

    private fun failure(response: CompletableFuture<out WorkflowReply<*>>): String {
        val reply = await(response)
        assertNull(reply.value)
        return reply.diagnostics.single().code
    }

    private fun <T> await(reply: CompletableFuture<T>): T = reply.get(STANDALONE_PIPELINE_RPC_SECONDS, TimeUnit.SECONDS)

    private fun <T> value(response: CompletableFuture<WorkflowReply<T>>): T =
        await(response).let {
            checkNotNull(it.value) {
                it.diagnostics.joinToString { diagnostic ->
                    diagnostic.message
                }
            }
        }
}

private fun digest(file: Path): String =
    HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file)))

private const val STANDALONE_PIPELINE_SECONDS = 180L
private const val STANDALONE_PIPELINE_RPC_SECONDS = 90L
