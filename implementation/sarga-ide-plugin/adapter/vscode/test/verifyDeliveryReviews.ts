import { strict as assert } from "node:assert";
import { setTimeout as delay } from "node:timers/promises";
import * as vscode from "vscode";
import type { DeliveryChannel, DeliveryPlan, DeliveryReceipt } from "../src/CreativeProtocol";
import { ReadOnlyViews } from "../src/ReadOnlyViews";
import type { ArtefactRef, TargetRef } from "../src/SargaProtocol";
import { VsCodeDeliveryViews } from "../src/VsCodeDeliveryViews";
import { sdkReviews } from "./SdkReviewFixture";
import { chooseDialogButton, chooseQuickPickItem, dismissQuickInput, fillInputBox } from "./WorkbenchSelection";

export async function verifyDeliveryReviews(context: vscode.ExtensionContext, root: vscode.Uri, portFile: string): Promise<void> {
    const target: TargetRef = {
        workspace: { id: "delivery", root: root.toString(), revision: 1 },
        module: ":course", target: "package", sdk: "sarga", graphFingerprint: "course-graph", dialect: "KOTLIN",
    };
    const channel: DeliveryChannel = {
        id: "course-private", kind: "provider", label: "Course private channel", destination: "Course QA",
        formats: ["sarga.artifact.uri"], capabilities: { available: ["submit"], unavailable: {}, revision: "course-provider-1" },
        actions: ["application", "patch"], prerequisites: [], variantId: "development",
    };
    const unavailable: DeliveryChannel = { ...channel, id: "channel-unavailable", destination: undefined, label: "Unconfigured channel",
        prerequisites: [{ severity: "error", code: "PROVIDER_UNAVAILABLE", message: "Configure the private delivery provider." }] };
    const patch: ArtefactRef = {
        target, uri: vscode.Uri.joinPath(root, "CoursePatch.zip").toString(),
        identity: "course-patch-digest", receiptId: "course-patch", format: "sarga.artifact.uri",
    };
    const plan: DeliveryPlan = {
        request: { target, channelId: channel.id, outputs: [patch], actionId: "patch" },
        channel, fingerprint: "course-patch-selection", diagnostics: [], approvalFingerprint: "course-patch-review",
        native: { id: "native-patch", actionId: "patch", variantId: "development",
            packages: [{ receiptId: "course-patch", digest: patch.identity, format: patch.format, artifactName: "CoursePatch.zip" }],
            packageManifests: [{
                schemaVersion: 1, receiptId: "patch-manifest", digest: "patch-manifest-digest", kind: "patch", targetId: ":course:package",
                identity: { clientId: "course", buildId: "course-build-2", version: "2.0.1" },
                base: { receiptId: "base-manifest", identity: { clientId: "course", buildId: "course-build-1", version: "2.0.0" } },
                baseDigest: "base-digest",
                content: [
                    { chunkId: "course-terrain", receiptId: "terrain-output", digest: "terrain-digest", byteSize: 1024, dependencies: [] },
                    { chunkId: "course-props", receiptId: "props-output", digest: "props-digest", byteSize: 512, dependencies: ["course-terrain"] },
                ],
            }] },
    };
    const submitted: DeliveryReceipt = { plan, status: "queued", evidence: [], diagnostics: [], native: {
        id: "course-qa-receipt", idempotencyKey: "course-patch-review", providerReceiptId: "provider-qa-id", destination: "Course QA",
    } };
    const current: DeliveryReceipt = { ...submitted, status: "published", receipt: patch };
    const readOnly: DeliveryChannel = { ...channel, id: "local-package-review", label: "Local package review",
        destination: undefined, formats: [], actions: [], variantId: undefined,
        capabilities: { ...channel.capabilities, available: [] } };
    const reviewOnly: DeliveryPlan = {
        request: { target, channelId: readOnly.id, outputs: [patch], actionId: undefined },
        channel: readOnly,
        fingerprint: "course-local-package-review",
        approvalFingerprint: "course-local-package-review",
        diagnostics: [{ severity: "warning", code: "LOCAL_REVIEW", message: "Only a local package review is available." }],
    };
    const channels = { method: "sarga/delivery/channels", input: target, result: [channel, unavailable, readOnly] };
    const outputs = { method: "sarga/artefacts/list", input: { target, format: undefined, cursor: undefined }, result: {
        revision: "patch-inventory", items: [
            { ref: { ...patch, receiptId: "stale-patch" }, metadata: { availability: "stale", variantId: "development" } },
            { ref: { ...patch, receiptId: "shipping-patch" }, metadata: { availability: "current", variantId: "shipping" } },
            { ref: { ...patch, receiptId: "log-output", format: "text/plain" }, metadata: { availability: "current", variantId: "development" } },
            { ref: { ...patch, receiptId: undefined }, metadata: { availability: "current", variantId: "development" } },
            { ref: patch, metadata: { availability: "current", variantId: "development" } },
        ],
    } };
    const prepare = { method: "sarga/delivery/prepare", input: plan.request, result: plan };
    const sdk = sdkReviews(target, [
        channels,
        channels,
        outputs,
        prepare,
        { method: "sarga/delivery/submit", input: { selection: plan }, grantAction: "delivery.submit",
            grantFingerprint: plan.approvalFingerprint, result: submitted },
        { method: "sarga/delivery/status", input: { target, receipt: submitted }, result: current },
        channels,
        { method: "sarga/artefacts/list", input: { target, format: undefined, cursor: undefined }, result: {
            revision: "local-inventory", items: [{ ref: patch, metadata: { availability: "current" } }],
        } },
        { method: "sarga/delivery/prepare", input: reviewOnly.request, result: reviewOnly },
        channels,
        channels,
        channels, outputs,
        channels, outputs, prepare,
        prepare,
    ]);
    const storage = context.workspaceState;
    const views = new ReadOnlyViews();
    let activeTarget: TargetRef | undefined = target;
    const projects = { activeTarget: async () => activeTarget };
    let delivery = new VsCodeDeliveryViews(projects, sdk.requests, views, storage);
    let bindings = delivery.bind();
    try {
        await assert.rejects(Promise.resolve(vscode.commands.executeCommand("sarga.deliveryStatus", root)),
            /no retained delivery receipts/u);
        const rejected = vscode.commands.executeCommand("sarga.reviewDelivery", root);
        await chooseQuickPickItem(portFile, "Distribution channel", unavailable.label);
        await rejected;
        assertEvidence("Configure the private delivery provider.");

        const review = vscode.commands.executeCommand("sarga.reviewDelivery", root);
        await fillInputBox(portFile, "Distribution channel", channel.label);
        await vscode.commands.executeCommand("workbench.action.acceptSelectedQuickOpenItem");
        await chooseQuickPickItem(portFile, "Delivery action", "patch");
        await chooseQuickPickItem(portFile, "Exact delivery outputs", "CoursePatch.zip", true);
        await vscode.commands.executeCommand("workbench.action.acceptSelectedQuickOpenItem");
        await assertManifest();
        await chooseDialogButton(portFile, "Submit the reviewed outputs?", "Approve");
        await review;
        assertEvidence("queued", "provider-qa-id");

        bindings.forEach(binding => binding.dispose());
        delivery = new VsCodeDeliveryViews(projects, sdk.requests, views, storage);
        bindings = delivery.bind();
        const reopening = vscode.commands.executeCommand("sarga.deliveryStatus", root);
        await chooseQuickPickItem(portFile, "Retained Sarga delivery", "Course private channel · queued");
        await reopening;
        assertEvidence("published", "provider-qa-id", patch.uri);

        const preview = vscode.commands.executeCommand("sarga.reviewDelivery", root);
        await fillInputBox(portFile, "Distribution channel", readOnly.label);
        await vscode.commands.executeCommand("workbench.action.acceptSelectedQuickOpenItem");
        await chooseQuickPickItem(portFile, "Exact delivery outputs", "CoursePatch.zip", true);
        await vscode.commands.executeCommand("workbench.action.acceptSelectedQuickOpenItem");
        await preview;
        assertEvidence("Only a local package review is available.", readOnly.label);

        const cancel = vscode.commands.executeCommand("sarga.reviewDelivery", root);
        await dismissQuickInput(portFile, "Distribution channel");
        await cancel;

        const cancelAction = vscode.commands.executeCommand("sarga.reviewDelivery", root);
        await chooseQuickPickItem(portFile, "Distribution channel", channel.label);
        await dismissQuickInput(portFile, "Delivery action");
        await cancelAction;
        const cancelPackage = vscode.commands.executeCommand("sarga.reviewDelivery", root);
        await chooseQuickPickItem(portFile, "Distribution channel", channel.label);
        await chooseQuickPickItem(portFile, "Delivery action", "patch");
        await dismissQuickInput(portFile, "Exact delivery outputs");
        await cancelPackage;
        const cancelApproval = vscode.commands.executeCommand("sarga.reviewDelivery", root);
        await chooseQuickPickItem(portFile, "Distribution channel", channel.label);
        await chooseQuickPickItem(portFile, "Delivery action", "patch");
        await chooseQuickPickItem(portFile, "Exact delivery outputs", "CoursePatch.zip", true);
        await vscode.commands.executeCommand("workbench.action.acceptSelectedQuickOpenItem");
        await chooseDialogButton(portFile, "Submit the reviewed outputs?", "Cancel");
        await cancelApproval;

        const cancelStatus = vscode.commands.executeCommand("sarga.deliveryStatus", root);
        await dismissQuickInput(portFile, "Retained Sarga delivery");
        await cancelStatus;
        activeTarget = { ...target, target: "another-package" };
        await assert.rejects(Promise.resolve(vscode.commands.executeCommand("sarga.deliveryStatus", root)),
            /no retained delivery receipts/u);
        activeTarget = undefined;
        await vscode.commands.executeCommand("sarga.reviewDelivery", root);
        await vscode.commands.executeCommand("sarga.deliveryStatus", root);
        const exactPackage = delivery.reviewSelection(plan.request);
        await assertManifest();
        assertEvidence("Digest course-patch-digest");
        await chooseDialogButton(portFile, "Submit the reviewed outputs?", "Cancel");
        await exactPackage;
        sdk.verify();
    } finally {
        bindings.forEach(binding => binding.dispose());
        views.dispose();
    }
}

async function assertManifest(): Promise<void> {
    for (let attempt = 0; attempt < 100; attempt++) {
        const document = vscode.window.activeTextEditor?.document;
        if (document?.uri.scheme === "sarga-evidence" && document.uri.path === "/Sarga delivery review") {
            assertEvidence("patch-manifest", "Base receipt · base-manifest · base-digest",
                "Chunk course-props · 512 bytes", "Dependencies · course-terrain");
            return;
        }
        await delay(50);
    }
    assert.fail("The editor did not show the reviewed delivery manifest.");
}

function assertEvidence(...parts: string[]): void {
    const document = vscode.window.activeTextEditor?.document;
    assert.equal(document?.uri.scheme, "sarga-evidence");
    for (const part of parts) assert.ok(document?.getText().includes(part), `Missing visible evidence: ${part}`);
}
