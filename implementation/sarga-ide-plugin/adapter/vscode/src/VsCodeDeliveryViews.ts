import * as vscode from "vscode";
import { DeliveryPackageManifest, DeliveryPlan, DeliveryReceipt } from "./CreativeProtocol";
import { ReadOnlyViews } from "./ReadOnlyViews";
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

    async reviewSelection(selection?: DeliveryPlan["request"]): Promise<void> {
        if (!selection?.outputs.length) throw new Error("Select the exact saved package and delivery destination.");
        const plan = await this.requests.read<DeliveryPlan>("sarga/delivery/prepare", selection);
        const detail = [
            plan.channel.destination ?? plan.channel.label,
            plan.native && `Action · ${plan.native.actionId} · Build variant · ${plan.native.variantId}`,
            ...plan.request.outputs.map(ref => {
                const artifact = plan.native?.packages.find(item => item.receiptId === ref.receiptId);
                return [artifact?.artifactName, ref.format, ref.uri, ref.receiptId,
                    `Digest ${artifact?.digest ?? ref.identity}`].filter(Boolean).join(" · ");
            }),
            ...(plan.native?.packageManifests ?? []).map(manifestDetails),
        ].filter(Boolean).join("\n");
        await this.views.open("Sarga delivery review", [detail, ...plan.diagnostics.map(item => item.message)].join("\n"));
        if (!plan.channel.capabilities.available.includes("submit") || plan.diagnostics.some(item => item.severity === "error")) return;
        const grant = await reviewGrant(selection.target.workspace, "delivery.submit", plan.approvalFingerprint, "Submit the reviewed outputs?", detail);
        if (!grant) return;
        const receipt = await this.requests.run<DeliveryReceipt>("sarga/delivery/submit", { selection: plan, grant }, "Submitting reviewed outputs");
        await Promise.all([this.remember(receipt), this.show(receipt)]);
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
