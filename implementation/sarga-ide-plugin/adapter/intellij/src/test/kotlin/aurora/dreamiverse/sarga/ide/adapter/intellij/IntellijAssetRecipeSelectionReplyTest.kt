package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.AssetConversion
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.AssetInputReceipt
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.AssetQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.AssetRecipe
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.AssetView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CapabilitySet
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.NativeAssetRecipe
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Page
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineEntry
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineGraph
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineNode
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineProducer
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineRun
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineSlot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineStageDetails
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetModel
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import com.intellij.openapi.components.service
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.TestDialogManager
import java.net.URI

internal class IntellijAssetRecipeSelectionReplyTest : IntellijNativeReplyTestCase() {
    private val controls get() = project.service<IntellijCreativeViews>()
    private val workspace = WorkspaceRef("course", URI("file:///course/"), 9)
    private val target = TargetRef(workspace, ":course", "course", "sdk", "graph-r9", SourceDialect.KOTLIN)
    private val ref =
        ArtefactRef(
            workspace.root.resolve("products/beacon.fbx"),
            "fbx",
            "beacon-digest",
            target,
            null,
            null,
            "beacon-fbx",
        )
    private val packageRef =
        ref.copy(
            uri = workspace.root.resolve("products/beacon.uasset"),
            format = "unreal.asset",
            receiptId = "beacon-unreal",
        )
    private val published =
        AssetView(
            ref,
            emptyList(),
            emptyList(),
            emptyList(),
            emptyList(),
            emptyList(),
            mapOf("name" to "Course Beacon", "availability" to "current"),
        )
    private val native =
        NativeAssetRecipe(
            AssetInputReceipt("beacon-fbx", ref.identity),
            AssetInputReceipt("course-project", "course-project-digest"),
            null,
            "/Game/Props/Beacon",
            "unreal.import.settings.v1",
        )
    private val main =
        AssetRecipe(
            "beacon-import",
            "recipe-r9",
            "import",
            "unreal-mac",
            "course-content",
            listOf(PipelineSlot("asset", "fbx", 2, "file", null)),
            listOf(PipelineSlot("asset", "unreal.asset", 1, "file", null)),
            mapOf("replace" to "false", "generateCollision" to "true"),
            emptyList(),
            native,
        )
    private val unavailable =
        Diagnostic("SOURCE_UNVERIFIED", "error", "Publish the source texture receipt.", null, null, null)

    fun testApprovedNativeImportSendsOnlyTheExactRecipeAndPresentableReceipt() =
        withEvidenceWindow { window ->
            asset(published.copy(recipes = listOf(main)))
            nativeReply("convert", published.copy(asset = packageRef)) { payload ->
                val request = decode<WorkflowInput<AssetConversion>>(payload).input
                assertEquals(ref, request.source)
                assertEquals(target, request.target)
                assertEquals(main.id, request.recipe)
                assertEquals(main, request.reviewedRecipe)
                assertEquals("asset.convert", request.grant.action)
                assertNull(request.destination)
            }
            withReview({ note ->
                assertRecipe(note)
                Messages.YES
            }) {
                interact { controls.contextual(IntellijCreativeAction.ASSET_IMPORT, choice(main)) }
            }
            val details = evidenceText(window, "Converted Asset")
            assertTrue(details.contains(packageRef.uri.toString()))
            assertTrue(details.contains(packageRef.identity))
        }

    fun testGenericConversionDoesNotInventNativeProjectOrPackageInputs() =
        withEvidenceWindow { window ->
            val converted =
                ref.copy(
                    format = "gltf",
                    uri = workspace.root.resolve("products/beacon.gltf"),
                    receiptId = "beacon-gltf",
                )
            val conversion =
                main.copy(
                    id = "convert-beacon",
                    action = "convert",
                    profile = "gltf-export",
                    destination = "scene-review",
                    outputs = listOf(PipelineSlot("model", "gltf", 1, "file", null)),
                    native = null,
                )
            asset(published.copy(recipes = listOf(conversion)))
            nativeReply("convert", published.copy(asset = converted)) { payload ->
                val request = decode<WorkflowInput<AssetConversion>>(payload).input
                assertEquals(ref, request.source)
                assertEquals(target, request.target)
                assertEquals(conversion, request.reviewedRecipe)
                assertNull(request.destination)
            }
            withReview({ note ->
                assertTrue(note.contains("convert-beacon · recipe-r9"))
                assertTrue(note.contains("Output · model · gltf@1 · file"))
                assertFalse(note.contains("Unreal project"))
                Messages.YES
            }) {
                interact { controls.contextual(IntellijCreativeAction.ASSET_CONVERT, choice(conversion)) }
            }

            assertTrue(evidenceText(window, "Converted Asset").contains(converted.uri.toString()))
        }

