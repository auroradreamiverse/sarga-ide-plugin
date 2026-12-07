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
import { chooseQuickPickItem, dismissQuickInput } from "./local/EditorPrompts";
import { assertWebview } from "./local/EditorWebviews";
import { registerEditorHost } from "./local/registerEditorHost";

registerEditorHost();

interface InstalledProfile {
    readonly workspace: string;
    readonly extension: string;
    readonly store: string;
}

export async function verifyPresentationInstallation(profile: InstalledProfile, scenario: string): Promise<Record<string, unknown>> {
    assert.equal(process.env.SARGA_HOME, undefined);
    assert.equal(process.env.SARGA_SDK_EXECUTABLE, undefined);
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
    const timeout = setTimeout(() => java.kill(), 60_000);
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
        await rpc.sendRequest("initialize", { capabilities: {} });
        await rpc.sendNotification("initialized", {});
        const activated = new Promise<void>((resolve, reject) => {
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

        await Promise.race([
            assertWebview("headless", "Sarga storyboards", 'document.querySelectorAll("article").length === 2'),
            activated.then(() => assert.fail("The gallery closed before presenting both boards.")),
        ]);
        await dismissQuickInput("headless", "Open storyboard");
        await activated;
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
        assert.equal(boards.length, 2);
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
