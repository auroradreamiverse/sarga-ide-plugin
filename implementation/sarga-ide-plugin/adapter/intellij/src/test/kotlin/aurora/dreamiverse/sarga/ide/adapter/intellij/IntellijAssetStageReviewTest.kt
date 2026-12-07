package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.AssetRecipe
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.AssetView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineGraph
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineNode
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineProducer
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineSlot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineStageDetails
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.net.URI

internal class IntellijAssetStageReviewTest {
    private val source =
        ArtefactRef(URI("file:///course/beacon.fbx"), "fbx", "beacon-digest", null, "mesh", null, "beacon-r9")
    private val fields =
        mapOf(
            "pipelineRef" to ":course-assets",
            "workflowOutputId" to "asset",
            "availability" to "current",
            "workflowGraphRevision" to "course-graph-r9",
            "stageId" to "mesh",
            "formatVersion" to "2",
        )
    private val asset = AssetView(source, emptyList(), emptyList(), emptyList(), emptyList(), emptyList(), fields)
    private val producer = PipelineProducer("stage", "mesh", "asset")
    private val slot = PipelineSlot("asset", "fbx", 2, "file", producer)
    private val imported = native("import", "sarga.unreal.asset-import", slot)
    private val updated = native("reimport", "sarga.unreal.asset-reimport", slot.copy(id = "prior"))
    private val graph =
        PipelineGraph(source, "course-graph-r9", listOf(imported, updated), emptyList(), inputRevision = "inputs-r9")
    private val recipe =
        AssetRecipe(
            "import",
            "recipe-r9",
            "import",
            "unreal-mac",
            "project",
            listOf(slot),
            emptyList(),
            emptyMap(),
            emptyList(),
        )
    private val problem = Diagnostic("STALE_RECIPE", "error", "Review the newest receipt.", null, null, null)

    @Test
    fun `native import and reimport keep their respective asset and prior input anchors`() {
        val offered = IntellijAssetPipeline.nativeAssetStages(asset, graph)
        assertEquals(
            listOf(
                IntellijAssetPipeline.StageChoice("import", "Import · import Course Beacon", "asset"),
                IntellijAssetPipeline.StageChoice("reimport", "Reimport · reimport Course Beacon", "prior"),
            ),
            offered,
        )
    }

    @Test
    fun `native stage linkage excludes unqualified graph nodes and changed input contracts`() {
        val variants =
            listOf(
                imported.copy(sdkStage = null),
                native("cook", "sarga.unreal.cook", slot),
                native("no-binding", "sarga.unreal.asset-import", slot.copy(producer = null)),
                native("unrelated-slot", "sarga.unreal.asset-import", slot.copy(id = "metadata")),
                native(
                    "workflow-parameter",
                    "sarga.unreal.asset-import",
                    slot.copy(producer = producer.copy(kind = "parameter")),
                ),
                native(
                    "other-stage",
                    "sarga.unreal.asset-import",
                    slot.copy(producer = producer.copy(identity = "packaged")),
                ),
                native(
                    "other-output",
                    "sarga.unreal.asset-import",
                    slot.copy(producer = producer.copy(outputId = "texture")),
                ),
                native("different-format", "sarga.unreal.asset-import", slot.copy(type = "blend")),
                native("older-format", "sarga.unreal.asset-import", slot.copy(version = 1)),
                native("unversioned-input", "sarga.unreal.asset-import", slot.copy(version = null)),
            )
        for (invalid in variants) {
            assertTrue(
                IntellijAssetPipeline.nativeAssetStages(asset, graph.copy(nodes = listOf(invalid))).isEmpty(),
                invalid.toString(),
            )
        }
    }

    @Test
    fun `native asset linkage requires the reviewed resolved input and matching board graph revision`() {
        for (unresolved in listOf(graph.copy(inputRevision = null), graph.copy(revision = "course-graph-r8"))) {
            assertTrue(IntellijAssetPipeline.nativeAssetStages(asset, unresolved).isEmpty())
        }
    }

    @Test
    fun `asset stage link never overrides an exact current contextual recipe`() {
        assertEquals(":course-assets", IntellijAssetPipeline.linkedUnrealAssetPipeline(asset))
        assertNull(IntellijAssetPipeline.linkedUnrealAssetPipeline(asset.copy(recipes = listOf(recipe))))
        assertNull(
            IntellijAssetPipeline.linkedUnrealAssetPipeline(
                asset.copy(recipes = listOf(recipe.copy(prerequisites = listOf(problem)))),
            ),
        )
    }

    @Test
    fun `asset link requires a current receipt and a native workflow output`() {
        val variants =
            listOf(
                asset.copy(asset = source.copy(receiptId = null)),
                asset.copy(metadata = fields - "pipelineRef"),
                asset.copy(metadata = fields + ("availability" to "stale")),
                asset.copy(metadata = fields + ("workflowGraphRevision" to "")),
                asset.copy(metadata = fields - "workflowGraphRevision"),
                asset.copy(metadata = fields + ("workflowOutputId" to "summary")),
                asset.copy(metadata = fields + ("workflowOutputId" to "content")),
            )
        for (invalid in variants) {
            assertNull(IntellijAssetPipeline.linkedUnrealAssetPipeline(invalid), invalid.toString())
        }
    }

    @Test
    fun `an explicitly native content output keeps its declared pipeline`() {
        val linked = asset.copy(metadata = fields + mapOf("workflowOutputId" to "content", "nativeAsset" to "beacon"))
        assertEquals(":course-assets", IntellijAssetPipeline.linkedUnrealAssetPipeline(linked))
        val adjusted = slot.copy(producer = producer.copy(outputId = "content"))
        val selected = native("content-import", "sarga.unreal.asset-import", adjusted)
        assertEquals(
            listOf(
                IntellijAssetPipeline.StageChoice("content-import", "Import · content-import Course Beacon", "asset"),
            ),
            IntellijAssetPipeline.nativeAssetStages(linked, graph.copy(nodes = listOf(selected))),
        )
    }

    private fun native(
        id: String,
        operation: String,
        input: PipelineSlot,
    ): PipelineNode =
        PipelineNode(
            id,
            "$id Course Beacon",
            emptyMap(),
            emptyMap(),
            null,
            null,
            sdkStage =
                PipelineStageDetails(
                    ":$id",
                    operation,
                    1,
                    "unreal",
                    "Unreal Editor",
                    2,
                    "macos",
                    ":course",
                    listOf(input),
                    emptyList(),
                    null,
                ),
        )
}
