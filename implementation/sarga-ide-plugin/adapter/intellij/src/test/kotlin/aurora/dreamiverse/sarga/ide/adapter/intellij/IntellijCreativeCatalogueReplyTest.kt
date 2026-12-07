package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.AssetProvenance
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.AssetReceiptLink
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.AssetView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Page
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineEntry
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineSourceRelation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Range
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourcePipelineUse
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceSpan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import com.google.gson.JsonElement
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.wm.ToolWindow
import com.intellij.ui.treeStructure.Tree
import com.intellij.util.ui.UIUtil
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import javax.swing.tree.DefaultMutableTreeNode

internal class IntellijCreativeCatalogueReplyTest : IntellijNativeReplyTestCase() {
    private val controls get() = project.service<IntellijCreativeViews>()
    private val workspace = WorkspaceRef("course", URI("file:///course/"), 9)
    private val target = TargetRef(workspace, ":course", "course", "sdk", "graph-r9", SourceDialect.KOTLIN)
    private val definition = ref("course-artefacts.yaml", "pipeline-definition", null)
    private val pipeline =
        PipelineEntry(":course-artefacts", "Course Artefacts", "1", "project", true, definition, "pipeline-r9")
    private val selected = PipelineRequest(target, definition, null, emptyList(), null, null, pipeline)
    private val source = SourceSpan(definition.uri, 1, Range(0, 83), "sha256-authored-pipeline")
    private val locate = IntellijSourcePipelineQuery(target, source)
    private val adopted = ref("beacon.uasset", "unreal.asset", "beacon-import")
    private val asset = AssetView(adopted, emptyList(), emptyList(), emptyList(), emptyList(), emptyList())
    private val changed = Diagnostic("CATALOGUE_CHANGED", "error", "Reopen the provider inventory.", null, null, null)

    fun testPipelineResultsRequireTheExactRegistrationAndGraphBeforeQueryingReceipts() {
        val invalid =
            listOf(
                selected.copy(registration = null) to "Select the registered Sarga pipeline.",
                selected.copy(pipeline = definition.copy(identity = "changed")) to
                    "Select the registered pipeline definition again.",
                selected.copy(stageId = "import") to "Select the stage from its recorded pipeline graph.",
                selected.copy(stageId = "import", graphRevision = "") to
                    "Select the stage from its recorded pipeline graph.",
                selected.copy(stageId = "import", graphRevision = "  ") to
                    "Select the stage from its recorded pipeline graph.",
            )
        for ((request, issue) in invalid) {
            assertEquals(issue, failure { controls.pipelineResults(request) })
        }
    }

    fun testWholePipelineResultsReportMissingGraphAndOutputEvidenceWithoutFillingItIn() =
        withEvidenceWindow { window ->
            val stage = output("import-stage", "import", "mesh")
            val old = output("older-import", "import", "mesh", "graph-r8")
            val missingGraph =
                output("missing-graph", "cook", "package").copy(
                    metadata =
                        mapOf("pipelineRef" to pipeline.id),
                )
            val missingOutput = output("missing-output", "package", null)
            val unrelated =
                output("unrelated", "import", "mesh").let {
                    it.copy(
                        metadata =
                            it.metadata + ("pipelineRef" to ":other"),
                    )
                }
            val foreign = stage.copy(ref = stage.ref.copy(target = target.copy(target = "server")))
            val receiptless = stage.copy(ref = stage.ref.copy(receiptId = null, identity = "unretained"))
            artefacts(null, listOf(stage, old, missingGraph, missingOutput, unrelated, foreign, receiptless))
            interact { controls.pipelineResults(selected) }
            val title = "Results for Course Artefacts"
            val notes = evidenceText(window, title)
            assertTrue(notes.contains("Showing recorded graph revisions."))
            assertTrue(notes.contains("Some pipeline receipts do not report a graph revision."))
            assertTrue(notes.contains("Some pipeline receipts do not report a producing stage or output ID."))
            assertEquals(listOf(stage.ref, old.ref, missingGraph.ref, missingOutput.ref).toSet(), resultRefs(window))
        }

