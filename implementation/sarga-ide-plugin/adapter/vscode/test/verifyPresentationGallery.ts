import { strict as assert } from "node:assert";
import { readFile } from "node:fs/promises";
import { Emitter } from "vscode-jsonrpc/node";
import type * as vscode from "vscode";
import { URI, Utils } from "vscode-uri";
import { commands, workspace } from "./local/EditorApi";
import type { PresentationBoardRef, PresentationPlaybackSnapshot, PresentationReceiptRef,
    PresentationWorkspaceSnapshot, StoryboardView } from "../src/CreativeProtocol";
import { ProjectTreeInventory } from "../src/ProjectTreeInventory";
import { ReadOnlyViews } from "../src/ReadOnlyViews";
import type { ActionGrant, ArtefactRef, ProjectChange, ProjectSnapshot, TargetRef, WorkspaceRef } from "../src/SargaProtocol";
import { VsCodeCreativeViews } from "../src/VsCodeCreativeViews";
import { VsCodeProjectActions } from "../src/VsCodeProjectActions";
import { VsCodeProjectTree } from "../src/VsCodeProjectTree";
import { VsCodePresentationGallery } from "../src/VsCodePresentationGallery";
import { VsCodePresentationView } from "../src/VsCodePresentationView";
import { VsCodeStoryboardWorkspace } from "../src/VsCodeStoryboardWorkspace";
import { acceptPrompt, fillInputBox, assertDialog, assertQuickPickActions, chooseDialogButton, chooseQuickPickItem,
    dismissQuickInput, until } from "./local/EditorPrompts";
import { assertWebview, webviewTabs } from "./local/EditorWebviews";

const origin = "http://127.0.0.1:49162";
const cover = `${origin}/media/arrival-cover`;
const player = `${origin}/playback/arrival-8?revision=arrival%3A8&sig=exact`;

type Response = (method: string, input: unknown) => unknown;

function setup(root: vscode.Uri, read: Response, run: Response = (method) => assert.fail(method)) {
    const workspace: WorkspaceRef = { id: "lotus-presentation", root: root.toString(), revision: 3 };
    const exact: PresentationBoardRef = {
        session: { workspace, presentationRevision: "locked-plugin-1.0", manifestDigest: "a".repeat(64), hostGeneration: "host-9" },
        boardId: "arrival", catalogueRevision: "gallery-3", boardRevision: "arrival-8", sourceDigest: "b".repeat(64),
    };
    const board: StoryboardView = {
        title: "Arrival & <First Light>", revision: "arrival-8", presentationBoard: exact,
        board: { uri: Utils.joinPath(root, "storyboards", "Arrival.storyboard.json").toString(), format: "json", identity: exact.sourceDigest! },
        thumbnail: { uri: cover, format: "png", identity: "arrival-cover" },
        shots: [{ id: "street", title: "Market street", annotations: [], cues: [], media: [{ uri: cover, identity: "street-panel", format: "png" }] }],
        groups: [], diagnostics: [], outputs: [],
        presentationTiming: { board: exact, timingRevision: "timing-8" },
    };
    const calls: string[] = [];
    const views = new ReadOnlyViews();
    const requests = {
        async read<T>(method: string, input?: unknown) {
            calls.push(method);
            return read(method, input) as T;
        },
        async run<T>(method: string, input?: unknown) {
            calls.push(method);
            return run(method, input) as T;
        },
    };
    const gallery = new VsCodePresentationGallery(requests, views);
    const selectTarget = async () => { throw new Error("Presentation asked for an SDK target."); };
    const openNative = async () => assert.fail("Presentation unexpectedly opened an SDK artefact.");
    return { workspace, exact, board, gallery, views, requests, calls, selectTarget, openNative };
}