    fun testReimportReviewShowsThePriorReceiptInAdditionToSourceProjectSettingsAndDestination() {
        val prior = AssetInputReceipt("previous-beacon-uasset", "old-import-digest")
        val reimport =
            main.copy(
                id = "beacon-reimport",
                action = "reimport",
                native = native.copy(prior = prior),
            )
        asset(published.copy(recipes = listOf(reimport)))
        var reviewed = false
        withReview({ note ->
            assertRecipe(note)
            assertTrue(note.contains("Prior asset · previous-beacon-uasset · old-import-digest"))
            reviewed = true
            Messages.NO
        }) { interact { controls.contextual(IntellijCreativeAction.ASSET_REIMPORT, choice(reimport)) } }
        assertTrue(reviewed)
    }

    fun testMissingOrWrongOperationRecipeCannotBeInferredFromAnAssetFormat() {
        val variations =
            listOf(
                IntellijCreativeAction.ASSET_IMPORT to choice(null),
                IntellijCreativeAction.ASSET_IMPORT to choice(main.copy(action = "reimport")),
                IntellijCreativeAction.ASSET_REIMPORT to choice(main),
                IntellijCreativeAction.ASSET_CONVERT to choice(main),
            )
        for ((action, selection) in variations) {
            asset(published.copy(recipes = listOf(main)))
            assertEquals("Select the exact SDK recipe for this asset.", failure(action, selection))
        }
    }

    fun testChangedAndAmbiguousRecipeInputsCannotBeReusedFromTheSavedResult() {
        val variants =
            listOf(
                emptyList(),
                listOf(main.copy(revision = "recipe-r10")),
                listOf(main.copy(profile = "another-toolchain")),
                listOf(main.copy(destination = "different-project")),
                listOf(main.copy(settings = mapOf("replace" to "true"))),
                listOf(main.copy(native = native.copy(source = native.source.copy(digest = "new-source")))),
                listOf(main.copy(native = native.copy(project = native.project.copy(receiptId = "another-project")))),
                listOf(main.copy(native = native.copy(packagePath = "/Game/Props/Alternate"))),
                listOf(main.copy(prerequisites = listOf(unavailable))),
                listOf(main, main),
            )
        for (offered in variants) {
            asset(published.copy(recipes = offered))
            assertEquals(
                "The asset recipe changed. Review the current SDK recipe.",
                failure(IntellijCreativeAction.ASSET_IMPORT, choice(main)),
            )
        }
    }

    fun testAssetSearchPaginatesAndBindsOnlyTheSelectedCurrentReceiptBeforeBrowsing() =
        withEvidenceWindow { window ->
            val texture =
                published.copy(
                    asset =
                        ref.copy(
                            uri = workspace.root.resolve("products/beacon.png"),
                            format = "png",
                            receiptId = "texture",
                        ),
                    metadata = emptyMap(),
                )
            page(null, listOf(texture), "next")
            page("next", listOf(published), null)
            asset(published)
            select("Sarga Asset") { labels ->
                assertEquals(listOf("png ·  · ${texture.asset.uri}", "Course Beacon · current · ${ref.uri}"), labels)
                labels.last()
            }
            withSearch("Beacon") {
                interact { controls.contextual(IntellijCreativeAction.ASSET_BROWSE, choice(null)) }
            }
            assertTrue(evidenceText(window, "Sarga Asset").contains(ref.identity))
        }