    fun testStageResultsExcludeUnmatchedTypeOwnerStageGraphAndPipeline() =
        withEvidenceWindow { window ->
            val correct = output("current", "import", "mesh")
            val others =
                listOf(
                    output("older", "import", "mesh", "graph-r8"),
                    output("cook", "cook", "mesh"),
                    output("another-provider", "import", "mesh").copy(
                        metadata =
                            correct.metadata + ("pipelineRef" to ":another"),
                    ),
                    output(
                        "other-owner",
                        "import",
                        "mesh",
                    ).let { it.copy(ref = it.ref.copy(target = target.copy(module = ":tools"))) },
                    output("no-receipt", "import", "mesh").let { it.copy(ref = it.ref.copy(receiptId = null)) },
                    output(
                        "no-graph",
                        "import",
                        "mesh",
                    ).let { it.copy(metadata = it.metadata - "workflowGraphRevision") },
                )
            artefacts("import", listOf(correct) + others)
            interact { controls.pipelineResults(selected.copy(stageId = "import", graphRevision = "graph-r9")) }
            val title = "Results for import"
            assertEquals(setOf(correct.ref), resultRefs(window))
            assertTrue(evidenceText(window, title).contains("Selected graph · graph-r9"))
            assertTrue(evidenceText(window, title).contains("Some pipeline receipts do not report a graph revision."))
        }

    fun testPipelineSelectionWithNoMatchingLineageExplainsTheExactGraphAndStage() =
        withEvidenceWindow { window ->
            artefacts("cook", listOf(output("old-cook", "cook", "package", "graph-r8")))
            interact { controls.pipelineResults(selected.copy(stageId = "cook", graphRevision = "graph-r9")) }
            val notes = evidenceText(window, "Results for cook")
            assertTrue(notes.contains("Selected graph · graph-r9"))
            assertTrue(notes.contains("Sarga returned no saved receipt lineage for this pipeline selection."))
            assertEmpty(resultRefs(window))
        }

    fun testSourceUsePaginationDeduplicatesRelationshipEvidenceAndPreservesDirectReceiptIdentity() =
        withEvidenceWindow { window ->
            val imported = output("import-1", "import", "mesh")
            val produced =
                SourcePipelineUse(
                    pipeline.id,
                    target,
                    PipelineSourceRelation.PRODUCER,
                    "graph-r9",
                    "import",
                    imported.ref,
                )
            val consumer =
                SourcePipelineUse(pipeline.id, target, PipelineSourceRelation.CONSUMER, "graph-r9", "package")
            val definition = SourcePipelineUse(pipeline.id, target, PipelineSourceRelation.DEFINITION)
            sources(null, listOf(definition, produced), "later", listOf(changed))
            sources("later", listOf(produced, consumer), null, listOf(changed))
            nativeReply("artefact", imported) { assertEquals(imported.ref, decode<ArtefactRef>(it)) }
            select("Pipelines for This Source") { options ->
                assertEquals(
                    listOf(
                        ":course-artefacts · definition",
                        ":course-artefacts · producer · import · graph-r9",
                        ":course-artefacts · consumer · package · graph-r9",
                    ),
                    options,
                )
                options[1]
            }
            interact { controls.contextual(IntellijCreativeAction.PIPELINE_SOURCE_USES, choice(sourceQuery = locate)) }
            assertEquals("Results for :course-artefacts", window.contentManager.selectedContent?.displayName)
            assertEquals(setOf(imported.ref), resultRefs(window))
        }

    fun testRepeatedSourceUsesDoNotPresentOrDispatchAnIncompleteCatalogue() {
        val definition = SourcePipelineUse(pipeline.id, target, PipelineSourceRelation.DEFINITION)
        sources(null, listOf(definition), "next")
        sources("next", listOf(definition), "again")
        sources("again", emptyList(), "next")
        assertEquals(
            "Sarga repeated a source pipeline page.",
            failure { controls.contextual(IntellijCreativeAction.PIPELINE_SOURCE_USES, choice(sourceQuery = locate)) },
        )
    }