export async function verifyPresentationBrowse(root: vscode.Uri, port: string): Promise<void> {
    let second: StoryboardView;
    const fixture = setup(root, (method, input) => {
        switch (method) {
            case "sarga/project/openPresentation":
                assert.deepEqual(input, { root: root.toString() });
                return { workspace: fixture.workspace, problems: [] } satisfies PresentationWorkspaceSnapshot;
            case "sarga/storyboards/project": {
                const cursor = (input as { cursor?: string }).cursor;
                assert.deepEqual(input, { workspace: fixture.workspace, cursor });
                if (!cursor) return { revision: "gallery-3", items: [fixture.board], next: "next-board" };
                assert.equal(cursor, "next-board");
                return { revision: "gallery-3", items: [second] };
            }
            case "sarga/storyboards/board":
                assert.deepEqual(input, fixture.exact);
                return fixture.board;
            case "sarga/storyboards/presentation":
                assert.deepEqual(input, { board: fixture.exact, entryId: "street", playback: false });
                return { board: fixture.exact, viewUri: cover };
            default: assert.fail(method);
        }
    });
    second = { ...fixture.board, title: "Departure", thumbnail: undefined,
        board: { ...fixture.board.board, uri: Utils.joinPath(root, "storyboards", "Departure.storyboard.json").toString() },
        presentationBoard: { ...fixture.exact, boardId: "departure" },
    };
    try {
        assert.deepEqual((await fixture.gallery.workspace(root.toString()))?.workspace, fixture.workspace);
        const browse = fixture.gallery.browse(fixture.workspace, false, undefined, fixture.openNative, fixture.selectTarget);
        await browse;
        await assertWebview(port, "Storyboard Player", 'document.querySelector("[role=status]").textContent === "2 boards"');
        await fixture.gallery.browse(fixture.workspace, false, undefined, fixture.openNative, fixture.selectTarget);
        assert.equal(webviewTabs().filter(panel => panel.label === "Storyboard Player").length, 1);
        assert.ok(!fixture.calls.includes("sarga/storyboards/board"));

        const open = fixture.gallery.browse(fixture.workspace, false, fixture.board.board.uri, fixture.openNative, fixture.selectTarget);
        await assertQuickPickActions(port, fixture.board.title, ["Open cover", "Play storyboard", "Export animatic", "Open panel image"]);
        await chooseQuickPickItem(port, fixture.board.title, "Open panel image");
        await open;
        await assertWebview(port, fixture.board.title,
            `document.querySelector("img").src === "${cover}" && !document.querySelector("iframe")`);

        const noMatch = "https://example.test/Arrival.storyboard.json";
        await fixture.gallery.browse(fixture.workspace, false, noMatch, fixture.openNative, fixture.selectTarget);
        await assertWebview(port, "Sarga storyboards", `document.querySelector("main").textContent.includes("No storyboards match")`);
    } finally { fixture.views.dispose(); }
}

export async function verifyPresentationRejections(root: vscode.Uri): Promise<void> {
    let read: Response;
    const fixture = setup(root, (method, input) => read(method, input));
    const { board, exact, gallery, workspace, openNative, selectTarget, views } = fixture;
    const browse = () => gallery.catalogue(workspace);
    try {
        read = () => { throw new Error("PRESENTATION_PROJECT_UNAVAILABLE: use SDK workspace routes"); };
        assert.equal(await gallery.workspace(root.toString()), undefined);
        read = () => { throw new Error("PRESENTATION_PIN_NOT_INSTALLED: install exact package"); };
        await assert.rejects(gallery.workspace(root.toString()), /PIN_NOT_INSTALLED/u);
        for (const page of [
            { ...board, presentationBoard: undefined },
            { ...board, presentationBoard: { ...exact, session: { ...exact.session, workspace: { ...workspace, id: "tenali" } } } },
            { ...board, presentationBoard: { ...exact, session: { ...exact.session, workspace: { ...workspace, root: "file:///Tenali" } } } },
            { ...board, presentationBoard: { ...exact, session: { ...exact.session, workspace: { ...workspace, revision: 2 } } } },
        ]) {
            read = () => ({ revision: "gallery-3", items: [page] });
            await assert.rejects(browse(), /inconsistent board identity/u);
        }
        read = () => ({ revision: "gallery-3", items: [board, board] });
        await assert.rejects(browse(), /inconsistent board identity/u);
        for (const repeat of [{ revision: "gallery-4" }, { revision: "gallery-3", next: "page-2" }]) {
            read = (_method, input) => (input as { cursor?: string }).cursor
                ? { ...repeat, items: [] } : { revision: "gallery-3", items: [], next: "page-2" };
            await assert.rejects(browse(), /catalogue changed/u);
        }

        for (const replacement of [
            undefined,
            { ...exact, boardId: "departure" },
            { ...exact, session: { ...exact.session, hostGeneration: "retired-host" } },
        ]) {
            read = () => ({ ...board, presentationBoard: replacement });
            await assert.rejects(gallery.open(exact, false, openNative, selectTarget), /different storyboard/u);
        }
        read = () => ({ ...board, presentationTiming: undefined });
        await assert.rejects(gallery.open(exact, true, openNative, selectTarget), /no timed animatic/u);
        read = () => ({ ...board, thumbnail: undefined, presentationTiming: undefined, shots: [] });
        await gallery.open(exact, false, openNative, selectTarget);
        assert.equal(webviewTabs().length, 0);
    } finally { views.dispose(); }
}

