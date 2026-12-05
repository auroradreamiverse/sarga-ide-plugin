package aurora.dreamiverse.sarga.ide.adapter.languageserver

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineConversionSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineSourceFormat
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineSourceSelection
import org.eclipse.lsp4j.InitializedParams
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
        session { server, _ ->
            await(server.initialize(initialize(root)))
            server.initialized(InitializedParams())
            val context = standalone(server, source)
            val query = sourceQuery(context)
            assertEquals(root.toUri(), context.scope.workspace?.root)
            assertNull(context.scope.preferredTarget)
            verifyValidation(server, query, context)

            val output = root.resolve("ActingPreview.sarga")
            val selection =
                PipelineConversionSelection(query.workspace, source, PipelineSourceFormat.SARGA, output.toUri())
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