    fun testSourcePipelineDiscoveryUsesOnlyTheDeclaredRegistrationAcrossProviderPages() =
        withEvidenceWindow { window ->
            val relationship = SourcePipelineUse(pipeline.id, target, PipelineSourceRelation.DEFINITION)
            val other = pipeline.copy(id = ":other", name = "Other Pipeline")
            val noRef = pipeline.copy(ref = null)
            sources(null, listOf(relationship), null)
            nativeReply(
                "pipelines",
                Page(listOf(noRef, other), "page-2", "pipeline-list-r9"),
            ) { verifyPipelineQuery(null, it) }
            nativeReply(
                "pipelines",
                Page(listOf(pipeline), null, "pipeline-list-r9"),
            ) { verifyPipelineQuery("page-2", it) }
            select("Pipelines for This Source") { it.single() }
            val prompts = mutableListOf<String>()
            withReview({ note ->
                prompts += note
                if (note.startsWith("Discover")) Messages.YES else Messages.NO
            }) {
                interact {
                    controls.contextual(
                        IntellijCreativeAction.PIPELINE_SOURCE_USES,
                        choice(sourceQuery = locate),
                    )
                }
            }
            assertEquals(
                listOf("Discover the SDK pipelines for course?", "Open Course Artefacts at ${definition.identity}?"),
                prompts,
            )
            val note = evidenceText(window, "Sarga Source Pipeline Uses")
            assertTrue(note.contains(source.uri.toString()))
            assertTrue(note.contains(":course-artefacts · definition"))
        }

    fun testDistinctMissingAndConflictingPipelinePagesAreRejectedBeforeInspection() {
        val relationship = SourcePipelineUse(pipeline.id, target, PipelineSourceRelation.DEFINITION)
        val cases =
            listOf(
                listOf(Page(listOf(pipeline.copy(ref = null)), null, "r9")) to
                    "The current SDK cannot find the asset’s declared pipeline.",
                listOf(Page(listOf(pipeline.copy(id = ":foreign")), null, "r9")) to
                    "The current SDK cannot find the asset’s declared pipeline.",
                listOf(Page(listOf(pipeline, pipeline.copy(revision = "r8")), null, "r9")) to
                    "The current SDK cannot find the asset’s declared pipeline.",
                listOf(Page(listOf(pipeline), "next", "r9"), Page(emptyList(), null, "r10")) to
                    "The Sarga catalogue changed. Open the selection again.",
                listOf(Page(listOf(pipeline), "next", "r9"), Page(emptyList(), "next", "r9")) to
                    "The Sarga provider repeated a catalogue cursor.",
            )
        withEvidenceWindow {
            for ((pages, message) in cases) {
                sources(null, listOf(relationship), null)
                var cursor: String? = null
                for (page in pages) {
                    val requested = cursor
                    nativeReply("pipelines", page) { verifyPipelineQuery(requested, it) }
                    cursor = page.next
                }
                select("Pipelines for This Source") { it.single() }
                val result =
                    withReview({ prompt ->
                        assertTrue(prompt.startsWith("Discover the SDK pipelines"))
                        Messages.YES
                    }) {
                        failure {
                            controls.contextual(
                                IntellijCreativeAction.PIPELINE_SOURCE_USES,
                                choice(sourceQuery = locate),
                            )
                        }
                    }
                assertEquals(message, result)
            }
        }
    }

    fun testWrongAssetReceiptIsRejectedBeforeEveryContextualAssetAction() {
        val exact = choice(artefact = adopted)
        val actions =
            listOf(
                IntellijCreativeAction.ASSET_INSPECT,
                IntellijCreativeAction.ASSET_DEPENDENCIES,
                IntellijCreativeAction.ASSET_SOURCE,
                IntellijCreativeAction.ASSET_PREVIEW,
                IntellijCreativeAction.ASSET_NATIVE,
                IntellijCreativeAction.ASSET_IMPORT,
                IntellijCreativeAction.ASSET_REIMPORT,
                IntellijCreativeAction.ASSET_CONVERT,
            )
        for (action in actions) {
            nativeReply("asset", asset.copy(asset = adopted.copy(identity = "replacement-beacon"))) {
                assertEquals(adopted, decode<ArtefactRef>(it))
            }
            assertEquals(
                action.id,
                "The asset receipt changed. Open the current asset again.",
                failure {
                    controls.contextual(action, exact)
                },
            )
        }
    }

