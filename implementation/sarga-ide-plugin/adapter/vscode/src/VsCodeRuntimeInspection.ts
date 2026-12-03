import * as vscode from "vscode";
import { readSavedArtefacts } from "./SavedArtefacts";
import { ArtefactView } from "./CreativeProtocol";
import { ReadOnlyViews } from "./ReadOnlyViews";
import { ArtefactRef, RunRef, RuntimeCapture, RuntimeObservation, TargetRef } from "./SargaProtocol";
import { reviewGrant, SargaRequests } from "./SargaRequests";

const baseTopics = ["boundary", "process", "source"];
const topicsFor = (run: RunRef) => run.nativeBinding
    ? [...baseTopics, "world", "entity", "visual", "gameplay", "replication"] : baseTopics;

type RuntimeInsightsPlan = {
    readonly receipt: ArtefactRef; readonly reviewRevision: string;
    readonly observation: { readonly binding: Readonly<Record<string, string>>; readonly sequence: number };
};
const traceFormat = "sarga-runtime-trace";
const formats = new Set([traceFormat, "sarga-unreal-log", "sarga-unreal-insights", "sarga-unreal-frame", "sarga-unreal-screenshot"]);

export class VsCodeRuntimeInspection {
    private readonly recent = new Map<string, RuntimeCapture>();

    constructor(private readonly requests: SargaRequests, private readonly views: ReadOnlyViews) {}

    async show(run: RunRef | undefined, target: TargetRef, capture: boolean): Promise<void> {
        if (!vscode.workspace.isTrusted) throw new Error("Trust the workspace before inspecting Sarga runtime evidence.");
        if (capture) {
            if (!run?.sdkReview) throw new Error("Select a managed SDK run to capture runtime evidence.");
            await this.capture(run, target);
            return;
        }
        const captures = [...this.recent.values()].filter(item => {
            const owner = item.run.build.target;
            return owner?.workspace.root === target.workspace.root && owner.module === target.module && owner.target === target.target;
        });
        const comparable = captures.some((item, index) => captures.slice(index + 1).some(other => other.kind === item.kind));
        const modes = ["Saved evidence"];
        if (run?.sdkReview) modes.unshift("Live checkpoint");
        if (comparable) modes.push("Compare recent captures");
        const mode = await vscode.window.showQuickPick(modes, { title: "Sarga runtime inspection" });
        if (mode === "Live checkpoint" && run) await this.inspect(run);
        if (mode === "Compare recent captures") await this.compare(captures);
        if (mode === "Saved evidence") {
            const receipt = await this.savedCapture(target);
            if (receipt) await this.openCapture(receipt);
        }
    }

    private async compare(captures: RuntimeCapture[]): Promise<void> {
        const choices = captures.map(capture => ({
            label: capture.kind,
            description: capture.run.nativeBinding?.roleId ?? capture.run.role,
            detail: capture.artefact.receiptId,
            capture,
        }));
        const before = await vscode.window.showQuickPick(
            choices.filter(left => choices.some(right => left !== right && left.capture.kind === right.capture.kind)),
            { title: "First runtime capture" });
        if (!before) return;
        const after = await vscode.window.showQuickPick(
            choices.filter(choice => choice !== before && choice.capture.kind === before.capture.kind),
            { title: "Second runtime capture" });
        if (!after) return;
        const result = await this.requests.read("sarga/runtime/compare", { before: before.capture, after: after.capture });
        await this.views.open("Sarga runtime comparison", JSON.stringify(result, null, 2));
    }

    private async savedCapture(target: TargetRef): Promise<ArtefactRef | undefined> {
        const receipts = await readSavedArtefacts(this.requests, target);
        const captures = receipts.flatMap(({ ref, metadata }) =>
            ref.receiptId && metadata.availability === "current" && formats.has(ref.format) ? [{
                label: ref.format, description: ref.receiptId, detail: ref.uri, ref,
            }] : []);
        if (!captures.length) throw new Error("No saved SDK runtime captures are available for this target.");
        return (await vscode.window.showQuickPick(captures, { title: "Saved Sarga runtime receipt" }))?.ref;
    }

    private async openCapture(ref: ArtefactRef): Promise<void> {
        if (!ref.receiptId) throw new Error("The SDK did not return a capture receipt.");
        const capture = await this.requests.read<ArtefactView>("sarga/artefacts/open", ref);
        if (capture.ref.format === "sarga-unreal-insights") {
            const target = ref.target;
            if (!target) throw new Error("Select the target that owns the saved trace.");
            const plan = await this.requests.read<RuntimeInsightsPlan>("sarga/runtime/insightsPlan", ref);
            const { binding, sequence } = plan.observation;
            const grant = await reviewGrant(target.workspace, "unreal-insights.open", plan.reviewRevision,
                "Open this saved trace in Unreal Insights?", `${ref.receiptId} · ${ref.identity}\n` +
                    `${binding.roleId} · ${binding.worldId ?? ""} · checkpoint ${sequence}`);
            if (!grant) return;
            const handoff = await this.requests.run("sarga/runtime/insightsOpen", { selection: plan, grant }, "Opening Unreal Insights");
            await this.views.open("Unreal Insights", JSON.stringify(handoff, null, 2));
        } else if (["sarga-unreal-frame", "sarga-unreal-screenshot"].includes(capture.ref.format)) {
            const uri = vscode.Uri.parse(capture.ref.uri, true);
            if (uri.scheme !== "file") throw new Error("The SDK did not return a local capture file.");
            await vscode.commands.executeCommand("vscode.open", uri);
        } else {
            await this.views.open("Sarga runtime evidence", capture.representation ?? JSON.stringify(capture, null, 2));
        }
    }

    private async inspect(run: RunRef, recordedReceiptId?: string): Promise<void> {
        const observation = await this.requests.read<RuntimeObservation>("sarga/runtime/inspect", {
            run, topics: topicsFor(run), recordedReceiptId,
        });
        await this.views.open("Sarga runtime observation", JSON.stringify(observation, null, 2));
    }

    private async capture(run: RunRef, target: TargetRef): Promise<void> {
        const topics = topicsFor(run);
        const observation = await this.requests.read<RuntimeObservation>("sarga/runtime/inspect", { run, topics });
        if (!observation.revision) throw new Error("The SDK did not return a checkpoint revision to review.");
        const kinds = observation.captureKinds ?? [];
        if (!kinds.length) throw new Error("The SDK reported no captures for this checkpoint.");
        const kind = kinds.length === 1 ? kinds[0] :
            await vscode.window.showQuickPick([...kinds], { title: "Sarga runtime capture" });
        if (!kind) return;
        const identity = [run.nativeBinding?.roleId ?? run.role, observation.world, observation.profile].filter(Boolean).join(" · ");
        const grant = await reviewGrant(target.workspace, "inspection.capture", observation.captureReviewRevisions?.[kind] ?? target.graphFingerprint,
            "Save this SDK runtime capture?", `${kind} · ${identity} · checkpoint ${observation.sequence}`);
        if (!grant) return;
        const evidence = await this.requests.run<RuntimeCapture>("sarga/runtime/capture", {
            query: { run, topics, observedAt: observation.sequence },
            kind, grant, reviewedObservation: observation,
        }, "Saving Sarga runtime evidence");
        if (!evidence.artefact.receiptId) throw new Error("The SDK did not return a capture receipt.");
        this.recent.set(evidence.artefact.receiptId, evidence);
        if (kind === "trace") await this.inspect(run, evidence.artefact.receiptId);
        else await this.openCapture(evidence.artefact);
    }
}