    fun testAssetSearchRejectsRepeatedCursorsAndChangedCatalogueRevisionBeforeSelection() {
        val failures =
            listOf(
                Page(emptyList<AssetView>(), "next", "assets-r9") to "The Sarga provider repeated a catalogue cursor.",
                Page(
                    emptyList<AssetView>(),
                    null,
                    "assets-r10",
                ) to "The Sarga catalogue changed. Open the selection again.",
            )
        for ((result, note) in failures) {
            page(null, listOf(published), "next")
            nativeReply(
                "assets",
                result,
            ) { assertEquals(AssetQuery(target, "Beacon", null, null, "next"), decode<AssetQuery>(it)) }
            assertEquals(note, withSearch("Beacon") { failure(IntellijCreativeAction.ASSET_BROWSE, choice(null)) })
        }
    }

    fun testCancellingAssetSearchOrPickerLeavesTheSavedReceiptUnopened() {
        assertNull(withSearch(null) { failure(IntellijCreativeAction.ASSET_BROWSE, choice(null)) })
        page(null, listOf(published), null)
        select("Sarga Asset", DialogWrapper.CANCEL_EXIT_CODE) { labels -> labels.single() }
        assertNull(withSearch("Beacon") { failure(IntellijCreativeAction.ASSET_BROWSE, choice(null)) })
    }

    fun testStandaloneConversionOffersOnlyCurrentProviderRecipesThenRespectsDecliningTheExactChoice() =
        withEvidenceWindow { window ->
            val texture =
                main.copy(
                    id = "convert-beacon",
                    action = "convert",
                    profile = "output-converter",
                    destination = "texture-preview",
                    native = null,
                )
            val unavailableRecipe = main.copy(prerequisites = listOf(unavailable))
            val current = published.copy(recipes = listOf(unavailableRecipe, texture))
            standaloneAsset(current)
            select("SDK Asset Recipe") { labels ->
                assertEquals(listOf("convert-beacon · output-converter · texture-preview"), labels)
                labels.single()
            }
            withSearch("Beacon") {
                withReview({ note ->
                    assertTrue(note.contains("convert-beacon · recipe-r9"))
                    assertTrue(note.contains("texture-preview"))
                    assertFalse(note.contains("Unreal project"))
                    Messages.NO
                }) { interact { controls.asset(null, convert = true) } }
            }
            assertTrue(evidenceText(window, "Sarga Asset").contains(ref.identity))
        }

    fun testStandaloneConversionCannotInventARecipeWhenTheSdkHasNoneOrReportsPrerequisites() =
        withEvidenceWindow { window ->
            val variations =
                listOf(
                    published to "The SDK has no eligible recipe for this saved asset.",
                    published.copy(recipes = listOf(main.copy(prerequisites = listOf(unavailable)))) to
                        unavailable.message,
                    published.copy(diagnostics = listOf(unavailable)) to unavailable.message,
                )
            for ((asset, note) in variations) {
                standaloneAsset(asset)
                val actual =
                    withSearch("Beacon") {
                        interact { runCatching { controls.asset(null, convert = true) }.exceptionOrNull()?.message }
                    }
                assertEquals(note, actual)
                assertTrue(evidenceText(window, "Sarga Asset").contains(ref.identity))
            }
        }

    fun testStandaloneConversionCanCancelRecipeSelectionWithoutPreparingANativeOperation() =
        withEvidenceWindow { window ->
            standaloneAsset(published.copy(recipes = listOf(main)))
            select("SDK Asset Recipe", DialogWrapper.CANCEL_EXIT_CODE) { labels -> labels.single() }
            withSearch("Beacon") {
                withReview({ note -> error("Cancelled recipe reached approval: $note") }) {
                    interact { controls.asset(null, convert = true) }
                }
            }
            assertTrue(evidenceText(window, "Sarga Asset").contains(ref.identity))
        }

