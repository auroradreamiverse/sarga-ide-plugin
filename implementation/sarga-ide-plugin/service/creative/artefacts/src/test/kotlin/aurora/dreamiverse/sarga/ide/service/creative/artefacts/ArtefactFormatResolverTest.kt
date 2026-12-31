package aurora.dreamiverse.sarga.ide.service.creative.artefacts

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactProducerSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactProjection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactProjectionQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildReceiptEvidence
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.LaunchArtefact
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Page
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Range
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkArtefactAccess
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceSpan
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
        val preview =
            ArtefactView(
                plan,
                mapOf("inspectionSchema" to "2", "format" to "plan"),
                listOf(plan),
                emptyList(),
                "render frame",
                true,
                emptyList(),
            )
        val result = resolver.interpret(preview, plan) as Result.Success
        assertEquals(plan, result.value.ref)
        assertEquals("plan", result.value.metadata["format"])
        assertTrue(result.value.entries.isEmpty())
        assertNull(result.value.representation)
        assertFalse(result.value.reconstructed)
        assertEquals(
            "artefact.metadata-only",
            result.value.diagnostics
                .single()
                .code,
        )
    }

    @Test
    fun `rejects content with a different output identity`() {
        val preview =
            ArtefactView(
                plan,
                mapOf("inspectionSchema" to "1"),
                emptyList(),
                emptyList(),
                "render frame",
                false,
                emptyList(),
            )
        assertEquals(Result.Success(preview), resolver.interpret(preview, plan))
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

    @Test
    fun sourceFiltersPreferExactBytesAndUseRecordedFallbackReferences() {
        val target = target()
        val source = SourceSpan(URI("file:///course/src/Arrival.sarga"), 1, Range(90, 110), "a".repeat(64))
        val output = plan.copy(target = target, source = source)
        val exact = ArtefactView(output, emptyMap(), emptyList(), emptyList(), null, false, emptyList())
        val newerBytes = exact.copy(ref = output.copy(source = source.copy(contentDigest = "b".repeat(64))))
        val unversioned = exact.copy(ref = output.copy(source = source.copy(contentDigest = null)))
        val differentUri = output.copy(source = source.copy(uri = URI("file:///course/src/Other.sarga")))
        val unrelated = exact.copy(ref = differentUri)
        val fromView = unrelated.copy(ref = differentUri.copy(source = null), sources = listOf(source.uri))
        val fromBuild =
            unrelated.copy(
                ref =
                    differentUri.copy(
                        buildEvidence =
                            BuildReceiptEvidence(
                                "map",
                                "unreal-editor",
                                1,
                                listOf(source.uri),
                                emptyList(),
                                false,
                            ),
                    ),
            )
        val query = ArtefactQuery(target, "plan", null, null, source = source)
        val candidates =
            Page(listOf(exact, newerBytes, unversioned, unrelated, fromView, fromBuild), null, "course-revision")

        assertEquals(
            listOf(exact, unversioned, fromView, fromBuild),
            (resolver.reviewPage(query, candidates) as Result.Success).value.items,
        )
        val withoutDigest = query.copy(source = source.copy(contentDigest = null))
        assertEquals(
            listOf(exact, newerBytes),
            (
                resolver.reviewPage(
                    withoutDigest,
                    candidates.copy(items = listOf(exact, newerBytes)),
                ) as Result.Success
            ).value.items,
        )
    }

    @Test
    fun continuesOnlyTheSourceRevisionThatRequestedTheReceiptPage() {
        val target = target()
        val source = SourceSpan(URI("file:///course/src/Arrival.sarga"), 1, Range(90, 110), "a".repeat(64))
        val output = plan.copy(target = target, source = source)
        val preview = ArtefactView(output, emptyMap(), emptyList(), emptyList(), null, false, emptyList())
        val projection = ArtefactProjection("nativeInventory", 1, "arrival-map", emptyList(), null)
        val missing = Result.failure(listOf(artefactDiagnostic("artefact.modified", "The receipt bytes changed.")))
        val provider =
            object : SdkArtefactAccess {
                override fun browse(query: ArtefactQuery): Result<Page<ArtefactView>> =
                    when (query.cursor) {
                        null -> Result.success(Page(listOf(preview), "sdk-page-two", "course-revision"))
                        "sdk-page-two" -> Result.success(Page(emptyList(), null, "course-revision"))
                        else -> missing
                    }

                override fun open(ref: ArtefactRef): Result<ArtefactView> = missing

                override fun project(query: ArtefactProjectionQuery): Result<ArtefactView> =
                    if (query.kind ==
                        projection.kind
                    ) {
                        Result.success(preview.copy(projection = projection))
                    } else {
                        missing
                    }
            }
        val service = ArtefactService(provider)
        val query = ArtefactQuery(target, "plan", null, null, source = source)
        val first = (service.browse(query) as Result.Success).value
        val page = requireNotNull(first.next)
        assertEquals(listOf(preview), first.items)
        assertTrue((service.browse(query.copy(cursor = page)) as Result.Success).value.items.isEmpty())
        for (invalid in listOf(
            query.copy(source = source.copy(revision = 2), cursor = page),
            query.copy(cursor = page.substringBeforeLast(":") + ":"),
        )) {
            val failure = assertInstanceOf(Result.Failure::class.java, service.browse(invalid))
            assertEquals("artefact.source-cursor", failure.diagnostics.single().code)
        }
        assertEquals(missing, service.browse(query.copy(source = null, cursor = "missing")))
        assertEquals(missing, service.open(output))
        assertEquals(missing, service.project(ArtefactProjectionQuery(output, "publicApi")))
        val requested = ArtefactProjectionQuery(output, projection.kind)
        assertEquals(projection, (service.project(requested) as Result.Success).value.projection)

        val unavailable = ArtefactService()
        listOf(unavailable.browse(query), unavailable.open(output), unavailable.project(requested)).forEach { result ->
            assertEquals(
                "artefact.sdk-unavailable",
                assertInstanceOf(Result.Failure::class.java, result).diagnostics.single().code,
            )
        }
    }

    private fun assertScopeFailure(result: Result<*>) {
        val problem = assertInstanceOf(Result.Failure::class.java, result).diagnostics.single()
        assertEquals("artefact.scope", problem.code)
    }

    @Test
    fun producerReceiptsKeepTheExactPipelineGraphAndChangedOutput() {
        val target = target()
        val ref = plan.copy(target = target, receiptId = "studio-scene")
        val pedigree =
            mapOf(
                "pipelineRef" to ":lotus-m1-studio-assets",
                "workflowGraphRevision" to "studio-r9",
                "stageId" to "studio",
                "availability" to "replaced",
            )
        val exact = ArtefactView(ref, pedigree, emptyList(), emptyList(), null, false, emptyList())
        val sameStep = exact.copy(metadata = pedigree + ("pipelineRef" to ":lotus-m1-ring"))
        val earlier = exact.copy(metadata = pedigree + ("workflowGraphRevision" to "studio-r8"))
        val sessionOnly = exact.copy(ref = ref.copy(receiptId = null))
        val page = Page(listOf(exact, sameStep, earlier, sessionOnly), "next", "receipt-r9")
        val scope = ArtefactProducerSelection(pipelineRef = ":lotus-m1-studio-assets", graphRevision = "studio-r9")
        val query = ArtefactQuery(target, null, null, null, stageId = "studio", selection = scope)
        assertEquals(Result.Success(page.copy(items = listOf(exact))), resolver.reviewPage(query, page))
        val cursor = SourceReceiptCursor(query).wrap("next")
        assertEquals("next", SourceReceiptCursor(query).unwrap(cursor))
        assertNull(SourceReceiptCursor(query.copy(selection = scope.copy(graphRevision = "studio-r8"))).unwrap(cursor))
    }

    @Test
    fun producerSourceRequiresAnExactDeclarationWhenMoreThanOneCanOwnTheFile() {
        val target = target()
        val source = SourceSpan(URI("file:///course/src/Band.sarga"), null, Range(90, 110), "a".repeat(64))
        val ref = plan.copy(target = target, receiptId = "band-render", source = source)
        val exact = ArtefactView(ref, emptyMap(), emptyList(), emptyList(), null, false, emptyList())
        val sibling = exact.copy(ref = ref.copy(source = source.copy(range = Range(180, 200))))
        val fileOnly = exact.copy(ref = ref.copy(source = null), sources = listOf(source.uri))
        val consumed = fileOnly.copy(metadata = mapOf("pipelineRef" to ":lotus-m1-studio-assets"))
        val scope = ArtefactProducerSelection(sourceSelector = ":band")
        val query = ArtefactQuery(target, null, null, null, source = source, selection = scope)
        val page = Page(listOf(exact, sibling, fileOnly, consumed), null, "receipt-r9")
        assertEquals(Result.Success(page.copy(items = listOf(exact))), resolver.reviewPage(query, page))
        val single = query.copy(selection = scope.copy(singleSourceDeclaration = true))
        assertEquals(Result.Success(page.copy(items = listOf(exact, fileOnly))), resolver.reviewPage(single, page))
    }

    @Test
    fun targetAndEntryShareTheInventoryButOnlyTheNamedEntryGetsItsLaunchablePackage() {
        val target = target()
        val launch =
            LaunchArtefact(listOf(":course-play"), listOf("client"), "development", "desktop", platform = "macos")
        val game = plan.copy(target = target, receiptId = "course-package", launch = launch)
        val exact = ArtefactView(game, emptyMap(), emptyList(), emptyList(), null, false, emptyList())
        val servant = launch.copy(entries = listOf(":serve"))
        val server = exact.copy(ref = game.copy(receiptId = "course-server", launch = servant))
        val map = exact.copy(ref = game.copy(receiptId = "course-map", launch = null))
        val page = Page(listOf(exact, server, map), null, "receipt-r9")
        val query = ArtefactQuery(target, null, null, null, selection = ArtefactProducerSelection())
        assertEquals(Result.Success(page), resolver.reviewPage(query, page))
        assertEquals(
            Result.Success(page.copy(items = listOf(exact))),
            resolver.reviewPage(query.copy(selection = ArtefactProducerSelection(entryId = ":course-play")), page),
        )
    }

    private fun target(): TargetRef {
        val workspace = WorkspaceRef("course", URI.create("file:///course/"), 1)
        return TargetRef(workspace, ":game", "client", "sarga", "course-graph", SourceDialect.KOTLIN)
    }
}
