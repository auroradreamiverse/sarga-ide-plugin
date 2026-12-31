import { isDeepStrictEqual } from "node:util";
import * as vscode from "vscode";
import type { ActionContextResult, ContextualRunResults } from "./ActionContextProtocol";
import { readSavedArtefacts, readScopedArtefacts } from "./SavedArtefacts";
import { ArtefactView } from "./CreativeProtocol";
import { escapeHtml, ReadOnlyViews } from "./ReadOnlyViews";
import { isRunProgressAction, VsCodeRunProgress } from "./VsCodeRunProgress";
import { ArtefactRef, RunRef, RuntimeCapture, RuntimeCaptureOption, RuntimeObservation, TargetRef } from "./SargaProtocol";
import { reviewGrant, SargaRequests } from "./SargaRequests";

const topics = ["boundary", "process", "source"];
const gameTopics = [...topics, "world", "entity", "visual", "gameplay", "replication"];
const traceFormat = "sarga-runtime-trace";
const formats = new Set([traceFormat, "sarga-unreal-log", "sarga-unreal-insights", "sarga-unreal-frame"]);

export class VsCodeRuntimeInspection {
    private readonly recent = new Map<string, RuntimeCapture>();

    constructor(private readonly requests: Pick<SargaRequests, "read" | "run">, private readonly views: ReadOnlyViews) {}

    async showResults(run: RunRef, evidence: ContextualRunResults | undefined,
        open?: (ref: ArtefactRef) => Promise<void>): Promise<void> {
        const target = run.build.target;
        if (!target || !evidence) throw new Error("Select the exact recorded Sarga run and role.");
        const operation = evidence.operationId === run.nativeOperationId ? evidence.operationId : undefined;
        const notes: string[] = [];
        const rows = new Map<string, { ref: ArtefactRef; state?: string }>();
        const retain = (ref: ArtefactRef, state?: string) => {
            if (ref.receiptId && isDeepStrictEqual(ref.target, target)) {
                rows.set(JSON.stringify([ref.receiptId, ref.identity]), { ref, state });
            }
        };
        for (const ref of evidence.outputs) retain(ref);
        for (const item of this.recent.values()) {
            if (item.run.id === run.id && item.run.role === run.role && item.run.nativeRunId === run.nativeRunId &&
                isDeepStrictEqual(item.run.build, run.build)) retain(item.artefact);
        }
        if (operation) {
            try {
                const receipts = await readScopedArtefacts(this.requests, { target, operationId: operation });
                for (const row of receipts) {
                    if (row.ref.nativeOperationId === operation && (!row.metadata.roleId || row.metadata.roleId === run.role)) {
                        retain(row.ref, row.metadata.availability);
                    }
                }
            } catch (failure) {
                notes.push(failure instanceof Error ? failure.message : String(failure));
            }
        } else {
            notes.push("Sarga did not report a separate native operation for this role.");
        }
        if (run.nativeRunId && run.sdkReview) {
            try {
                for (const { ref, metadata } of await readSavedArtefacts(this.requests, target)) {
                    if (formats.has(ref.format) && captureBelongsToRun(metadata.runtimeCapture, run)) {
                        retain(ref, metadata.availability);
                    }
                }
            } catch (failure) {
                notes.push(failure instanceof Error ? failure.message : String(failure));
            }
        }
        if (evidence.sharedLogs) notes.push("The run reported shared logs without a link to this role.");
        const logs = [...new Set([...evidence.logs.map(ref => ref.uri), ...evidence.liveLogs])];
        const results = [...rows.values()];
        const progress = new VsCodeRunProgress(async (ref, action) => {
            const row = results.find(item => isDeepStrictEqual(item.ref, ref));
            if (!row) return [];
            const problem = row.state && row.state !== "current" ? `This saved output is ${row.state}.` : undefined;
            if (action && !problem) {
                if (formats.has(ref.format)) await this.openCapture(ref);
                else if (open) await open(ref);
                else {
                    const retained = await this.requests.read<ArtefactView>("sarga/artefacts/open", ref);
                    await this.views.open("Sarga retained run result", retained.representation ?? JSON.stringify(retained, null, 2));
                }
            }
            return [{ id: "results.open", title: "Open Result", problem }];
        }, "Run");
        progress.completeOutputs(results.map(row => row.ref), undefined, run.id);
        const description = [
            `${run.id} · ${run.role} · ${run.destinationId}`,
            evidence.phase, operation && `SDK operation · ${operation}`,
            ...logs.map(uri => `Log · ${uri}`), ...notes,
        ].filter(Boolean).join("\n");
        const markup = () => `<pre>${escapeHtml(description)}</pre>${progress.render()}`;
        let closed = false;
        const panel = this.views.presentationPanel("Sarga Run", markup(), [], true, event => {
            if (isRunProgressAction(event)) void progress.select(event, () => {
                if (!closed) this.views.updatePresentationPanel(panel, "Sarga Run", markup(), [], true);
            });
        });
        panel.onDidDispose(() => { closed = true; });
    }

