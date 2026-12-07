package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.AssetRecipe
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.AssetView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineGraph
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineSlot

internal object IntellijAssetPipeline {
    data class StageChoice(
        val stageId: String?,
        val label: String,
        val anchorSlot: String? = null,
    )

    fun reviewedRecipe(
        view: AssetView,
        action: String,
        offered: AssetRecipe?,
    ): AssetRecipe {
        check(offered != null && action == "asset.${offered.action.lowercase()}") {
            "Select the exact SDK recipe for this asset."
        }
        return checkNotNull(view.recipes.singleOrNull { it == offered && it.prerequisites.isEmpty() }) {
            "The asset recipe changed. Review the current SDK recipe."
        }
    }

    fun linkedUnrealAssetPipeline(asset: AssetView): String? =
        asset.metadata["pipelineRef"]?.takeIf {
            val output = asset.metadata["workflowOutputId"]
            val native = output == "asset" || (output == "content" && "nativeAsset" in asset.metadata)
            native && asset.recipes.orEmpty().isEmpty() && asset.asset.receiptId != null &&
                asset.metadata["availability"] == "current" && !asset.metadata["workflowGraphRevision"].isNullOrBlank()
        }

    fun nativeAssetStages(
        asset: AssetView,
        graph: PipelineGraph,
    ): List<StageChoice> {
        if (graph.inputRevision == null || graph.revision != asset.metadata["workflowGraphRevision"]) return emptyList()
        return graph.nodes.mapNotNull { node ->
            val stage = node.sdkStage ?: return@mapNotNull null
            val action =
                when (stage.operation) {
                    "sarga.unreal.asset-import" -> "Import"
                    "sarga.unreal.asset-reimport" -> "Reimport"
                    else -> return@mapNotNull null
                }
            stage.inputs
                .firstOrNull { it.anchors(asset) }
                ?.let { StageChoice(node.id, "$action · ${node.label}", it.id) }
        }
    }

    private fun PipelineSlot.anchors(asset: AssetView): Boolean {
        val origin = producer ?: return false
        return (id == "asset" || id == "prior") && origin.kind == "stage" &&
            origin.identity == asset.metadata["stageId"] && origin.outputId == asset.metadata["workflowOutputId"] &&
            type == asset.asset.format && version?.toString() == asset.metadata["formatVersion"]
    }
}