export async function verifyPresentationPlayback(root: vscode.Uri, port: string): Promise<void> {
    let playback: PresentationPlaybackSnapshot;
    let closes: (string | undefined)[] = [];
    let conflict: "retry" | "persistent" | "expired" = "retry";
    const fixture = setup(root, (method, input) => {
        if (method === "sarga/storyboards/board") return fixture.board;
        if (method === "sarga/storyboards/presentation") {
            assert.deepEqual(input, { board: fixture.exact, entryId: "street", playback: true });
            return { viewUri: player, board: fixture.exact, playback };
        }
        assert.equal(method, "sarga/storyboards/playback");
        const query = input as { ref: typeof playback.ref; kind: string; expectedStateRevision?: string };
        assert.deepEqual(query.ref, playback.ref);
        if (query.kind === "snapshot") return { ...playback, stateRevision: `state-${closes.length + 2}` };
        assert.equal(query.kind, "close");
        closes.push(query.expectedStateRevision);
        if (conflict === "expired") throw new Error("PLAYBACK_LEASE_EXPIRED");
        if (conflict === "persistent" || closes.length === 1) throw new Error("PLAYBACK_STATE_STALE");
        return { ...playback, state: "closed" };
    });
    const { workspace, exact, board, gallery, views, requests, selectTarget, openNative } = fixture;
    playback = { ref: { board: exact, playbackId: "arrival-street", timelineDigest: "exact-timeline" },
        tick: 768, state: "playing", stateRevision: "state-1" };
    try {
        const open = gallery.open(exact, false, openNative, selectTarget);
        await chooseQuickPickItem(port, board.title, "Play from this entry");
        await open;
        await assertWebview(port, board.title,
            `document.querySelector("iframe").src === ${JSON.stringify(player)} &&
            document.querySelector("a[target='_blank']").href === ${JSON.stringify(player)} &&
            document.querySelector("iframe").getAttribute("sandbox") === "allow-scripts allow-same-origin" &&
            document.querySelector('meta[http-equiv="Content-Security-Policy"]').content.includes("frame-src ${origin};")`);
        webviewTabs().at(-1)?.dispose();
        await until(() => closes.length === 2 ? closes : undefined, "playback close after a stale revision");
        assert.deepEqual(closes, ["state-2", "state-3"]);

        const host = new VsCodePresentationView(requests, views);
        for (const [failure, expectedCloses] of [["persistent", 2], ["expired", 1]] as const) {
            conflict = failure;
            closes = [];
            await host.open(board.title, workspace, { board: exact, playback, viewUri: player });
            webviewTabs().at(-1)?.dispose();
            await until(() => closes.length === expectedCloses ? closes : undefined, `close after ${failure}`);
            await new Promise<void>(resolve => setImmediate(resolve));
            assert.equal(closes.length, expectedCloses);
        }

        for (const mismatch of [{ id: "separate-workspace" }, { root: "file:///Other" }, { revision: 2 }]) {
            await assert.rejects(host.open(board.title, { ...workspace, ...mismatch }, { board: exact, playback, viewUri: player }),
                /another workspace revision/u);
        }
        await assert.rejects(host.open(board.title, workspace, { board: exact, playback, viewUri: "https://media.example/arrival" }),
            /scoped loopback/u);
        assert.equal(webviewTabs().length, 0);
    } finally { views.dispose(); }
}

