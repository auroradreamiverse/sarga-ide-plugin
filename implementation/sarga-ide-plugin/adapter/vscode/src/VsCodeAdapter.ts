import * as vscode from "vscode";
import { VsCodeScaffoldProjectForm } from "./VsCodeScaffoldProjectForm";
import { VsCodeSourceFeatures } from "./VsCodeSourceFeatures";
import { VsCodeSourceActions } from "./VsCodeSourceActions";
import { VsCodeProjectActions } from "./VsCodeProjectActions";
import { SargaRequests } from "./SargaRequests";
import { VsCodeRunDebugViews } from "./VsCodeRunDebugViews";
import { VsCodeCreativeViews } from "./VsCodeCreativeViews";
import { VsCodeDeliveryViews } from "./VsCodeDeliveryViews";
import { ProjectTreeInventory } from "./ProjectTreeInventory";
import { VsCodeTargetDetails } from "./VsCodeTargetDetails";
import { VsCodeProjectTree } from "./VsCodeProjectTree";
import { ReadOnlyViews } from "./ReadOnlyViews";
import { VsCodeContextualActions } from "./VsCodeContextualActions";
import { VsCodeActionPreparation } from "./VsCodeActionPreparation";
import { VsCodeRunConfigurations } from "./VsCodeRunConfigurations";
import { VsCodeTesting } from "./VsCodeTesting";
import { VsCodePresentationActivation } from "./VsCodePresentationActivation";
import type { ContextualActionHandler } from "./VsCodeContextualActions";
import { readProjectArtefacts } from "./SavedArtefacts";
import type { ArtefactRef } from "./SargaProtocol";

export class VsCodeAdapter {
    readonly source: VsCodeSourceFeatures;
    readonly projects: VsCodeProjectActions;
    private readonly tree: VsCodeProjectTree;
    private readonly newProject: VsCodeScaffoldProjectForm;
    private readonly execution: VsCodeRunDebugViews;
    private readonly runConfigurations: VsCodeRunConfigurations;
    private readonly creative: VsCodeCreativeViews;
    private readonly delivery: VsCodeDeliveryViews;
    private readonly testing: VsCodeTesting;
    private readonly output: vscode.LogOutputChannel;
    private readonly targetDetails: VsCodeTargetDetails;
    private readonly contextual: VsCodeContextualActions;
    private readonly presentation: VsCodePresentationActivation;
    private readonly views = new ReadOnlyViews();
    private readonly bindings: vscode.Disposable[] = [];
    private stopping?: Promise<void>;

    constructor(private readonly context: vscode.ExtensionContext) {
        this.output = vscode.window.createOutputChannel("Sarga", { log: true });
        this.source = new VsCodeSourceFeatures(context, this.output);
        const requests = new SargaRequests(this.source.client, this.output);
        this.projects = new VsCodeProjectActions(this.source, requests);
        this.targetDetails = new VsCodeTargetDetails(this.source, requests, this.views);
        this.execution = new VsCodeRunDebugViews(context, requests, this.projects, this.output, this.views,
            target => this.tree.runsChanged(target));
        this.tree = new VsCodeProjectTree(this.source, new ProjectTreeInventory(requests,
            target => this.execution.activeRuns(target), value => vscode.Uri.parse(value).path), {
            artefacts: async (workspace, token) => (await readProjectArtefacts(requests, workspace, token)).receipts.map(row => row.ref),
            storyboards: (workspace, token) => this.creative.workspaceStoryboards(workspace, token),
            openBoard: ref => this.creative.openProjectBoard(ref),
            openArtefact: ref => this.creative.inspectProjectArtefact(ref),
        });
        this.newProject = new VsCodeScaffoldProjectForm(requests, context.extensionUri, destination => this.tree.selectWhenDiscovered(destination));
        this.presentation = new VsCodePresentationActivation(context);
        this.creative = new VsCodeCreativeViews(this.projects, requests, this.views, context.extensionUri,
            root => this.presentation.ensure(root));
        this.delivery = new VsCodeDeliveryViews(this.projects, requests, this.views, context.workspaceState);
        this.testing = new VsCodeTesting(this.projects, requests, this.output, this.views);
        const preparation = new VsCodeActionPreparation(requests);
        this.runConfigurations = new VsCodeRunConfigurations(context.workspaceState, requests, this.source, preparation, this.execution);
        this.contextual = new VsCodeContextualActions(this.source, requests, this.contextualHandlers(new VsCodeSourceActions(requests, this.source)),
            () => this.execution.activeDebugRun(), () => requests.pickOperation(), preparation);
    }

    async activate(): Promise<void> {
        this.bindings.push(this.tree, this.testing, this.newProject, this.newProject.bind());
        this.tree.bind(this.context.extensionUri);
        await this.source.start();
        this.bindings.push(...this.projects.bind(), this.targetDetails.bind(), ...this.execution.bind(), ...this.runConfigurations.bind(),
            ...this.creative.bind(selection => this.contextual.openSelection(selection)),
            ...this.delivery.bind(), this.contextual, ...this.contextual.bind());
        this.bindings.push(...this.presentation.bind(root => this.creative.openWorkspaceStoryboards(root), (error) => {
            const message = error instanceof Error ? error.message : String(error);
            this.output.error(message);
            void vscode.window.showErrorMessage(message);
        }));
    }

    private contextualHandlers(source: VsCodeSourceActions): ReadonlyMap<string, ContextualActionHandler> {
        const inspectSaved: ContextualActionHandler = async ({ candidate }) => {
            if (!candidate?.evidence) throw new Error("Select the exact saved result to open.");
            await this.openResult(candidate.evidence.ref);
        };
        return new Map<string, ContextualActionHandler>([
            ["project.new", async ({ scope }) => this.createFromScope("project", scope.resource)],
            ["project.add-module", async ({ scope }) => this.createFromScope("module", scope.resource)],
            ["project.add-submodule", async ({ scope }) => this.createFromScope("submodule", scope.resource)],
            ["project.inspect", async ({ scope, candidate }) => {
                await this.targetDetails.open(scope.resource && vscode.Uri.parse(scope.resource), candidate?.target);
            }],
            ...this.execution.contextualHandlers(ref => this.openResult(ref)),
            ...this.testing.contextualHandlers(),
            ...this.creative.contextualHandlers(ref => this.contextual.openSelection({
                workspace: ref.target?.workspace, subject: { evidence: { result: ref } },
            }), selection => this.contextual.openSelection(selection)),
            ...source.handlers(),
            ["results.delivery", invocation => this.delivery.reviewSelection(invocation.candidate?.evidence?.delivery)],
            ["results.open", inspectSaved],
            ["results.inspect", inspectSaved],
        ]);
    }

    private openResult(ref: ArtefactRef): Promise<void> {
        return ref.format === "sarga-test-matrix"
            ? this.testing.openMatrix(ref, result => this.contextual.openSelection({
                workspace: result.test.target.workspace, subject: { workflow: { testResult: result } },
            }))
            : this.creative.inspectSaved(ref);
    }

    private async createFromScope(kind: "project" | "module" | "submodule", resource?: string): Promise<void> {
        if (!resource) throw new Error("Select a folder or Sarga project for this action.");
        await this.projects.create(kind, vscode.Uri.parse(resource));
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
