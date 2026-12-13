import { strict as assert } from "node:assert";
import { spawn } from "node:child_process";
import { lstat, readFile } from "node:fs/promises";
import { join } from "node:path";
import { setTimeout as delay } from "node:timers/promises";
import type * as vscode from "vscode";
import { createMessageConnection, StreamMessageReader, StreamMessageWriter } from "vscode-jsonrpc/node";
import { URI } from "vscode-uri";
import type { PresentationViewRef, PresentationWorkspaceSnapshot, StoryboardView } from "../src/CreativeProtocol";
import type { Page, WorkflowReply } from "../src/SargaProtocol";
import { chooseQuickPickItem } from "./local/EditorPrompts";
import { assertWebview, webviewTabs } from "./local/EditorWebviews";
import { registerEditorHost } from "./local/registerEditorHost";

registerEditorHost();

interface InstalledProfile {
    readonly workspace: string;
    readonly extension: string;
    readonly store: string;
}

export async function verifyPresentationInstallation(profile: InstalledProfile, scenario: string): Promise<Record<string, unknown>> {
    const tenali = scenario === "tenali";
    if (!tenali) {
        assert.equal(process.env.SARGA_HOME, undefined);
        assert.equal(process.env.SARGA_SDK_EXECUTABLE, undefined);
    }
    assert.equal(process.env.JAVA_HOME, undefined);
    process.env.SARGA_PRESENTATION_HOME = profile.store;
    const editor = require("./local/EditorApi") as typeof import("./local/EditorApi");
    const modules = join(profile.extension, "out", "src");
    const { ReadOnlyViews } = require(join(modules, "ReadOnlyViews")) as typeof import("../src/ReadOnlyViews");
    const { VsCodePresentationActivation } =
        require(join(modules, "VsCodePresentationActivation")) as typeof import("../src/VsCodePresentationActivation");
    const { VsCodePresentationGallery } =
        require(join(modules, "VsCodePresentationGallery")) as typeof import("../src/VsCodePresentationGallery");
    const workspace = URI.file(profile.workspace);
    editor.resetEditor(workspace);
    const activation = new VsCodePresentationActivation({
        asAbsolutePath: (path: string) => join(profile.extension, path),
    } as vscode.ExtensionContext);
    const views = new ReadOnlyViews();
    const java = spawn(join(profile.extension, "presentation-java", "bin", "java"), [
        "-Djava.awt.headless=true", "-cp", join(profile.extension, "servers", "language-server", "lib", "*"),
        "aurora.dreamiverse.sarga.ide.adapter.languageserver.LanguageServerMain",
    ], { stdio: ["pipe", "pipe", "inherit"] });
    const rpc = createMessageConnection(new StreamMessageReader(java.stdout), new StreamMessageWriter(java.stdin));
    rpc.listen();
    const timeout = setTimeout(() => java.kill(), tenali ? 120_000 : 60_000);
    const read = async <T>(operation: string, input: unknown): Promise<T> => {
        const reply = await rpc.sendRequest<WorkflowReply<T>>(operation, input);
        if (!reply.value) throw new Error(JSON.stringify(reply.diagnostics));
        return reply.value;
    };
    const gallery = new VsCodePresentationGallery({ read, run: () => assert.fail("Unexpected write operation") }, views,
        root => activation.ensure(root));
    const native = async () => assert.fail("The authored gallery requested a native result.");
    const target = async () => assert.fail("The authored gallery requested an SDK target.");
    let bindings: vscode.Disposable[] = [];
    try {
        const initializeAt = performance.now();
        await rpc.sendRequest("initialize", { capabilities: {}, ...(tenali ? {
            workspaceFolders: [{ uri: workspace.toString(), name: "Tenali" }],
        } : {}) });
        const initializeMilliseconds = Math.round(performance.now() - initializeAt);
        if (tenali) assert.ok(initializeMilliseconds < 10_000, `LSP initialization took ${initializeMilliseconds} ms`);
        await rpc.sendNotification("initialized", {});
        const activated = tenali ? gallery.openWorkspace(workspace as unknown as vscode.Uri) : new Promise<void>((resolve, reject) => {
            bindings = activation.bind(async root => {
                const snapshot = await gallery.workspace(root.toString());
                assert.ok(snapshot);
                await gallery.browse(snapshot.workspace, false, undefined, native, target);
                resolve();
            }, reject);
        });
        if (scenario === "mismatch" || scenario === "tamper") {
            const code = scenario === "mismatch" ? "PRESENTATION_PIN_NOT_INSTALLED" : "PRESENTATION_BUNDLE_INVALID";
            let failure = "";
            await assert.rejects(activated, (error: Error) => {
                failure = error.message;
                return failure.startsWith(code) && (scenario !== "mismatch" || failure.includes("f".repeat(64)));
            });
            await assert.rejects(lstat(join(profile.store, "active.json")), { code: "ENOENT" });
            return { scenario, failure };
        }

        await activated;
        const expected = tenali ? 510 : 2;
        await assertWebview("headless", "Storyboard Player", `document.querySelector('[role="status"]').textContent === "${expected} boards"`);
        const manifest = JSON.parse(await readFile(join(profile.extension, "package.json"), "utf8"));
        const icon = manifest.contributes.viewsContainers.activitybar.find((item: { id: string }) => item.id === "sarga").icon;
        assert.equal(icon, "sarga-activity.svg");
        const graphic = await readFile(join(profile.extension, icon), "utf8");
        assert.match(graphic, /viewBox="0 0 24 24"/u);
        assert.doesNotMatch(graphic, /<rect\b/u);
        const active = JSON.parse(await readFile(join(profile.store, "active.json"), "utf8")) as {
            version: string; manifestSha256: string;
        };
        const release = join(profile.store, "releases", active.version, active.manifestSha256);
        const receipt = await lstat(join(release, "presentation-install.json"));
        const launcher = await lstat(join(release, "application", "bin", "sarga-presentation"));
        assert.ok(launcher.mode & 0o100);

        const opened = await read<PresentationWorkspaceSnapshot>("sarga/project/openPresentation", { root: workspace.toString() });
        const boards: StoryboardView[] = [];
        let cursor: string | undefined;
        do {
            const page: Page<StoryboardView> = await read("sarga/storyboards/project", { workspace: opened.workspace, cursor });
            boards.push(...page.items);
            cursor = page.next;
        } while (cursor);
        assert.equal(boards.length, expected);
        if (tenali) {
            assert.equal(webviewTabs().filter(panel => panel.label === "Storyboard Player").length, 1);
            const still = boards.find(item => item.title.includes("Box Recovery and Stone-Reveal Contacts"));
            const timed = boards.find(item => item.title.endsWith("— City Movement"));
            assert.ok(still?.presentationBoard && timed?.presentationBoard);
            await gallery.openPlayer(still.presentationBoard);
            const name = "Storyboard Player";
            const key = async (value: string) => assertWebview("headless", name,
                `(() => { document.dispatchEvent(new KeyboardEvent("keydown", {key: ${JSON.stringify(value)}, bubbles: true})); return true; })()`);
            const panel = async (value: string) => assertWebview("headless", name,
                `document.querySelectorAll("figure img").length === 1 && document.querySelector("output").textContent === "${value} / 2"`);
            let entered = false;
            let centered = false;
            let centeredChanges = 0;
            const fullScreen = editor.commands.registerCommand("workbench.action.toggleZenMode", () => { entered = centered = true; });
            const center = editor.commands.registerCommand("workbench.action.toggleCenteredLayout", () => {
                centered = !centered;
                centeredChanges++;
            });
            const exit = editor.commands.registerCommand("workbench.action.exitZenMode", () => { entered = centered = false; });
            try {
                await panel("1");
                await key("ArrowRight");
                await panel("2");
                await key("ArrowLeft");
                await panel("1");
                await assertWebview("headless", name, `(() => {
                    const image = document.querySelector("figure img");
                    image.dispatchEvent(new WheelEvent("wheel", {bubbles:true, cancelable:true, deltaY:-120}));
                    if (!image.style.transform.includes("scale(1)")) return false;
                    image.dispatchEvent(new WheelEvent("wheel", {bubbles:true, cancelable:true, ctrlKey:true, deltaY:-120}));
                    return image.style.transform.includes("scale(1.34");
                })()`);
                await assertWebview("headless", name, `(() => { document.querySelector("#storyboard-full-screen").click(); return true; })()`);
                await assertWebview("headless", name, `document.querySelector("#storyboard-player").classList.contains("full-screen")
                    && document.querySelector("#storyboard-full-screen").title === "Exit Full Screen"
                    && document.querySelector("#storyboard-full-screen").textContent.trim() === ""`);
                assert.ok(entered);
                assert.equal(centered, false);
                await key("ArrowRight");
                await panel("2");
                await key("Escape");
                await assertWebview("headless", name, '!document.querySelector("#storyboard-player").classList.contains("full-screen")');
                assert.equal(entered, false);
                assert.equal(centeredChanges, 2);
                await panel("2");
                await key("ArrowLeft");
                await panel("1");
            } finally {
                fullScreen.dispose();
                center.dispose();
                exit.dispose();
            }
            await assertWebview("headless", "Storyboard Player", '(() => { document.querySelector("#storyboard-split").click(); return true; })()');
            await gallery.openPlayer(timed.presentationBoard);
            await assertWebview("headless", "Storyboard Player", `document.querySelector('[data-pane="0"] output').textContent === "1 / 2" &&
                !!document.querySelector('[data-pane="1"] iframe')`);
            const players = webviewTabs().filter(panel => panel.label === "Storyboard Player");
            assert.equal(players.length, 1);
            const player = players[0];
            const lease = player?.evaluate('document.querySelector("iframe").src');
            assert.equal(typeof lease, "string");
            const response = await fetch(lease as string);
            assert.equal(response.status, 200);
            assert.match(await response.text(), /id="play"/u);
            return { scenario, active, initializeMilliseconds, boards: boards.length, timedBoard: timed.title, staticBoard: still.title };
        }
        const proof = [];
        for (const summary of boards) {
            const board = await read<StoryboardView>("sarga/storyboards/board", summary.presentationBoard);
            assert.ok(board.presentationBoard);
            const shots = board.shots.filter(shot => shot.media.length > 0);
            assert.ok(shots.length, board.title);
            const open = gallery.open(board.presentationBoard, false, native, target);
            await chooseQuickPickItem("headless", board.title, shots[0].title);
            await open;
            await assertWebview("headless", board.title, 'document.querySelector("img").src.startsWith("http://")');
            for (const shot of shots) {
                const lease: PresentationViewRef = await read("sarga/storyboards/presentation", {
                    board: board.presentationBoard, entryId: shot.id, playback: false,
                });
                const view: Response = await fetch(lease.viewUri, { signal: AbortSignal.timeout(10_000) });
                assert.equal(view.status, 200);
                assert.match(view.headers.get("content-type") ?? "", /^image\//u);
                assert.ok((await view.arrayBuffer()).byteLength > 0);
            }
            proof.push({ board: board.presentationBoard.boardId, stillPanels: shots.length });
        }
        return { scenario, active, receiptInode: receipt.ino, launcherInode: launcher.ino, boards: proof };
    } finally {
        for (const binding of bindings) binding.dispose();
        views.dispose();
        await Promise.race([rpc.sendRequest("shutdown").catch(() => undefined), delay(3000)]);
        await rpc.sendNotification("exit").catch(() => undefined);
        rpc.dispose();
        java.kill();
        clearTimeout(timeout);
    }
}