    fun testStandaloneNativeAssetWithAWorkflowLinkReusesOnlyItsExactPipelineRegistration() =
        withEvidenceWindow { window ->
            val link =
                published.copy(
                    metadata =
                        published.metadata +
                            mapOf(
                                "pipelineRef" to ":course-assets",
                                "workflowOutputId" to "asset",
                                "workflowGraphRevision" to "graph-r9",
                                "stageId" to "mesh",
                                "formatVersion" to "1",
                            ),
                )
            val definition = ref.copy(format = "pipeline", receiptId = null, identity = "course-pipeline")
            val registered =
                PipelineEntry(":course-assets", "Course Assets", "1", "project", true, definition, "pipeline-r9")
            standaloneAsset(link)
            nativeReply("pipelines", Page(listOf(registered), null, "pipeline-r9")) {
                val query = decode<PipelineQuery>(it)
                assertEquals(target, query.target)
                assertEquals(registered.id, query.term)
                assertEquals("pipeline.discover", query.grant.action)
            }
            nativeReply(
                "pipelineGraph",
                PipelineGraph(definition, "graph-r9", emptyList(), emptyList(), inputRevision = "inputs-r9"),
            ) {
                val selection = decode<PipelineRequest>(it)
                assertEquals(registered, selection.registration)
                assertEquals(definition, selection.pipeline)
                assertEquals("pipeline.inspect", selection.grant?.action)
            }
            val outcome =
                withSearch("Beacon") {
                    withReview({ prompt ->
                        assertTrue(prompt.startsWith("Discover") || prompt.startsWith("Open Course Assets"))
                        Messages.YES
                    }) { interact { runCatching { controls.asset(null, convert = true) }.exceptionOrNull()?.message } }
                }
            assertEquals("The selected receipt has no current Unreal import or reimport stage.", outcome)
            assertTrue(evidenceText(window, "Sarga Asset").contains(ref.identity))
        }

    fun testLinkedAssetStageBindsTheExactReceiptAndUsesTheReviewedGraphRevision() =
        withEvidenceWindow { window ->
            val linked =
                published.copy(
                    metadata =
                        published.metadata +
                            mapOf(
                                "pipelineRef" to ":course-assets",
                                "workflowOutputId" to "asset",
                                "workflowGraphRevision" to "graph-r9",
                                "stageId" to "mesh",
                                "formatVersion" to "2",
                            ),
                )
            val definition = ref.copy(format = "pipeline", receiptId = null, identity = "course-pipeline")
            val registration =
                PipelineEntry(":course-assets", "Course Assets", "1", "project", true, definition, "pipeline-r9")
            val binding = PipelineSlot("asset", "fbx", 2, "file", PipelineProducer("stage", "mesh", "asset"))
            val stage =
                PipelineNode(
                    "import-beacon",
                    "Import Beacon",
                    mapOf("asset" to "fbx"),
                    mapOf("content" to "unreal.asset"),
                    null,
                    null,
                    sdkStage =
                        PipelineStageDetails(
                            ":import-beacon",
                            "sarga.unreal.asset-import",
                            1,
                            "sarga.unreal",
                            "unreal-editor",
                            1,
                            "unreal-mac",
                            "course",
                            listOf(binding),
                            listOf(PipelineSlot("content", "unreal.asset", 1, "file", null)),
                            null,
                        ),
                )
            val graph = PipelineGraph(definition, "graph-r9", listOf(stage), emptyList(), inputRevision = "inputs-r9")
            standaloneAsset(linked)
            nativeReply("pipelines", Page(listOf(registration), null, "pipeline-r9")) {
                assertEquals(registration.id, decode<PipelineQuery>(it).term)
            }
            nativeReply("pipelineGraph", graph) {
                val request = decode<PipelineRequest>(it)
                assertEquals(registration, request.registration)
                assertNull(request.stageId)
            }
            select("Unreal Asset Stage") { labels ->
                assertEquals(listOf("Import · Import Beacon"), labels)
                labels.single()
            }
            val other = ref.copy(receiptId = "another-beacon", identity = "another-digest")
            val evidence =
                listOf(other, ref).map {
                    ArtefactView(it, linked.metadata, emptyList(), emptyList(), null, false, emptyList())
                }
            nativeReply("artefacts", Page(evidence, null, "assets-r9")) {
                assertEquals(ArtefactQuery(target, null, null, null), decode<ArtefactQuery>(it))
            }
            nativeReply(
                "runPipeline",
                PipelineRun(graph, definition, mapOf(stage.id to OperationPhase.REUSED), emptyList(), emptyList()),
            ) {
                val request = decode<WorkflowInput<PipelineRequest>>(it).input
                assertEquals(stage.id, request.stageId)
                assertEquals(graph.revision, request.graphRevision)
                assertEquals(mapOf("asset" to ref), request.inputBindings)
                assertEquals("pipeline.stage", request.grant?.action)
            }

            withSearch("Beacon") {
                withReview({ prompt ->
                    if (prompt.startsWith("Run ")) {
                        assertTrue(prompt.contains("Import · Import Beacon at graph-r9"))
                        assertTrue(prompt.contains("asset · beacon-fbx · beacon-digest"))
                        assertFalse(prompt.contains("another-beacon"))
                    }
                    Messages.YES
                }) {
                    interact { controls.asset(null, convert = true) }
                }
            }

            assertTrue(evidenceText(window, "Pipeline Evidence").lineSequence().any { it == "import-beacon  REUSED" })
        }

