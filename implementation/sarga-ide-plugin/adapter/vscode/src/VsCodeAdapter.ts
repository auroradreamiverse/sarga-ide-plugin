import * as vscode from "vscode";
import { VsCodeScaffoldModuleForm } from "./VsCodeScaffoldModuleForm";
import { VsCodeScaffoldProjectForm } from "./VsCodeScaffoldProjectForm";
import { VsCodeSourceFeatures } from "./VsCodeSourceFeatures";
import { VsCodeSourceActions } from "./VsCodeSourceActions";
import { VsCodeProjectActions } from "./VsCodeProjectActions";
import { VsCodeProjectItemActions } from "./VsCodeProjectItemActions";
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
import { VsCodeSettings } from "./VsCodeSettings";
import { VsCodeModuleFormatting } from "./VsCodeModuleFormatting";
import { VsCodePresentationActivation } from "./VsCodePresentationActivation";
import type { ContextualActionHandler } from "./VsCodeContextualActions";
import type { ActionContextResult, ContextualActionCandidate } from "./ActionContextProtocol";
import type { BuildResultActions } from "./VsCodeRunProgress";
import type { ArtefactRef } from "./SargaProtocol";

export class VsCodeAdapter {
    readonly source: VsCodeSourceFeatures;
    readonly projects: VsCodeProjectActions;
    private readonly tree: VsCodeProjectTree;
    private readonly newProject: VsCodeScaffoldProjectForm;
    private readonly newModule: VsCodeScaffoldModuleForm;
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
    private readonly settings: VsCodeSettings;
    private readonly moduleFormatting: VsCodeModuleFormatting;
    private readonly sourceActions: VsCodeSourceActions;
    private readonly bindings: vscode.Disposable[] = [];
    private stopping?: Promise<void>;

    constructor(private readonly context: vscode.ExtensionContext) {
        this.output = vscode.window.createOutputChannel("Sarga", { log: true });
        this.source = new VsCodeSourceFeatures(context, this.output);
        const requests = new SargaRequests(this.source.client, this.output);
        this.projects = new VsCodeProjectActions(this.source, requests);
        this.settings = new VsCodeSettings(this.views, requests);
        this.moduleFormatting = new VsCodeModuleFormatting(this.source, requests);
        this.sourceActions = new VsCodeSourceActions(requests, this.source);
        this.targetDetails = new VsCodeTargetDetails(this.source, requests, this.views);
        const resultActions = this.buildResultActions(requests);
        this.execution = new VsCodeRunDebugViews(context, requests, this.output, this.views, undefined, resultActions);
        this.tree = new VsCodeProjectTree(this.source, new ProjectTreeInventory(requests), {
            storyboards: (workspace, token, showPage) => this.creative.workspaceStoryboards(workspace, token, showPage),
            openBoard: ref => this.creative.openProjectBoard(ref),
        });
        this.newProject = new VsCodeScaffoldProjectForm(requests, context.extensionUri, destination => this.tree.selectWhenDiscovered(destination));
        this.newModule = new VsCodeScaffoldModuleForm(requests, context.extensionUri,
            (workspace, module) => this.tree.revealCreatedModule(workspace.root, module));
        this.presentation = new VsCodePresentationActivation(context);
        this.delivery = new VsCodeDeliveryViews(requests, this.views, context.workspaceState);
        this.creative = new VsCodeCreativeViews(requests, this.views, context.extensionUri,
            root => this.presentation.ensure(root), this.delivery, resultActions);
        this.testing = new VsCodeTesting(this.projects, requests, this.output, this.views, async ref => {
            await resultActions(ref, "results.open");
        });
        const preparation = new VsCodeActionPreparation(requests);
        this.runConfigurations = new VsCodeRunConfigurations(context.workspaceState, requests, this.source, preparation, this.execution);
        this.contextual = new VsCodeContextualActions(this.source, requests, this.contextualHandlers(),
            preparation);
    }