    fun testContextualAssetPreservesIncompleteDependencyAndVariantInventoryForReview() =
        withEvidenceWindow { window ->
            val imported = ref("beacon.fbx", "interchange.fbx", "blender-beacon")
            val view =
                asset.copy(
                    dependencies = listOf(imported),
                    metadata = mapOf("name" to "Beacon"),
                    settings = mapOf("collision" to "complex"),
                    provenance =
                        AssetProvenance(
                            listOf(definition.uri),
                            listOf(":course-artefacts"),
                            listOf(AssetReceiptLink("source-texture", null, "missing")),
                            listOf(AssetReceiptLink("prior-cook", "sha256-saved", "current")),
                            false,
                            false,
                        ),
                )
            for ((action, title) in listOf(
                IntellijCreativeAction.ASSET_INSPECT to "Sarga Asset",
                IntellijCreativeAction.ASSET_DEPENDENCIES to "Sarga Asset Dependencies",
            )) {
                nativeReply("asset", view) { assertEquals(adopted, decode<ArtefactRef>(it)) }
                interact { controls.contextual(action, choice(artefact = adopted)) }
                val report = evidenceText(window, title)
                assertTrue(report.contains(adopted.identity))
                assertTrue(report.contains(imported.identity))
                assertTrue(report.contains("Workflow · :course-artefacts"))
                assertTrue(report.contains("Input · source-texture · missing"))
                assertTrue(report.contains("Derived output · prior-cook · current · sha256-saved"))
                assertTrue(report.contains("Some dependency revisions are unavailable."))
                assertTrue(report.contains("The SDK returned a partial derived output inventory."))
            }
        }

    fun testAssetPreviewAcceptsOneLocalImageAndOmitsRemoteOrForeignAuthorityPreviewLinks() =
        withLocalFiles("beacon-uv") { files ->
            withEvidenceWindow { window ->
                val expected = files.single()
                val relevant =
                    listOf(
                        adopted.copy(uri = URI("https://course.invalid/beacon.png")),
                        adopted.copy(uri = URI("file://remote/course/beacon.png")),
                        adopted.copy(uri = expected.toUri()),
                    )
                nativeReply("asset", asset.copy(previews = relevant)) { assertEquals(adopted, decode<ArtefactRef>(it)) }
                interact { controls.contextual(IntellijCreativeAction.ASSET_PREVIEW, choice(artefact = adopted)) }
                assertTrue(evidenceText(window, "Sarga Asset Preview").contains(adopted.identity))
                assertTrue(FileEditorManager.getInstance(project).openFiles.any { it.path == expected.toString() })
            }
        }

    fun testAssetSourceAndPreviewPickersRespectTheSelectedExactLocalFile() =
        withLocalFiles("beacon-authoring", "beacon-bake") { files ->
            withEvidenceWindow {
                val second = files.last().toUri()
                val view =
                    asset.copy(
                        previews = files.map { adopted.copy(uri = it.toUri()) },
                        provenance =
                            AssetProvenance(
                                files.map(Path::toUri),
                                emptyList(),
                                emptyList(),
                                emptyList(),
                                true,
                                true,
                            ),
                    )
                val actions =
                    listOf(
                        IntellijCreativeAction.ASSET_SOURCE to "Sarga Asset Source",
                        IntellijCreativeAction.ASSET_PREVIEW to "Sarga Asset Previews",
                    )
                for ((action, picker) in actions) {
                    nativeReply("asset", view) { assertEquals(adopted, decode<ArtefactRef>(it)) }
                    select(picker) { options ->
                        assertEquals(2, options.size)
                        options.single { it.endsWith(second.toString()) }
                    }
                    interact { controls.contextual(action, choice(artefact = adopted)) }
                    val opened = FileEditorManager.getInstance(project).openFiles
                    assertTrue(opened.any { it.path == files.last().toString() })
                    assertFalse(opened.any { it.path == files.first().toString() })
                }
            }
        }