    fun testStandaloneNativeAssetCanDeclineWorkflowDiscoveryWithoutFallingBackToConversion() =
        withEvidenceWindow { window ->
            val link =
                published.copy(
                    metadata =
                        published.metadata +
                            mapOf(
                                "pipelineRef" to ":course-assets",
                                "workflowOutputId" to "asset",
                                "workflowGraphRevision" to "graph-r9",
                            ),
                )
            standaloneAsset(link)
            val prompts = mutableListOf<String>()
            withSearch("Beacon") {
                withReview({ note ->
                    prompts += note
                    Messages.NO
                }) {
                    interact { controls.asset(null, convert = true) }
                }
            }
            assertEquals(listOf("Discover the SDK pipelines for course?"), prompts)
            assertTrue(evidenceText(window, "Sarga Asset").contains(ref.identity))
        }

    private fun standaloneAsset(view: AssetView) {
        val model =
            TargetModel(
                target,
                emptyList(),
                emptyList(),
                emptyList(),
                emptyList(),
                CapabilitySet(emptySet(), emptyMap(), "registered"),
            )
        nativeRead("openProject", ProjectSnapshot(workspace, target.dialect, listOf(model), target, emptyList()))
        page(null, listOf(view), null)
        select("Sarga Asset") { labels -> labels.single() }
        asset(view)
    }

    private fun assertRecipe(note: String) {
        for (expected in listOf(
            "Source asset · beacon-fbx · beacon-digest",
            "Unreal project · course-project · course-project-digest",
            "Destination · /Game/Props/Beacon",
            "Settings schema · unreal.import.settings.v1",
            "Input · asset · fbx@2 · file",
            "Output · asset · unreal.asset@1 · file",
            "replace = false",
        )) {
            assertTrue(expected, note.contains(expected))
        }
    }

    private fun <T> withSearch(
        value: String?,
        run: () -> T,
    ): T {
        val old = TestDialogManager.setTestInputDialog { value }
        return try {
            run()
        } finally {
            TestDialogManager.setTestInputDialog(old)
        }
    }

    private fun page(
        cursor: String?,
        candidates: List<AssetView>,
        next: String?,
    ) {
        nativeReply("assets", Page(candidates, next, "assets-r9")) {
            assertEquals(AssetQuery(target, "Beacon", null, null, cursor), decode<AssetQuery>(it))
        }
    }

    private fun asset(reported: AssetView) {
        nativeReply("asset", reported) { assertEquals(ref, decode<ArtefactRef>(it)) }
    }

    private fun choice(recipe: AssetRecipe?): IntellijActionCandidate =
        IntellijActionCandidate(
            "Course Beacon",
            target,
            null,
            null,
            null,
            null,
            null,
            false,
            null,
            null,
            IntellijEvidenceChoice(ref, null, null, recipe, null, null, null, null, null, null),
            null,
            null,
        )

    private fun failure(
        action: IntellijCreativeAction,
        choice: IntellijActionCandidate,
    ): String? = interact { runCatching { controls.contextual(action, choice) }.exceptionOrNull()?.message }
}