export async function verifyPresentationExport(root: vscode.Uri, port: string): Promise<void> {
    let output: PresentationReceiptRef;
    let format = "mp4";
    let selection: unknown;
    const range = { start: 768, endExclusive: 1536 };
    const fixture = setup(root, (method, input) => {
        switch (method) {
            case "sarga/storyboards/board": return fixture.board;
            case "sarga/storyboards/timeline":
                assert.deepEqual(input, { selection: fixture.board.presentationTiming });
                return { range, timelineDigest: "reviewed-timeline" };
            case "sarga/storyboards/exportPlan":
                selection = input;
                assert.deepEqual(input, {
                    timing: fixture.board.presentationTiming,
                    selectedRange: range, timelineDigest: "reviewed-timeline",
                    destination: `build/presentation/animatics/arrival.${format}`,
                    encoding: { container: format, videoCodec: format === "mp4" ? "av1" : "vp9", audioCodec: format === "mp4" ? "aac" : "opus",
                        width: 1920, height: 1080, rateNumerator: 24, rateDenominator: 1, audioSampleRate: 48_000 },
                });
                return { planId: "arrival-export", planRevision: "approved-plan", inputDigest: "reviewed-timeline",
                    destination: `build/presentation/animatics/arrival.${format}`, selection,
                    ...(format === "mp4" ? { previousOutputDigest: "prior-output" } : {}) };
            case "sarga/storyboards/receipt":
                assert.deepEqual(input, { ref: output, workspace: fixture.workspace, target: undefined });
                return { view: { receipt: output, availability: "current", viewUri: `${origin}/exports/arrival.${format}` } };
            default: assert.fail(method);
        }
    }, (method, input) => {
        assert.equal(method, "sarga/storyboards/export");
        const { plan, grant } = input as { plan: { planId: string; planRevision: string; selection: unknown }; grant: ActionGrant };
        assert.deepEqual(plan.selection, selection);
        assert.equal(plan.planId, "arrival-export");
        assert.equal(plan.planRevision, "approved-plan");
        assert.equal(grant.action, "export-animatic");
        assert.equal(grant.selectionFingerprint, plan.planRevision);
        assert.deepEqual(grant.workspace, fixture.workspace);
        return output;
    });
    const { exact, board, calls, gallery, openNative, selectTarget, views, workspace } = fixture;
    output = { ownerKind: "PRESENTATION", receiptId: "arrival-export-1", digest: "c".repeat(64), workspace: workspace.id };
    const open = (run = true) => gallery.open(exact, run, openNative, selectTarget);
    try {
        const formatCancelled = open(false);
        await chooseQuickPickItem(port, board.title, "Export animatic");
        await dismissQuickInput(port, "Animatic format");
        await formatCancelled;
        assert.ok(!calls.includes("sarga/storyboards/exportPlan"));

        const destinationCancelled = open();
        await chooseQuickPickItem(port, "Animatic format", "MP4 · AV1 / AAC");
        await dismissQuickInput(port, "Animatic destination");
        await destinationCancelled;
        assert.ok(!calls.includes("sarga/storyboards/exportPlan"));

        const declined = open();
        await chooseQuickPickItem(port, "Animatic format", "MP4 · AV1 / AAC");
        await completeDestination(port, "mp4");
        await assertDialog(port, "Export this animatic?", "Replace output prior-output");
        await chooseDialogButton(port, "Export this animatic?", "Cancel");
        await declined;
        assert.ok(!calls.includes("sarga/storyboards/export"));

        format = "webm";
        const approved = open();
        await chooseQuickPickItem(port, "Animatic format", "WebM · VP9 / Opus");
        await completeDestination(port);
        await assertDialog(port, "Export this animatic?", "Ticks 768–1536");
        await chooseDialogButton(port, "Export this animatic?", "Approve");
        await approved;
        await assertWebview(port, "Sarga animatic", `document.querySelector("video[controls]").src === "${origin}/exports/arrival.webm"`);

        output = { ...output, ownerKind: "SDK" };
        const wrongOwner = open();
        const rejected = assert.rejects(wrongOwner, /different issuer/u);
        await chooseQuickPickItem(port, "Animatic format", "WebM · VP9 / Opus");
        await completeDestination(port);
        await chooseDialogButton(port, "Export this animatic?", "Approve");
        await rejected;
        assert.equal(calls.filter(method => method === "sarga/storyboards/receipt").length, 1);
    } finally { views.dispose(); }
}

async function completeDestination(port: string, format = "webm"): Promise<void> {
    await fillInputBox(port, "Animatic destination", `build/presentation/animatics/arrival.${format}`);
    await acceptPrompt();
}

