import { isDeepStrictEqual } from "node:util";
import * as vscode from "vscode";
import { type ArtefactView, type DeliveryChannel, DeliveryPackageManifest, DeliveryPlan, DeliveryReceipt } from "./CreativeProtocol";
import { escapeHtml, ReadOnlyViews } from "./ReadOnlyViews";
import { ArtefactRef, TargetRef } from "./SargaProtocol";
import { reviewGrant, SargaRequests } from "./SargaRequests";

const receiptStore = "sarga.deliveryReceipts";

export class VsCodeDeliveryViews {
    private readonly retained = new Map<string, DeliveryReceipt>();

    constructor(
        private readonly requests: Pick<SargaRequests, "read" | "run">,
        private readonly views: ReadOnlyViews,
        private readonly storage: vscode.Memento,
    ) {
        for (const receipt of storage.get<readonly DeliveryReceipt[]>(receiptStore, [])) {
            if (receipt.native) this.retained.set(receipt.native.id, receipt);
        }
    }

    async reviewSelection(selection?: DeliveryPlan["request"], expected?: DeliveryChannel): Promise<void> {
        if (!selection?.outputs.length) throw new Error("Select the exact saved package and delivery destination.");
        const plan = await this.requests.read<DeliveryPlan>("sarga/delivery/prepare", selection);
        if (!isDeepStrictEqual(plan.request, selection) || plan.channel.id !== selection.channelId ||
            (expected && (expected.kind !== plan.channel.kind || expected.destination !== plan.channel.destination ||
                expected.requirementsRevision !== plan.channel.requirementsRevision ||
                expected.capabilities.revision !== plan.channel.capabilities.revision))) {
            throw new Error("Sarga returned a different delivery selection. Review the current channel.");
        }
        const detail = [
            plan.channel.label, plan.channel.destination,
            ...new Set(plan.request.outputs.flatMap(ref => ref.launch
                ? [ref.launch.platform && `Platform · ${ref.launch.platform}`, `Build variant · ${ref.launch.variant}`] : [])),
            plan.native && `Action · ${plan.native.actionId} · Build variant · ${plan.native.variantId}`,
            ...plan.request.outputs.map(ref => {
                const artifact = plan.native?.packages.find(item => item.receiptId === ref.receiptId);
                return [artifact?.artifactName, ref.format, ref.uri, ref.receiptId,
                    `Digest ${artifact?.digest ?? ref.identity}`].filter(Boolean).join(" · ");
            }),
            ...(plan.native?.packageManifests ?? []).map(manifestDetails),
        ].filter(Boolean).join("\n");
        const description = [detail, ...plan.diagnostics.map(item => item.message)].join("\n");
        if (plan.channel.kind === "local-review" && !plan.diagnostics.some(item => item.severity === "error")) {
            this.showManualHandoff(plan, description);
            return;
        }
        await this.views.open("Sarga delivery review", description);
        if (!plan.channel.capabilities.available.includes("submit") || plan.diagnostics.some(item => item.severity === "error")) return;
        const grant = await reviewGrant(selection.target.workspace, "delivery.submit", plan.approvalFingerprint, "Submit the reviewed outputs?", detail);
        if (!grant) return;
        const receipt = await this.requests.run<DeliveryReceipt>("sarga/delivery/submit", { selection: plan, grant }, "Submitting reviewed outputs");
        await Promise.all([this.remember(receipt), this.show(receipt)]);
    }

    private showManualHandoff(plan: DeliveryPlan, detail: string): void {
        const files = plan.request.outputs;
        const buttons = files.map((ref, index) => {
            const label = ref.format === "sarga-delivery-manifest" ? "Reveal Manifest" : "Reveal Package";
            return `<button data-action="reveal:${index}">${label}</button>`;
        }).join("");
        this.views.presentationPanel("Sarga delivery review",
            `<h1>Ready for manual handoff</h1><pre>${escapeHtml(detail)}</pre>${buttons}`, [], true, event => {
                if (!/^reveal:\d+$/u.test(event)) return;
                const ref = files[Number(event.slice("reveal:".length))];
                if (ref) void this.reveal(ref).catch((failure: unknown) =>
                    vscode.window.showErrorMessage(failure instanceof Error ? failure.message : String(failure)));
            });
    }

