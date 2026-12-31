import { strict as assert } from "node:assert";
import { setTimeout as delay } from "node:timers/promises";
import * as vscode from "vscode";
import type { DeliveryChannel, DeliveryPlan, DeliveryReceipt } from "../src/CreativeProtocol";
import { ReadOnlyViews } from "../src/ReadOnlyViews";
import type { ArtefactRef, TargetRef } from "../src/SargaProtocol";
import { VsCodeDeliveryViews } from "../src/VsCodeDeliveryViews";
import { sdkReviews } from "./SdkReviewFixture";
import { chooseDialogButton } from "./WorkbenchSelection";
import { assertWebview } from "./local/EditorWebviews";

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
    const readOnly: DeliveryChannel = { ...channel, id: "local-package-review", label: "Local package review", kind: "local-review",
        destination: undefined, formats: [], actions: [], variantId: undefined,
        capabilities: { ...channel.capabilities, available: [] } };
    const reviewOnly: DeliveryPlan = {
        request: { target, channelId: readOnly.id, outputs: [patch], actionId: undefined },
        channel: readOnly,
        fingerprint: "course-local-package-review",
        approvalFingerprint: "course-local-package-review",
        diagnostics: [{ severity: "warning", code: "LOCAL_REVIEW", message: "Only a local package review is available." }],
    };
    const prepare = { method: "sarga/delivery/prepare", input: plan.request, result: plan };
    const wrongPackage = { ...patch, identity: "other-package-digest" };
    const unrelated = { ...current, plan: { ...plan, request: { ...plan.request, outputs: [wrongPackage] } } };
    const sdk = sdkReviews(target, [
        prepare,
        { method: "sarga/delivery/submit", input: { selection: plan }, grantAction: "delivery.submit",
            grantFingerprint: plan.approvalFingerprint, result: submitted },
        { method: "sarga/delivery/status", input: { target, receipt: submitted }, result: current },
        { method: "sarga/delivery/status", input: { target, receipt: current }, result: unrelated },
        { method: "sarga/delivery/prepare", input: reviewOnly.request, result: reviewOnly },
        prepare,
    ]);
    const storage = context.workspaceState;
    const views = new ReadOnlyViews();
    let delivery = new VsCodeDeliveryViews(sdk.requests, views, storage);
    try {
        assert.equal(delivery.hasStatus(patch), false);
        await assert.rejects(delivery.statusForPackage(patch), /no retained delivery receipt/u);

        const review = delivery.reviewSelection(plan.request);
        await assertManifest();
        await chooseDialogButton(portFile, "Submit the reviewed outputs?", "Approve");
        await review;
        assertEvidence("queued", "provider-qa-id");

        delivery = new VsCodeDeliveryViews(sdk.requests, views, storage);
        assert.equal(delivery.hasStatus(patch), true);
        assert.equal(delivery.hasStatus(wrongPackage), false);
        assert.equal(delivery.hasStatus({ ...patch, target: { ...target,
            workspace: { ...target.workspace, id: "another-workspace-at-the-same-path" },
        } }), false);
        await assert.rejects(delivery.statusForPackage(wrongPackage), /no retained delivery receipt/u);
        await delivery.statusForPackage(patch);
        assertEvidence("published", "provider-qa-id", patch.uri);
        await assert.rejects(delivery.statusForPackage(patch), /different delivery receipt/u);

        await delivery.reviewSelection(reviewOnly.request);
        await assertWebview(portFile, "Sarga delivery review",
            'document.body.textContent.includes("Ready for manual handoff") && ' +
            'document.body.textContent.includes("Only a local package review is available.") && ' +
            'document.querySelector("button")?.textContent === "Reveal Package"');

        const cancelApproval = delivery.reviewSelection(plan.request);
        await assertManifest();
        assertEvidence("Digest course-patch-digest");
        await chooseDialogButton(portFile, "Submit the reviewed outputs?", "Cancel");
        await cancelApproval;
        sdk.verify();
    } finally {
        views.dispose();
    }
}

async function assertManifest(): Promise<void> {
    for (let attempt = 0; attempt < 100; attempt++) {
        const document = vscode.window.activeTextEditor?.document;
        if (document?.uri.scheme === "sarga-evidence" && document.uri.path === "/Sarga delivery review" &&
            document.getText().includes("patch-manifest")) {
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
