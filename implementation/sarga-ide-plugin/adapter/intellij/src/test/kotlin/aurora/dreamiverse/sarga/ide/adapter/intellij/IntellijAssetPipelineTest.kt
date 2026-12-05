package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.AssetRecipe
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.AssetView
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

class IntellijAssetPipelineTest {
    private val beacon =
        AssetView(
            ArtefactRef(
                URI.create("file:///course/Content/Props/Beacon/StaticMeshes/Beacon.uasset"),
                "unreal.asset",
                "beacon-mesh-digest",
                null,
                "import-beacon",
                null,
                receiptId = "beacon-mesh-receipt",
            ),
            dependencies = emptyList(),
            usedBy = emptyList(),
            variants = emptyList(),
            previews = emptyList(),
            diagnostics = emptyList(),
            metadata =
                mapOf(
                    "pipelineRef" to ":course-beacon-assets",
                    "availability" to "current",
                    "stageId" to "import-beacon",
                    "workflowOutputId" to "asset",
                    "workflowGraphRevision" to "course-beacon-graph",
                    "formatVersion" to "1",
                ),
        )
    private val anchor =
        PipelineSlot("asset", "unreal.asset", 1, "single", PipelineProducer("stage", "import-beacon", "asset"))

    @Test
    fun usesTheLinkedPipelineOnlyWhenTheCurrentNativeAssetHasNoDirectRecipe() {
        assertEquals(":course-beacon-assets", IntellijAssetPipeline.linkedUnrealAssetPipeline(beacon))
        val content = beacon.copy(metadata = beacon.metadata + ("workflowOutputId" to "content"))
        assertNull(IntellijAssetPipeline.linkedUnrealAssetPipeline(content))
        assertEquals(
            ":course-beacon-assets",
            IntellijAssetPipeline.linkedUnrealAssetPipeline(
                content.copy(metadata = content.metadata + ("nativeAsset" to "/Game/Props/Beacon/StaticMeshes/Beacon")),
            ),
        )

        val recipe =
            AssetRecipe(
                "reimport-beacon",
                "2",
                "reimport",
                "CourseEditor",
                "unreal-editor",
                listOf(anchor),
                emptyList(),
                emptyMap(),
                emptyList(),
            )
        val rejected =
            listOf(
                beacon.copy(recipes = listOf(recipe)),
                beacon.copy(asset = beacon.asset.copy(receiptId = null)),
                beacon.copy(metadata = beacon.metadata + ("availability" to "stale")),
                beacon.copy(metadata = beacon.metadata - "workflowGraphRevision"),
                beacon.copy(metadata = beacon.metadata - "pipelineRef"),
            )
        rejected.forEach { assertNull(IntellijAssetPipeline.linkedUnrealAssetPipeline(it)) }
    }

    @Test
    fun matchesOnlyImportStagesThatConsumeTheExactBeaconOutput() {
        val import = node("import-prop", "Import Beacon", "sarga.unreal.asset-import", anchor)
        val reimport = node("replace-prop", "Replace Beacon", "sarga.unreal.asset-reimport", anchor.copy(id = "prior"))
        val mismatches =
            listOf(
                anchor.copy(producer = null),
                anchor.copy(id = "unrelated"),
                anchor.copy(producer = anchor.producer?.copy(kind = "project")),
                anchor.copy(producer = anchor.producer?.copy(identity = "import-another-prop")),
                anchor.copy(producer = anchor.producer?.copy(outputId = "manifest")),
                anchor.copy(type = "blender.scene"),
                anchor.copy(version = 2),
            ).mapIndexed { index, slot -> node("other-$index", "Other prop", "sarga.unreal.asset-import", slot) }
        val graph =
            PipelineGraph(
                beacon.asset.copy(format = "sarga.pipeline"),
                "course-beacon-graph",
                listOf(
                    import,
                    reimport,
                    import.copy(id = "unexpanded", sdkStage = null),
                    node("cook", "Cook Course", "sarga.unreal.cook", anchor),
                ) + mismatches,
                emptyList(),
                inputRevision = "course-beacon-inputs",
            )
        assertEquals(
            listOf(
                IntellijAssetPipeline.StageChoice("import-prop", "Import · Import Beacon", "asset"),
                IntellijAssetPipeline.StageChoice("replace-prop", "Reimport · Replace Beacon", "prior"),
            ),
            IntellijAssetPipeline.nativeAssetStages(beacon, graph),
        )
        assertTrue(IntellijAssetPipeline.nativeAssetStages(beacon, graph.copy(inputRevision = null)).isEmpty())
        assertTrue(IntellijAssetPipeline.nativeAssetStages(beacon, graph.copy(revision = "changed-graph")).isEmpty())
    }

    private fun node(
        id: String,
        label: String,
        operation: String,
        slot: PipelineSlot,
    ): PipelineNode =
        PipelineNode(
            id,
            label,
            emptyMap(),
            emptyMap(),
            null,
            null,
            sdkStage =
                PipelineStageDetails(
                    id,
                    operation,
                    1,
                    "native",
                    "unreal",
                    1,
                    "CourseEditor",
                    ":course",
                    listOf(slot),
                    emptyList(),
                    null,
                ),
        )
}
