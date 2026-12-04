package aurora.dreamiverse.sarga.ide.service.creative.artefacts

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Page
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.net.URI

class ArtefactFormatResolverTest {
    private val plan = ArtefactRef(URI("file:///project/build/shot.plan"), "plan", "saved", null, "produce-plan", null)
    private val resolver = ArtefactFormatResolver()

    @Test
    fun `preserves the receipt and hides the structured content for an unknown schema`() {
        val preview = ArtefactView(plan, mapOf("inspectionSchema" to "2", "format" to "plan"),
            listOf(plan), emptyList(), "render frame", true, emptyList())
        val result = resolver.interpret(preview, plan) as Result.Success
        assertEquals(plan, result.value.ref)
        assertEquals("plan", result.value.metadata["format"])
        assertTrue(result.value.entries.isEmpty())
        assertNull(result.value.representation)
        assertFalse(result.value.reconstructed)
        assertEquals("artefact.metadata-only", result.value.diagnostics.single().code)
    }

    @Test
    fun `rejects content with a different output identity`() {
        val preview = ArtefactView(plan, mapOf("inspectionSchema" to "1"),
            emptyList(), emptyList(), "render frame", false, emptyList())
        val result = resolver.interpret(preview, plan.copy(identity = "changed")) as Result.Failure
        assertEquals("artefact.identity", result.diagnostics.single().code)
    }

    @Test
    fun preservesOnlySummariesAndContinuationForTheSelectedNativeReceipts() {
        val target = target()
        val built = plan.copy(target = target, producer = "ide-build", nativeOperationId = "native-build")
        val preview =
            ArtefactView(
                built,
                mapOf("inspectionSchema" to "1"),
                listOf(plan),
                emptyList(),
                "render frame",
                true,
                emptyList(),
            )
        val page = Page(listOf(preview), "next-output", "course-revision")
        val query = ArtefactQuery(target, "plan", "native-build", null)
        val scoped = (resolver.reviewPage(query, page) as Result.Success).value
        assertEquals(page.next, scoped.next)
        assertEquals(page.revision, scoped.revision)
        val summary = scoped.items.single()
        assertEquals(built, summary.ref)
        assertEquals(preview.metadata, summary.metadata)
        assertTrue(summary.entries.isEmpty())
        assertNull(summary.representation)
        assertFalse(summary.reconstructed)
        assertEquals(Result.Success(scoped), resolver.reviewPage(query.copy(producer = "ide-build"), page))
        assertEquals(Result.Success(scoped), resolver.reviewPage(query.copy(format = null, producer = null), page))
    }

    @Test
    fun refusesPagesWithMissingRevisionsOrReceiptsOutsideTheExactFilters() {
        val target = target()
        val ref = plan.copy(target = target, nativeOperationId = "native-build")
        val metadata =
            mapOf(
                "operationId" to "native-build",
                "producerId" to "unreal",
                "stageId" to "map",
                "variantId" to "editor",
                "toolchainId" to "unreal-editor",
            )
        val query =
            ArtefactQuery(
                target,
                "plan",
                "native-build",
                null,
                operationId = "native-build",
                producerId = "unreal",
                stageId = "map",
                variantId = "editor",
                toolchainId = "unreal-editor",
            )
        val selected = ArtefactView(ref, metadata, emptyList(), emptyList(), null, false, emptyList())
        val page = Page(listOf(selected), null, "course-revision")
        assertEquals(Result.Success(page), resolver.reviewPage(query, page))

        assertScopeFailure(resolver.reviewPage(query, page.copy(revision = "")))
        assertScopeFailure(resolver.reviewPage(query.copy(target = target.copy(target = "preview")), page))
        assertScopeFailure(resolver.reviewPage(query.copy(format = "sarga-unreal-map"), page))
        assertScopeFailure(resolver.reviewPage(query.copy(producer = "different-operation"), page))
        for (key in metadata.keys) {
            val wrong = selected.copy(metadata = metadata + (key to "earlier-build"))
            assertScopeFailure(resolver.reviewPage(query, page.copy(items = listOf(selected, wrong))))
        }
    }

    private fun assertScopeFailure(result: Result<*>) {
        val problem = assertInstanceOf(Result.Failure::class.java, result).diagnostics.single()
        assertEquals("artefact.scope", problem.code)
    }

    private fun target(): TargetRef {
        val workspace = WorkspaceRef("course", URI.create("file:///course/"), 1)
        return TargetRef(workspace, ":game", "client", "sarga", "course-graph", SourceDialect.KOTLIN)
    }
}
