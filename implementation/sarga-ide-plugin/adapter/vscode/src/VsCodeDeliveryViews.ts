import { posix } from "node:path";
import * as vscode from "vscode";
import { DeliveryChannel, DeliveryPackageManifest, DeliveryPlan, DeliveryReceipt } from "./CreativeProtocol";
import { ReadOnlyViews } from "./ReadOnlyViews";
import { TargetRef } from "./SargaProtocol";
import { reviewGrant, SargaRequests } from "./SargaRequests";
import { readSavedArtefacts } from "./SavedArtefacts";
import { VsCodeProjectActions } from "./VsCodeProjectActions";

const receiptStore = "sarga.deliveryReceipts";

export class VsCodeDeliveryViews {
    private readonly retained = new Map<string, DeliveryReceipt>();

    constructor(
        private readonly projects: Pick<VsCodeProjectActions, "activeTarget">,
        private readonly requests: Pick<SargaRequests, "command" | "read" | "run">,
        private readonly views: ReadOnlyViews,
        private readonly storage: vscode.Memento,
    ) {
        for (const receipt of storage.get<readonly DeliveryReceipt[]>(receiptStore, [])) {
            if (receipt.native) this.retained.set(receipt.native.id, receipt);
        }
    }

    bind(): vscode.Disposable[] {
        return [
            this.requests.command("sarga.reviewDelivery", location => this.review(location)),
            this.requests.command("sarga.deliveryStatus", location => this.status(location)),
        ];
    }

    private async review(location: unknown): Promise<void> {
        const target = await this.projects.activeTarget(location);
        if (!target) return;
        const channels = await this.requests.read<readonly DeliveryChannel[]>("sarga/delivery/channels", target);
        const channel = (await vscode.window.showQuickPick(channels.map(item => ({
            label: item.label,
            description: item.destination ?? item.kind,
            detail: [...item.formats, ...item.prerequisites.map(diagnostic => diagnostic.message)].join(" · "),
            item,
        })), { title: "Distribution channel" }))?.item;
        if (!channel) return;
        if (channel.prerequisites.some(diagnostic => diagnostic.severity === "error")) {
            await this.views.open(channel.label, channel.prerequisites.map(diagnostic => diagnostic.message).join("\n"));
            return;
        }
        const action = channel.actions.length > 1
            ? await vscode.window.showQuickPick([...channel.actions], { title: "Delivery action" })
            : channel.actions[0];
        if (channel.actions.length && !action) return;
        const refs = (await readSavedArtefacts(this.requests, target))
            .filter(({ metadata, ref }) => (!metadata.availability || metadata.availability === "current") &&
                (!channel.variantId || metadata.variantId === channel.variantId) &&
                (!channel.formats.length || channel.formats.includes(ref.format)) &&
                (!channel.actions.length || !!ref.receiptId)).map(({ ref }) => ref);
        const picked = await vscode.window.showQuickPick(refs.map(ref => ({
            label: posix.basename(vscode.Uri.parse(ref.uri).path) || ref.format,
            description: ref.format, detail: [ref.receiptId ?? ref.identity, ref.uri].join(" · "), ref,
        })), { title: "Exact delivery outputs", canPickMany: true });
        if (!picked?.length) return;
        await this.reviewSelection({ target, channelId: channel.id, outputs: picked.map(item => item.ref), actionId: action });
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

    private async status(location: unknown): Promise<void> {
        const target = await this.projects.activeTarget(location);
        if (!target) return;
        const choices = [...this.retained.values()]
            .filter(receipt => sameTarget(receipt.plan.request.target, target))
            .reverse()
            .map(receipt => ({
                label: `${receipt.plan.channel.label} · ${receipt.status}`,
                description: receipt.native?.destination,
                detail: receipt.native?.id,
                receipt,
            }));
        if (!choices.length) throw new Error("This target has no retained delivery receipts in this workspace.");
        const selected = await vscode.window.showQuickPick(choices, { title: "Retained Sarga delivery" });
        if (!selected) return;
        const current = await this.requests.read<DeliveryReceipt>("sarga/delivery/status", { target, receipt: selected.receipt });
        await Promise.all([this.remember(current), this.show(current)]);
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
    return left.workspace.root === right.workspace.root && left.module === right.module && left.target === right.target &&
        left.moduleRoot === right.moduleRoot && left.sdk === right.sdk && left.dialect === right.dialect;
}