export async function verifyPresentationReceipts(root: vscode.Uri, port: string): Promise<void> {
    let receipt: PresentationReceiptRef;
    let availability: "current" | "missing" | "stale" | undefined = "current";
    let target: TargetRef | undefined;
    let selectionCount = 0;
    const opened: ArtefactRef[] = [];
    const fixture = setup(root, (method, input) => {
        if (method === "sarga/storyboards/board") return { ...fixture.board,
            presentationPreviews: [{ receipt, board: fixture.exact, entryId: receipt.ownerKind === "SDK" ? "street" : undefined }],
        };
        assert.equal(method, "sarga/storyboards/receipt");
        assert.deepEqual(input, { workspace: fixture.workspace, ref: receipt, target });
        if (target) return { artefact };
        if (availability) return { view: { receipt, availability,
            ...(availability === "current" ? { viewUri: `${origin}/exports/arrival.mp4` } : {}),
        } };
        return {};
    });
    const { board, exact, workspace, gallery, calls, views } = fixture;
    const artefact: ArtefactRef = { uri: Utils.joinPath(root, "build", "street.png").toString(), format: "png", identity: "exact-sdk-frame" };
    receipt = { ownerKind: "SDK", receiptId: "street-frame-8", digest: "d".repeat(64), workspace: workspace.id };
    const open = () => gallery.open(exact, false, async artefact => { opened.push(artefact); }, async () => {
        selectionCount++;
        return target;
    });
    try {
        const cancelled = open();
        await chooseQuickPickItem(port, board.title, "Open saved output · street");
        await cancelled;
        assert.deepEqual(calls, ["sarga/storyboards/board"]);

        target = { workspace, module: ":scene", target: ":arrival", sdk: "installed", graphFingerprint: "scene-12", dialect: "KOTLIN" };
        const native = open();
        await chooseQuickPickItem(port, board.title, "Sarga SDK receipt");
        await native;
        assert.deepEqual(opened, [artefact]);

        target = undefined;
        receipt = { ...receipt, ownerKind: "PRESENTATION", receiptId: "arrival-animatic" };
        const present = open();
        await chooseQuickPickItem(port, board.title, "Presentation receipt");
        await present;
        await assertWebview(port, "Sarga animatic", `document.querySelector("video").src === "${origin}/exports/arrival.mp4"`);
        assert.equal(selectionCount, 2);

        for (const state of ["stale", "missing", undefined] as const) {
            availability = state;
            const pending = open();
            const failure = assert.rejects(pending, new RegExp(`export is ${state ?? "unavailable"}`, "u"));
            await chooseQuickPickItem(port, board.title, "Open saved output");
            await failure;
        }
    } finally { views.dispose(); }
}

