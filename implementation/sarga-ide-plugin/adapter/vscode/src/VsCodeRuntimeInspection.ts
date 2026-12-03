import * as vscode from "vscode";
import { readSavedArtefacts } from "./SavedArtefacts";
import { ReadOnlyViews } from "./ReadOnlyViews";
import { RunRef, RuntimeCapture, RuntimeObservation, TargetRef } from "./SargaProtocol";
import { reviewGrant, SargaRequests } from "./SargaRequests";

const topics = ["boundary", "process", "source"];
const traceFormat = "sarga-runtime-trace";

export class VsCodeRuntimeInspection {
    constructor(private readonly requests: SargaRequests, private readonly views: ReadOnlyViews) {}

    async show(run: RunRef, target: TargetRef, capture: boolean): Promise<void> {
        if (!vscode.workspace.isTrusted) throw new Error("Trust the workspace before inspecting a Sarga run.");
        if (!run.sdkReview) throw new Error("Select a managed SDK run to inspect runtime checkpoints.");
        if (capture) {
            await this.capture(run, target);
            return;
        }
        const mode = await vscode.window.showQuickPick(["Live checkpoint", "Saved trace"], { title: "Sarga runtime inspection" });
        if (!mode) return;
        if (mode === "Live checkpoint") {
            await this.inspect(run);
        } else {
            const receipt = await this.savedTrace(target);
            if (receipt) await this.inspect(run, receipt);
        }
    }

    private async savedTrace(target: TargetRef): Promise<string | undefined> {
        const receipts = await readSavedArtefacts(this.requests, target, traceFormat);
        const traces = receipts.flatMap(({ ref, metadata }) => ref.receiptId && metadata.availability === "current" ? [{
            label: ref.receiptId, description: ref.uri, receipt: ref.receiptId,
        }] : []);
        if (!traces.length) throw new Error("No saved SDK runtime traces are available for this target.");
        return (await vscode.window.showQuickPick(traces, { title: "Saved Sarga trace receipt" }))?.receipt;
    }

    private async inspect(run: RunRef, recordedReceiptId?: string): Promise<void> {
        const observation = await this.requests.read<RuntimeObservation>("sarga/runtime/inspect", {
            run, topics, recordedReceiptId,
        });
        await this.views.open("Sarga runtime observation", JSON.stringify(observation, null, 2));
    }

    private async capture(run: RunRef, target: TargetRef): Promise<void> {
        const observation = await this.requests.read<RuntimeObservation>("sarga/runtime/inspect", { run, topics });
        if (!observation.revision) throw new Error("The SDK did not return a checkpoint revision to review.");
        const grant = await reviewGrant(target.workspace, "inspection.capture", target.graphFingerprint,
            "Save this SDK runtime trace?", `${run.role} · checkpoint ${observation.sequence} · ${observation.profile}`);
        if (!grant) return;
        const evidence = await this.requests.run<RuntimeCapture>("sarga/runtime/capture", {
            query: { run, topics, observedAt: observation.sequence },
            kind: "trace", grant, reviewedObservation: observation,
        }, "Saving Sarga runtime trace");
        if (!evidence.artefact.receiptId) throw new Error("The SDK did not return a trace receipt.");
        await this.inspect(run, evidence.artefact.receiptId);
    }
}