    private async reveal(ref: ArtefactRef): Promise<void> {
        const current = await this.requests.read<ArtefactView>("sarga/artefacts/open", ref);
        const uri = vscode.Uri.parse(current.ref.uri);
        if (!isDeepStrictEqual(current.ref, ref) || uri.scheme !== "file" || uri.authority) {
            throw new Error("Sarga returned a different saved package or manifest.");
        }
        await vscode.commands.executeCommand("revealFileInOS", uri);
    }

    hasStatus(ref: ArtefactRef): boolean {
        return this.receiptsForPackage(ref).length > 0;
    }

    async statusForPackage(ref: ArtefactRef): Promise<void> {
        const target = ref.target;
        const choices = this.receiptsForPackage(ref);
        if (!target || !choices.length) throw new Error("This saved package has no retained delivery receipt.");
        const selected = choices.length === 1 ? choices[0] :
            (await vscode.window.showQuickPick(choices.map(receipt => ({
                label: receipt.plan.channel.label,
                description: receipt.status,
                detail: receipt.native?.id,
                receipt,
            })), { title: "Delivery receipts for this package" }))?.receipt;
        if (!selected) return;
        const current = await this.requests.read<DeliveryReceipt>("sarga/delivery/status", { target, receipt: selected });
        if (current.native?.id !== selected.native?.id || !this.matchesPackage(current, ref)) {
            throw new Error("The provider returned a different delivery receipt.");
        }
        await Promise.all([this.remember(current), this.show(current)]);
    }

    private receiptsForPackage(ref: ArtefactRef): DeliveryReceipt[] {
        return [...this.retained.values()].filter(receipt => this.matchesPackage(receipt, ref)).reverse();
    }

    private matchesPackage(receipt: DeliveryReceipt, ref: ArtefactRef): boolean {
        return !!ref.target && !!ref.receiptId && sameTarget(receipt.plan.request.target, ref.target) &&
            receipt.plan.request.outputs.some(output => output.receiptId === ref.receiptId &&
                output.identity === ref.identity && output.uri === ref.uri && output.format === ref.format);
    }

    private async remember(receipt: DeliveryReceipt): Promise<void> {
        if (!receipt.native) return;
        this.retained.set(receipt.native.id, receipt);
        await this.storage.update(receiptStore, [...this.retained.values()]);
    }

    private show(receipt: DeliveryReceipt): Promise<void> {
        const evidence = [receipt.receipt, ...receipt.evidence].flatMap(ref => ref ? [ref.uri] : []);
        return this.views.open("Sarga delivery receipt", [
            receipt.status, receipt.native?.destination, receipt.native?.id, receipt.native?.providerReceiptId,
            ...receipt.plan.request.outputs.map(ref => {
                const digest = receipt.plan.native?.packages.find(item => item.receiptId === ref.receiptId)?.digest ?? ref.identity;
                return `${ref.receiptId ?? ref.uri} · Digest ${digest}`;
            }),
            ...evidence, ...receipt.diagnostics.map(item => `${item.code}: ${item.message}`),
        ].filter(Boolean).join("\n"));
    }
}

function manifestDetails(manifest: DeliveryPackageManifest): string {
    const identity = manifest.identity;
    const lines = [
        "",
        `${manifest.kind} · ${identity.clientId} · Build ${identity.buildId} · Version ${identity.version}`,
        `Manifest · ${manifest.receiptId} · ${manifest.digest}`,
    ];
    if (manifest.base) {
        const base = manifest.base.identity;
        lines.push(`Base · ${base.clientId} · Build ${base.buildId} · Version ${base.version}`,
            `Base receipt · ${manifest.base.receiptId} · ${manifest.baseDigest}`);
    }
    for (const entry of manifest.content) {
        lines.push(`Chunk ${entry.chunkId} · ${entry.byteSize} bytes · ${entry.receiptId} · ${entry.digest}`);
        if (entry.dependencies.length) lines.push(`Dependencies · ${entry.dependencies.join(", ")}`);
    }
    return lines.join("\n");
}

function sameTarget(left: TargetRef, right: TargetRef): boolean {
    return left.workspace.root === right.workspace.root && left.workspace.id === right.workspace.id &&
        left.module === right.module && left.target === right.target &&
        left.moduleRoot === right.moduleRoot && left.sdk === right.sdk && left.dialect === right.dialect;
}