    fun testContextualPipelineActionsRequireTheSelectionLevelTheyAdvertise() {
        val missing = choice().copy(target = null)
        val cases =
            listOf(
                IntellijCreativeAction.PIPELINE_INSPECT to "Select a saved pipeline definition.",
                IntellijCreativeAction.PIPELINE_VALIDATE to "Select a saved pipeline definition.",
                IntellijCreativeAction.PIPELINE_CONVERT to "Select a saved pipeline definition.",
                IntellijCreativeAction.PIPELINE_VIEW to "Select the Sarga pipeline target.",
                IntellijCreativeAction.PIPELINE_RUN to "Select the Sarga pipeline target.",
                IntellijCreativeAction.PIPELINE_STAGE to "Select the Sarga pipeline target.",
                IntellijCreativeAction.PIPELINE_SOURCE_USES to "Select the producing or consuming source.",
                IntellijCreativeAction.ASSET_BROWSE to "Select the Sarga asset target.",
                IntellijCreativeAction.ASSET_SOURCE to "Select an exact saved Sarga asset.",
                IntellijCreativeAction.ASSET_PREVIEW to "Select an exact saved Sarga asset.",
            )
        for ((action, reason) in cases) {
            assertEquals(action.id, reason, failure { controls.contextual(action, missing) })
        }
        assertEquals(
            "Select a stage in the resolved pipeline graph.",
            failure { controls.contextual(IntellijCreativeAction.PIPELINE_STAGE, choice()) },
        )
    }

    fun testAnSdkDiagnosticStopsAnOtherwiseWellFormedAssetActionBeforeTheReceiptIsRead() {
        for (action in listOf(
            IntellijCreativeAction.ASSET_INSPECT,
            IntellijCreativeAction.ASSET_SOURCE,
            IntellijCreativeAction.ASSET_PREVIEW,
            IntellijCreativeAction.ASSET_NATIVE,
            IntellijCreativeAction.ASSET_REIMPORT,
        )) {
            assertEquals(
                action.id,
                changed.description(),
                failure { controls.contextual(action, choice(artefact = adopted).copy(diagnostic = changed)) },
            )
        }
    }

    fun testNativeAssetActionsDoNotInferAnOwnerFromThePreviouslyOpenedReceipt() {
        val unowned = choice(artefact = adopted).copy(target = null)
        for ((action, reason) in listOf(
            IntellijCreativeAction.ASSET_NATIVE to "Select the asset's Sarga target.",
            IntellijCreativeAction.ASSET_IMPORT to "Select the asset's Sarga target.",
            IntellijCreativeAction.ASSET_REIMPORT to "Select the asset's Sarga target.",
            IntellijCreativeAction.ASSET_CONVERT to "Select the asset's Sarga target.",
        )) {
            nativeReply("asset", asset) { assertEquals(adopted, decode<ArtefactRef>(it)) }
            assertEquals(action.id, reason, failure { controls.contextual(action, unowned) })
        }
    }

    fun testAssetSourcePrefersTheAuthoredRangeOverItsImportedDependencies() =
        withLocalFiles("beacon-authoring", "beacon-imported") { (authoring, dependency) ->
            val pinned = adopted.copy(source = SourceSpan(authoring.toUri(), 1, Range(0, 0), "saved-authoring"))
            val view =
                asset.copy(
                    asset = pinned,
                    provenance =
                        AssetProvenance(
                            listOf(dependency.toUri()),
                            emptyList(),
                            emptyList(),
                            emptyList(),
                            true,
                            true,
                        ),
                )
            nativeReply("asset", view) { assertEquals(pinned, decode<ArtefactRef>(it)) }
            interact { controls.contextual(IntellijCreativeAction.ASSET_SOURCE, choice(artefact = pinned)) }
            val opened = FileEditorManager.getInstance(project).openFiles.map { it.path }
            assertTrue(authoring.toString() in opened)
            assertFalse(dependency.toString() in opened)
        }