    async activate(): Promise<void> {
        this.bindings.push(
            this.tree, this.testing, this.newProject, this.newProject.bind(), this.newModule,
            vscode.commands.registerCommand("sarga.settings", () => this.settings.open(this.tree.activeProject)),
            ...this.moduleFormatting.bind(this.tree),
            ...this.sourceActions.bindNative(this.contextual),
            this.tree.onDidChangeTreeData(item => {
                if (!item || item.kind === "project") this.settings.select(this.tree.activeProject);
            }),
        );
        const itemActions = new VsCodeProjectItemActions(this.tree, this.contextual, this.views, this.targetDetails, this.creative, this.execution);
        this.tree.bind(this.context.extensionUri, (workspace, label) => this.newModule.open(workspace, label),
            (item, action) => itemActions.open(item, action));
        const report = (error: unknown) => {
            const message = error instanceof Error ? error.message : String(error);
            this.output.error(message);
            void vscode.window.showErrorMessage(message);
        };
        this.bindings.push(...this.presentation.bind(report));
        await this.presentation.provisionOpenFolders(report);
        await this.source.start();
        this.bindings.push(...this.projects.bind(), this.targetDetails.bind(), ...this.execution.bind(), ...this.runConfigurations.bind(),
            this.contextual);
    }

    private contextualHandlers(): ReadonlyMap<string, ContextualActionHandler> {
        const inspectSaved: ContextualActionHandler = async ({ candidate }) => {
            if (!candidate?.evidence) throw new Error("Select the exact saved result to open.");
            await this.openResult(candidate.evidence.ref);
        };
        return new Map<string, ContextualActionHandler>([
            ["project.inspect", async ({ scope, candidate }) => {
                await this.targetDetails.open(scope.resource && vscode.Uri.parse(scope.resource), candidate?.target);
            }],
            ...this.execution.contextualHandlers(ref => this.openResult(ref)),
            ...this.testing.contextualHandlers(),
            ...this.creative.contextualHandlers(ref => this.contextual.openSelection({
                workspace: ref.target?.workspace, subject: { evidence: { result: ref } },
            }), selection => this.contextual.openSelection(selection)),
            ...this.sourceActions.handlers(),
            ["results.delivery", invocation => this.delivery.reviewSelection(
                invocation.candidate?.evidence?.delivery, invocation.candidate?.evidence?.deliveryChannel)],
            ["results.open", inspectSaved],
            ["results.inspect", inspectSaved],
        ]);
    }

    private buildResultActions(requests: SargaRequests): BuildResultActions {
        const labels = {
            "results.open": "Open Result", "results.preview": "Preview", "results.open-blender": "Open in Blender",
            "results.open-unreal": "Open in Unreal Editor", "run.saved-build": "Run Saved Build", "results.delivery": "Review Delivery",
            "asset.import": "Import", "asset.reimport": "Reimport",
        } as const;
        return async (ref, action) => {
            const selection = { workspace: ref.target?.workspace, subject: { evidence: { result: ref } } };
            const same = (choice: ContextualActionCandidate) => {
                const exact = choice.evidence?.ref;
                return !!exact && exact.receiptId === ref.receiptId && exact.identity === ref.identity && exact.uri === ref.uri;
            };
            if (action === "results.delivery-status") {
                await this.delivery.statusForPackage(ref);
                return [];
            }
            if (action) {
                await this.contextual.openSelection(selection, action, candidate => same(candidate) && !candidate.diagnostic);
                return [];
            }
            const context = await requests.read<ActionContextResult>("sarga/actions/context", selection);
            const offered: Awaited<ReturnType<BuildResultActions>> = (Object.keys(labels) as Array<keyof typeof labels>).flatMap(id => {
                const offer = context.actions.find(choice => choice.id === id);
                if (!offer) return [];
                const candidates = offer.candidates.filter(same);
                const problem = offer.diagnostic ?? (candidates.some(candidate => !candidate.diagnostic) ? undefined
                    : candidates[0]?.diagnostic);
                if (!candidates.length && !problem) return [];
                return [{ id, title: labels[id], problem: problem?.message }];
            });
            return this.delivery.hasStatus(ref)
                ? [...offered, { id: "results.delivery-status", title: "Delivery Status" }] : offered;
        };
    }

    private openResult(ref: ArtefactRef): Promise<void> {
        return ref.format === "sarga-test-matrix"
            ? this.testing.openMatrix(ref, result => this.contextual.openSelection({
                workspace: result.test.target.workspace, subject: { workflow: { testResult: result } },
            }))
            : this.creative.inspectSaved(ref);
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