export async function verifyPresentationWorkbench(root: vscode.Uri, port: string, sdk: ProjectSnapshot): Promise<void> {
    let owner: ProjectChange;
    let mode: "timed" | "stills" | "revision changed" = "timed";
    let sdkTarget: TargetRef | undefined;
    const native: ArtefactRef = { identity: "street-frame", format: "png", uri: Utils.joinPath(root, "street.png").toString() };
    const fixture = setup(root, (method, input) => {
        switch (method) {
            case "sarga/project/openPresentation": return presentation;
            case "sarga/storyboards/presentation":
                assert.deepEqual(input, { board: fixture.exact, entryId: undefined, playback: true });
                return { viewUri: player, board: fixture.exact };
            case "sarga/storyboards/project":
                if ((input as { cursor?: string }).cursor === "second") {
                    return { revision: "gallery-3", items: [] };
                }
                assert.deepEqual(input, { workspace: fixture.workspace, cursor: undefined });
                return { revision: "gallery-3", items: [fixture.board], next: "second" };
            case "sarga/storyboards/board":
                assert.deepEqual(input, fixture.exact);
                if (mode === "stills") {
                    return { ...fixture.board, presentationTiming: undefined,
                        shots: [...fixture.board.shots, { ...fixture.board.shots[0], id: "roof", title: "Rooftop" }] };
                }
                if (mode === "revision changed") {
                    return { ...fixture.board, presentationBoard: { ...fixture.exact, boardRevision: "arrival-9" } };
                }
                return { ...fixture.board, presentationPreviews: [{
                    receipt: { ownerKind: "SDK", workspace: fixture.workspace.id, receiptId: "street-8", digest: "e".repeat(64) },
                    board: fixture.exact,
                }] };
            case "sarga/storyboards/receipt":
                assert.deepEqual(input, { workspace: fixture.workspace, target: sdkTarget,
                    ref: { ownerKind: "SDK", workspace: fixture.workspace.id, receiptId: "street-8", digest: "e".repeat(64) } });
                return { artefact: native };
            case "sarga/artefacts/open":
                assert.deepEqual(input, native);
                return { ref: native, metadata: { frame: "8" }, diagnostics: [] };
            default: assert.fail(method);
        }
    });
    const manifest = JSON.parse(await readFile("package.json", "utf8")) as { activationEvents: string[] };
    assert.ok(manifest.activationEvents.includes("workspaceContains:**/gradle/presentation.lock.json"));
    assert.ok(manifest.activationEvents.includes("workspaceContains:**/src/main/storyboards/library.yaml"));
    const presentation: PresentationWorkspaceSnapshot = { workspace: fixture.workspace, problems: [] };
    owner = { root: fixture.workspace.root, presentation, needsImport: false, diagnostics: [] };
    const changes = new Emitter<ProjectChange>();
    const source = { projectFor: async () => owner, onProjectChanged: changes.event };
    const requests = { ...fixture.requests, command: commands.registerCommand };
    const inventory = new ProjectTreeInventory(requests);
    const projects = new VsCodeProjectActions(source, requests);
    const views = new VsCodeCreativeViews(projects, requests, fixture.views);
    const tree = new VsCodeProjectTree(source, inventory, {
        storyboards: (workspace, token, showPage) => views.workspaceStoryboards(workspace, token, showPage),
        openBoard: ref => views.openProjectBoard(ref),
    });
    const handlers = new Map(views.contextualHandlers(async () => assert.fail("unexpected native view")));
    const bindings = views.bind();
    tree.bind();
    try {
        changes.fire(owner);
        const [studio] = await tree.getChildren();
        assert.equal(studio.description, "Presentation");
        const [gallery] = await tree.getChildren(studio);
        assert.equal(gallery.label, "Storyboards");
        assert.deepEqual(await projects.workspaceFor(root), presentation.workspace);
        const pages: string[][] = [];
        const [kind] = await tree.getChildren(gallery, rows => pages.push(rows.map(row => String(row.label))));
        assert.deepEqual(pages, [[String(kind.label), "Loading storyboards…"]]);
        const [board] = await tree.getChildren(kind);
        assert.ok(board.command);
        await commands.executeCommand(board.command.command, ...board.command.arguments ?? []);
        await assertWebview(port, "Storyboard Player", `document.querySelector("iframe")?.src === ${JSON.stringify(player + "&layout=standalone&surface=immersive")}`);

        mode = "stills";
        await commands.executeCommand(board.command.command, ...board.command.arguments ?? []);
        await assertWebview(port, "Storyboard Player", `(() => {
            if (document.querySelector("output")?.textContent !== "1 / 2") return false;
            document.dispatchEvent(new KeyboardEvent("keydown", { key: "ArrowRight", bubbles: true }));
            return true;
        })()`);
        await assertWebview(port, "Storyboard Player",
            'document.querySelector("output")?.textContent === "2 / 2" && document.querySelector("img")?.alt === "Rooftop"');
        assert.equal(webviewTabs().filter(panel => panel.label === "Storyboard Player").length, 1);
        mode = "revision changed";
        await commands.executeCommand(board.command.command, ...board.command.arguments ?? []);
        await assertWebview(port, "Storyboard Player",
            'document.querySelector("[role=alert]")?.textContent.includes("different storyboard selection")');
        mode = "timed";

        sdkTarget = sdk.targets[0].ref;
        owner = { ...owner, presentation: undefined, project: { ...sdk, active: sdkTarget, presentation } };
        changes.fire(owner);
        assert.deepEqual(await projects.workspaceFor(root), presentation.workspace);
        const [hybrid] = await tree.getChildren();
        const hybridItems = await tree.getChildren(hybrid);
        assert.equal(hybridItems.filter(item => item.label === "Storyboards").length, 1);
        assert.equal(hybridItems.some(item => item.label === "View Storyboards"), false);
        changes.fire({ ...owner, project: { ...sdk, active: sdkTarget, presentation: undefined } });
        const [emptyProject] = await tree.getChildren();
        const emptyGallery = (await tree.getChildren(emptyProject)).find(item => item.label === "Storyboards");
        assert.ok(emptyGallery);
        assert.deepEqual((await tree.getChildren(emptyGallery)).map(item => item.label), ["No storyboards in this project."]);
        changes.fire(owner);

        const openSource = commands.executeCommand("sarga.openStoryboardSource", URI.parse(fixture.board.board.uri));
        await chooseQuickPickItem(port, fixture.board.title, "Sarga SDK receipt");
        await openSource;
        assert.ok(workspace.textDocuments.some(document => document.getText().includes("frame: 8")));

        const openBoard = handlers.get("storyboard.open-board")!;
        const missing = { selection: { subject: { resource: root.toString() } }, scope: { workspace: fixture.workspace },
            action: { id: "storyboard.open-board", label: "Open This Storyboard", candidates: [] } };
        assert.throws(() => openBoard(missing), /Select the exact Presentation board/u);
        const byBoard = openBoard({ ...missing, candidate: { label: fixture.board.title, requiresGradlePreparation: false,
            workflow: { presentationBoard: fixture.exact, artefacts: [], logUris: [] } } });
        await dismissQuickInput(port, fixture.board.title);
        await byBoard;
    } finally {
        bindings.forEach(binding => binding.dispose());
        tree.dispose();
        changes.dispose();
        fixture.views.dispose();
    }
}