    fun testAssetPreviewWithOnlyRemoteOrForeignAuthorityMatchesDoesNotOpenAnySource() =
        withEvidenceWindow { window ->
            val before = FileEditorManager.getInstance(project).openFiles.toSet()
            val omitted = listOf(URI("https://course.invalid/beacon.png"), URI("file://remote/course/beacon.png"))
            nativeReply("asset", asset.copy(previews = omitted.map { adopted.copy(uri = it) }))
            interact { controls.contextual(IntellijCreativeAction.ASSET_PREVIEW, choice(artefact = adopted)) }
            assertTrue(evidenceText(window, "Sarga Asset Preview").contains(adopted.identity))
            assertEquals(before, FileEditorManager.getInstance(project).openFiles.toSet())
        }

    fun testCancellingAnAssetSourceOrPreviewChoiceLeavesAllTheCandidateFilesClosed() =
        withLocalFiles("beacon-authoring", "beacon-imported") { files ->
            withEvidenceWindow {
                val view =
                    asset.copy(
                        previews = files.map { adopted.copy(uri = it.toUri()) },
                        provenance =
                            AssetProvenance(
                                files.map(Path::toUri),
                                emptyList(),
                                emptyList(),
                                emptyList(),
                                true,
                                true,
                            ),
                    )
                for ((action, picker) in listOf(
                    IntellijCreativeAction.ASSET_SOURCE to "Sarga Asset Source",
                    IntellijCreativeAction.ASSET_PREVIEW to "Sarga Asset Previews",
                )) {
                    nativeReply("asset", view)
                    select(picker, DialogWrapper.CANCEL_EXIT_CODE) { labels ->
                        assertEquals(2, labels.size)
                        labels.last()
                    }
                    interact { controls.contextual(action, choice(artefact = adopted)) }
                    val opened = FileEditorManager.getInstance(project).openFiles.map { it.path }
                    assertTrue(files.none { it.toString() in opened })
                }
            }
        }

    fun testAssetWithOneAttestedOriginOpensItWithoutAChooserOrAReplacementAssetRead() =
        withLocalFiles("beacon-authoring") { files ->
            val file = files.single()
            val provenance = AssetProvenance(listOf(file.toUri()), emptyList(), emptyList(), emptyList(), true, false)
            val found = asset.copy(provenance = provenance)
            nativeReply("asset", found) { assertEquals(adopted, decode<ArtefactRef>(it)) }
            interact { controls.contextual(IntellijCreativeAction.ASSET_SOURCE, choice(artefact = adopted)) }
            assertTrue(FileEditorManager.getInstance(project).openFiles.any { it.path == file.toString() })
        }

    fun testUnavailableSoleAssetOriginDoesNotFallBackToItsAvailablePreview() =
        withLocalFiles("available-preview") { files ->
            val preview = files.single().toUri()
            val origin = preview.resolve("deleted-beacon.sarga")
            val missing =
                asset.copy(
                    previews = listOf(adopted.copy(uri = preview)),
                    provenance = AssetProvenance(listOf(origin), emptyList(), emptyList(), emptyList(), true, false),
                )
            nativeReply("asset", missing) { assertEquals(adopted, decode<ArtefactRef>(it)) }
            val before = FileEditorManager.getInstance(project).openFiles.toList()
            assertEquals(
                "The producing source is no longer available.",
                failure { controls.contextual(IntellijCreativeAction.ASSET_SOURCE, choice(artefact = adopted)) },
            )
            assertEquals(before, FileEditorManager.getInstance(project).openFiles.toList())
        }

