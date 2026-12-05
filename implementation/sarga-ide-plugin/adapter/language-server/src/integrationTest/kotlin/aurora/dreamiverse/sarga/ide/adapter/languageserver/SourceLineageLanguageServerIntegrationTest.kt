package aurora.dreamiverse.sarga.ide.adapter.languageserver

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineSourceRelation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Range
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceSpan
import org.eclipse.lsp4j.InitializedParams
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

@Timeout(SOURCE_LINEAGE_TEST_SECONDS)
@EnabledIfEnvironmentVariable(named = "SARGA_LSP_COURSE_SOURCE_LINEAGE_PROJECT", matches = ".+")
class SourceLineageLanguageServerIntegrationTest {
    @Test
    fun opensTheCourseSourceReceiptsAndReportsTheirExactProducingGraph() {
        val project = Path.of(checkNotNull(System.getenv("SARGA_LSP_COURSE_SOURCE_LINEAGE_PROJECT"))).toRealPath()
        val file = project.resolve("src/main/sarga/example/Course.sarga")
        session { server, editor ->
            await(server.initialize(initialize(project)))
            server.initialized(InitializedParams())
            val opened = checkNotNull(editor.changes.next().project)
            val target = opened.targets.single { it.ref.target == "course" }.ref
            val selected = ActionContextSelection(ActionContextSubject(resource = file.toUri()), opened.workspace)
            val menu = value(server.actionContext(selected))
            val results =
                menu.actions
                    .single { it.id == "results.source" }
                    .candidates
                    .single { it.target == target }
            val related =
                menu.actions.single { it.id == "pipeline.source-uses" }.candidates.single {
                    it.target ==
                        target
                }
            val query = checkNotNull(results.workflow?.sourceReceipts)
            val pinned = checkNotNull(query.source)
            assertEquals(file.toUri(), pinned.uri)
            assertTrue(pinned.contentDigest?.isNotEmpty() == true)

            val views = value(server.artefacts(query.copy(limit = 100))).items
            assertCourseReceipts(views, pinned)
            val pipelineQuery = checkNotNull(related.workflow?.sourcePipelines)
            val uses = value(server.sourcePipelines(pipelineQuery))
            val produced = uses.items.filter { it.relation == PipelineSourceRelation.PRODUCER }
            assertTrue(produced.isNotEmpty())
            assertEquals(views.map { it.ref.receiptId }.toSet(), produced.map { it.receipt?.receiptId }.toSet())
            assertTrue(produced.all { it.pipelineId == ":course-artefacts" && it.graphRevision?.isNotBlank() == true })
            assertTrue(produced.all { it.stageId == "descriptor" && it.target == target })

            val first = value(server.artefacts(query.copy(limit = 1)))
            val next = checkNotNull(first.next)
            val unrelated = savedSource(project.resolve("sarga.project.json"))
            val rejected = await(server.artefacts(query.copy(source = unrelated, cursor = next, limit = 1)))
            assertEquals("artefact.source-cursor", rejected.diagnostics.single().code)
            assertNull(rejected.value)
        }
    }

    private fun assertCourseReceipts(
        views: List<ArtefactView>,
        source: SourceSpan,
    ) {
        assertTrue(views.isNotEmpty())
        assertTrue(views.all { source.uri in it.sources })
        assertTrue(views.all { it.metadata["pipelineRef"] == ":course-artefacts" })
        views.forEach { assertNotNull(it.ref.receiptId) }
    }

    private fun savedSource(path: Path): SourceSpan {
        val bytes = Files.readAllBytes(path)
        val digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))
        return SourceSpan(path.toUri(), null, Range(0, bytes.decodeToString().length), digest)
    }

    private fun <T> await(reply: CompletableFuture<T>): T = reply.get(SOURCE_LINEAGE_RPC_SECONDS, TimeUnit.SECONDS)

    private fun <T> value(reply: CompletableFuture<WorkflowReply<T>>): T =
        await(reply).let { checkNotNull(it.value) { it.diagnostics.joinToString { diagnostic -> diagnostic.message } } }
}

private const val SOURCE_LINEAGE_TEST_SECONDS = 120L
private const val SOURCE_LINEAGE_RPC_SECONDS = 60L