export async function verifyStoryboardComparison(port: string): Promise<void> {
    const views = new ReadOnlyViews();
    const displayed: boolean[] = [];
    const player = new VsCodeStoryboardWorkspace(views, () => {}, async on => { displayed.push(on); }, error => assert.fail(String(error)));
    const expect = (query: string) => assertWebview(port, "Storyboard Player", query);
    const click = (id: string) => expect(`(() => { document.querySelector("${id}").click(); return true; })()`);
    const key = (name: string) => expect(`(() => {
        document.dispatchEvent(new KeyboardEvent("keydown", { key: "${name}", bubbles: true }));
        return true;
    })()`);
    const first = '<figure><img alt="Left board" src="' + cover + '"></figure><nav>' +
        '<button data-image-zoom="fit">Fit</button><span class="storyboard-scale">Fit</span><output>1 / 2</output></nav>';
    let panel = 1;
    const second = (count: number) => '<figure><img alt="Right board" src="' + cover + '"></figure><nav>' +
        '<button data-image-zoom="fit">Fit</button><span class="storyboard-scale">Fit</span><output>' +
        count + ' / 3</output></nav>';
    try {
        player.replace(player.begin(), { html: first });
        await expect('document.querySelector("output")?.textContent === "1 / 2"');
        await click("#storyboard-split");
        player.replace(player.begin(), { html: second(panel), navigate: direction => {
            panel += direction === "next" ? 1 : -1;
            return second(panel);
        } });
        await expect('document.querySelectorAll("output").length === 2');
        await click("#storyboard-full-screen");
        await expect(`document.querySelector("#storyboard-player").classList.contains("full-screen")
            && document.querySelector("#storyboard-split").hidden
            && document.querySelector('[data-pane="0"]').hidden
            && !document.querySelector('[data-pane="1"]').hidden`);
        await key("ArrowRight");
        await expect(`document.querySelector('[data-pane="1"] output').textContent === "2 / 3"`);
        await expect(`(() => {
            const image = document.querySelector('[data-pane="1"] img');
            image.dispatchEvent(new WheelEvent("wheel", {bubbles:true, cancelable:true, ctrlKey:true, deltaY:-120}));
            return image.style.transform.includes("scale(1.34");
        })()`);
        await key("Escape");
        await expect(`Array.from(document.querySelectorAll("[data-pane]")).every(pane => !pane.hidden)
            && document.querySelector('[data-pane="0"] output').textContent === "1 / 2"
            && document.querySelector('[data-pane="1"] output').textContent === "2 / 3"`);
        assert.deepEqual(displayed, [true, false]);
    } finally { views.dispose(); }
}