    fun testPipelineResultForOneGraphExcludesReceiptsThatLackAGraphWithoutCallingThemAnotherStage() =
        withEvidenceWindow { window ->
            val exact = output("beacon-exact", "import", "mesh")
            val legacy =
                output("beacon-legacy", "import", "mesh").let {
                    it.copy(metadata = it.metadata - "workflowGraphRevision")
                }
            artefacts(null, listOf(exact, legacy))
            interact { controls.pipelineResults(selected.copy(graphRevision = "graph-r9")) }
            val text = evidenceText(window, "Results for Course Artefacts")
            assertTrue(text.contains("Selected graph · graph-r9"))
            assertTrue(text.contains("Some pipeline receipts do not report a graph revision."))
            assertFalse(text.contains("do not report a producing stage or output ID"))
            assertEquals(setOf(exact.ref), resultRefs(window))
        }

    private fun failure(action: suspend () -> Unit): String? =
        interact { runCatching { action() }.exceptionOrNull()?.message }

    private fun ref(
        path: String,
        format: String,
        id: String?,
    ): ArtefactRef = ArtefactRef(workspace.root.resolve(path), format, "digest-$path", target, null, null, id)

    private fun output(
        id: String,
        stage: String,
        output: String?,
        graph: String = "graph-r9",
    ): ArtefactView =
        ArtefactView(
            ref(id, "unreal.asset", id),
            mapOf("pipelineRef" to pipeline.id, "stageId" to stage, "workflowGraphRevision" to graph) +
                listOfNotNull(output?.let { "workflowOutputId" to it }).toMap(),
            emptyList(),
            emptyList(),
            null,
            false,
            emptyList(),
        )

    private fun artefacts(
        stage: String?,
        views: List<ArtefactView>,
    ) {
        nativeReply("artefacts", Page(views, null, "results-r9")) {
            assertEquals(ArtefactQuery(target, null, null, null, stageId = stage), decode<ArtefactQuery>(it))
        }
    }

    private fun sources(
        cursor: String?,
        uses: List<SourcePipelineUse>,
        next: String?,
        diagnostics: List<Diagnostic> = emptyList(),
    ) {
        nativeReply("sourcePipelines", mapOf("items" to uses, "next" to next, "diagnostics" to diagnostics)) {
            assertEquals(locate.copy(cursor = cursor), decode<IntellijSourcePipelineQuery>(it))
        }
    }

    private fun verifyPipelineQuery(
        cursor: String?,
        payload: JsonElement,
    ) {
        val query = decode<PipelineQuery>(payload)
        assertEquals(target, query.target)
        assertEquals(cursor, query.cursor)
        assertEquals("pipeline.discover", query.grant.action)
        assertEquals(pipeline.id, query.term)
    }

    private fun choice(
        artefact: ArtefactRef? = null,
        sourceQuery: IntellijSourcePipelineQuery? = null,
    ): IntellijActionCandidate =
        IntellijActionCandidate(
            "Course",
            target,
            null,
            null,
            null,
            null,
            null,
            false,
            null,
            null,
            artefact?.let { IntellijEvidenceChoice(it, null, null, null, null, null, null, null, null, null) },
            sourceQuery?.let {
                IntellijWorkflowChoice(
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    emptyList(),
                    emptyList(),
                    null,
                    null,
                    null,
                    it,
                )
            },
            null,
        )

    private fun resultRefs(window: ToolWindow): Set<ArtefactRef> {
        val tree =
            checkNotNull(
                UIUtil.findComponentOfType(
                    checkNotNull(window.contentManager.selectedContent).component,
                    Tree::class.java,
                ),
            )
        val root = tree.model.root as DefaultMutableTreeNode
        return root
            .depthFirstEnumeration()
            .toList()
            .mapNotNull { node ->
                ((node as DefaultMutableTreeNode).userObject as? IntellijResultRow)?.artefact?.ref
            }.toSet()
    }

    private fun withLocalFiles(
        vararg names: String,
        block: (List<Path>) -> Unit,
    ) {
        val root = Files.createTempDirectory("sarga-creative-evidence-").toRealPath()
        val files = names.map { Files.writeString(root.resolve("$it.txt"), "Course asset evidence · $it") }
        try {
            block(files)
        } finally {
            val manager = FileEditorManager.getInstance(project)
            manager.openFiles.filter { Path.of(it.path) in files }.forEach(manager::closeFile)
            files.forEach(Files::delete)
            Files.delete(root)
        }
    }
}