    async showContext(run: RunRef, observation?: RuntimeObservation): Promise<void> {
        if (!vscode.workspace.isTrusted) throw new Error("Trust the workspace before inspecting Sarga runtime evidence.");
        await this.inspect(run, undefined, observation);
    }

    async captureContext(run: RunRef, observation?: RuntimeObservation, option?: RuntimeCaptureOption): Promise<void> {
        const target = run.build.target;
        if (!target || !run.sdkReview || !vscode.workspace.isTrusted) {
            throw new Error("Select a managed SDK run in a trusted Sarga workspace.");
        }
        await this.capture(run, target, observation, option);
    }

    async debugCheckpoint(run: RunRef, receipt?: ArtefactRef): Promise<RuntimeObservation> {
        if (!vscode.workspace.isTrusted) throw new Error("Trust the workspace before inspecting Sarga runtime evidence.");
        const target = run.build.target;
        if (!target) throw new Error("Choose the exact Sarga runtime role.");
        if (receipt) {
            const observation = await this.requests.read<RuntimeObservation>("sarga/runtime/inspect", {
                run, topics: gameTopics, recordedReceiptId: receipt.receiptId, recordedReceiptDigest: receipt.identity,
            });
            return exactObservation(run, observation);
        }
        const current = await this.requests.read<ActionContextResult>("sarga/actions/context", {
            workspace: target.workspace, subject: { workflow: { run } },
        });
        const action = current.actions.find(item => item.id === "run.inspect");
        const selected = action?.candidates.find(candidate => isDeepStrictEqual(candidate.workflow?.run, run));
        const diagnostic = action?.diagnostic ?? selected?.diagnostic;
        if (diagnostic) throw new Error(diagnostic.message);
        return exactObservation(run, selected?.workflow?.runtime);
    }

    async debugCapture(run: RunRef, observed: RuntimeObservation, option: RuntimeCaptureOption): Promise<RuntimeCapture | undefined> {
        const target = run.build.target;
        if (!target || !run.sdkReview || !vscode.workspace.isTrusted) {
            throw new Error("Select the managed SDK run in a trusted Sarga workspace.");
        }
        const current = await this.debugCheckpoint(run);
        if (!observed.revision || current.revision !== observed.revision || current.sequence !== observed.sequence ||
            !current.captureOptions?.some(item => isDeepStrictEqual(item, option))) {
            throw new Error("The runtime checkpoint changed. Review the current capture.");
        }
        return this.capture(run, target, current, option, true);
    }

    async openDebugCapture(ref: ArtefactRef): Promise<void> {
        return this.openCapture(ref, true);
    }

    private async openCapture(ref: ArtefactRef, exact = false): Promise<void> {
        if (!ref.receiptId) throw new Error("The SDK did not return a capture receipt.");
        const capture = await this.requests.read<ArtefactView>("sarga/artefacts/open", ref);
        if (exact && !isDeepStrictEqual(capture.ref, ref)) throw new Error("Sarga returned a different runtime evidence receipt.");
        if (capture.ref.format === "sarga-unreal-insights" && await this.offerInsights(capture.ref)) return;
        if (capture.ref.format === "sarga-unreal-frame") {
            const uri = vscode.Uri.parse(capture.ref.uri, true);
            if (uri.scheme !== "file") throw new Error("The SDK did not return a local capture file.");
            await vscode.commands.executeCommand("vscode.open", uri);
        } else {
            await this.views.open("Sarga runtime evidence", capture.representation ?? JSON.stringify(capture, null, 2));
        }
    }

    private async offerInsights(ref: ArtefactRef): Promise<boolean> {
        const mode = await vscode.window.showQuickPick(["Open in Unreal Insights", "View receipt"], {
            title: "Saved Insights trace",
        });
        if (mode !== "Open in Unreal Insights") return mode === undefined;
        const target = ref.target;
        if (!target) throw new Error("The trace receipt does not identify a Sarga target.");
        const grant = await reviewGrant(target.workspace, "inspection.open-native", ref.identity,
            "Open the saved trace in Unreal Insights?", `${ref.receiptId} · ${ref.identity}`);
        if (grant) {
            const locator = await this.requests.read<string>("sarga/runtime/openSavedInsights", { selection: ref, grant });
            await this.views.open("Unreal Insights capture", locator);
        }
        return true;
    }

