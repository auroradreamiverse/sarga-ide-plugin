import type { AssetView, PipelineGraph } from "./CreativeProtocol";

export function linkedUnrealAssetPipeline(asset: AssetView): string | undefined {
    const output = asset.metadata.workflowOutputId;
    const native = output === "asset" || (output === "content" && asset.metadata.nativeAsset);
    return native && !asset.recipes?.length && asset.asset.receiptId &&
        asset.metadata.availability === "current" && asset.metadata.workflowGraphRevision
        ? asset.metadata.pipelineRef : undefined;
}

export function nativeAssetStages(asset: AssetView, graph: PipelineGraph) {
    if (!graph.inputRevision || graph.revision !== asset.metadata.workflowGraphRevision) return [];
    return graph.nodes.flatMap(node => {
        const stage = node.sdkStage;
        const action = stage?.operation === "sarga.unreal.asset-import" ? "Import" :
            stage?.operation === "sarga.unreal.asset-reimport" ? "Reimport" : undefined;
        if (!stage || !action) return [];
        const anchor = stage.inputs.find(port => (port.id === "asset" || port.id === "prior") &&
            port.producer?.kind === "stage" && port.producer.identity === asset.metadata.stageId &&
            port.producer.outputId === asset.metadata.workflowOutputId && port.type === asset.asset.format &&
            String(port.version) === asset.metadata.formatVersion);
        return anchor ? [{ label: `${action} · ${node.label}`, stageId: node.id, anchorSlot: anchor.id }] : [];
    });
}
