import * as vscode from "vscode";
import { VsCodeSourceFeatures } from "./VsCodeSourceFeatures";
import { VsCodeProjectActions } from "./VsCodeProjectActions";
import { SargaRequests } from "./SargaRequests";
import { VsCodeRunDebugViews } from "./VsCodeRunDebugViews";
import { VsCodeCreativeViews } from "./VsCodeCreativeViews";
import { VsCodeDeliveryViews } from "./VsCodeDeliveryViews";
import { ProjectTreeInventory } from "./ProjectTreeInventory";
import { VsCodeTargetDetails } from "./VsCodeTargetDetails";
import { VsCodeProjectTree } from "./VsCodeProjectTree";
import { ReadOnlyViews } from "./ReadOnlyViews";

export class VsCodeAdapter {
    readonly source: VsCodeSourceFeatures;
    readonly projects: VsCodeProjectActions;
    private readonly tree: VsCodeProjectTree;
    private readonly execution: VsCodeRunDebugViews;
    private readonly creative: VsCodeCreativeViews;
    private readonly delivery: VsCodeDeliveryViews;
    private readonly output: vscode.LogOutputChannel;
    private readonly targetDetails: VsCodeTargetDetails;
    private readonly views = new ReadOnlyViews();
    private readonly bindings: vscode.Disposable[] = [];
    private stopping?: Promise<void>;

    constructor(context: vscode.ExtensionContext) {
        this.output = vscode.window.createOutputChannel("Sarga", { log: true });
        this.source = new VsCodeSourceFeatures(context, this.output);
        const requests = new SargaRequests(this.source.client, this.output);
        this.projects = new VsCodeProjectActions(this.source, requests);
        this.targetDetails = new VsCodeTargetDetails(this.source, requests, this.views);
        this.execution = new VsCodeRunDebugViews(context, requests, this.projects, this.output, this.views,
            target => this.tree.runsChanged(target));
        this.tree = new VsCodeProjectTree(this.source, new ProjectTreeInventory(requests, target => this.execution.activeRuns(target)));
        this.creative = new VsCodeCreativeViews(this.projects, requests, this.views);
        this.delivery = new VsCodeDeliveryViews(this.projects, requests, this.views, context.workspaceState);
    }

    async activate(): Promise<void> {
        this.bindings.push(this.tree);
        this.tree.bind();
        await this.source.start();
        this.bindings.push(...this.projects.bind(), this.targetDetails.bind(), ...this.execution.bind(), ...this.creative.bind(), ...this.delivery.bind());
    }

    dispose(): Promise<void> {
        for (const binding of this.bindings.splice(0)) binding.dispose();
        this.stopping ??= this.source.stop().finally(() => {
            this.views.dispose();
            this.output.dispose();
        });
        return this.stopping;
    }
}