    private async inspect(run: RunRef, recordedReceiptId?: string, observed?: RuntimeObservation): Promise<void> {
        const requested = run.nativeBinding?.worldId ? gameTopics : topics;
        const observation = observed ?? await this.requests.read<RuntimeObservation>("sarga/runtime/inspect", {
            run, topics: requested, recordedReceiptId,
        });
        const entities = [...new Set(observation.gameRecords?.flatMap(record => record.entity ? [record.entity] : []) ?? [])];
        await this.views.open("Sarga runtime observation", JSON.stringify(observation, null, 2), entities.length > 0);
        if (entities.length === 0) return;
        const entity = await vscode.window.showQuickPick(entities, {
            title: "Inspect an observed SDK entity",
            placeHolder: "Choose an entity in this checkpoint",
            ignoreFocusOut: true,
        });
        if (entity) {
            const selected = await this.requests.read<RuntimeObservation>("sarga/runtime/inspect", {
                run, entity, topics: requested, observedAt: observation.sequence, recordedReceiptId,
                ...(observed?.world ? { world: observed.world } : {}),
            });
            await this.views.open("Sarga runtime entity", JSON.stringify(selected, null, 2));
        }
    }

    private async capture(run: RunRef, target: TargetRef, observed?: RuntimeObservation,
        option?: RuntimeCaptureOption, inline = false): Promise<RuntimeCapture | undefined> {
        let observation = observed ?? await this.requests.read<RuntimeObservation>("sarga/runtime/inspect", { run, topics });
        if (option && (option.state !== "supported" || option.prerequisites.length > 0)) {
            throw new Error(option.prerequisites.map(item => item.message).join("\n") || "The SDK cannot perform the selected capture.");
        }
        if (!observation.revision) throw new Error("The SDK did not return a checkpoint revision to review.");
        const kinds = observation.captureKinds ?? [];
        if (!kinds.length && !option) throw new Error("The SDK reported no captures for this checkpoint.");
        const kind = option?.id ?? (kinds.length === 1 ? kinds[0] :
            await vscode.window.showQuickPick([...kinds], { title: "Sarga runtime capture" }));
        if (!kind) return;
        let captureFrame = option?.frame;
        if (!inline && kind === "unreal-frame" && captureFrame === undefined) {
            const input = await vscode.window.showInputBox({
                title: "Sarga frame index",
                prompt: "Leave empty to capture the current frame.",
                validateInput: value => value === "" || (/^[0-9]+$/.test(value) && Number.isSafeInteger(Number(value)))
                    ? undefined : "Enter a nonnegative frame index.",
            });
            if (input === undefined) return;
            if (input !== "") {
                captureFrame = Number(input);
                observation = await this.requests.read<RuntimeObservation>("sarga/runtime/inspect", {
                    run, topics, observedAt: observation.sequence, captureFrame,
                });
                if (!observation.captureKinds?.includes(kind)) {
                    const prerequisites = observation.captureOptions?.find(option => option.id === kind)?.prerequisites;
                    throw new Error(prerequisites?.map(item => item.message).join("\n") || "The SDK cannot capture this frame.");
                }
            }
        }
        const identity = [run.nativeBinding?.roleId ?? run.role, observation.world, observation.profile].filter(Boolean).join(" · ");
        const grant = await reviewGrant(target.workspace, "inspection.capture", target.graphFingerprint,
            "Save this SDK runtime capture?", `${kind} · ${identity} · checkpoint ${observation.sequence}`);
        if (!grant) return;
        const evidence = await this.requests.run<RuntimeCapture>("sarga/runtime/capture", {
            query: { run, topics: inline ? gameTopics : topics, observedAt: observation.sequence, captureFrame,
                ...(observed?.world ? { world: observed.world } : {}) },
            kind, grant, reviewedObservation: observation,
        }, "Saving Sarga runtime evidence");
        if (!evidence.artefact.receiptId) throw new Error("The SDK did not return a capture receipt.");
        if (inline && (!isDeepStrictEqual(evidence.run, run) || evidence.observationSequence !== observation.sequence)) {
            throw new Error("The SDK returned evidence for a different checkpoint or role.");
        }
        this.recent.set(evidence.artefact.receiptId, evidence);
        if (inline) return evidence;
        if (kind === "trace") await this.inspect(run, evidence.artefact.receiptId);
        else await this.openCapture(evidence.artefact);
    }
}

function exactObservation(run: RunRef, observation: RuntimeObservation | undefined): RuntimeObservation {
    if (!observation || !isDeepStrictEqual(observation.run, run)) {
        throw new Error("Sarga did not report a runtime checkpoint for this exact role.");
    }
    return observation;
}

function captureBelongsToRun(data: string | undefined, run: RunRef): boolean {
    if (!data || !run.sdkReview || !run.nativeRunId) return false;
    try {
        const capture = JSON.parse(data) as { observation?: { ownerGeneration?: string; binding?: Partial<{
            runId: string; roleId: string; destinationId: string; buildFingerprint: string;
        }> } };
        const observation = capture?.observation;
        const binding = observation?.binding;
        return observation?.ownerGeneration === run.sdkReview.hostGeneration && binding?.runId === run.nativeRunId &&
            binding.roleId === run.role && binding.destinationId === run.destinationId &&
            binding.buildFingerprint === (run.nativeBinding?.buildFingerprint ?? run.sdkReview.buildFingerprint);
    } catch {
        return false;
    }
}
