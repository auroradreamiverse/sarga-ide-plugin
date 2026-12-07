import { strict as assert } from "node:assert";
import { spawn } from "node:child_process";
import { mkdir, readFile, stat } from "node:fs/promises";
import { join } from "node:path";
import { pathToFileURL } from "node:url";
import { createMessageConnection, StreamMessageReader, StreamMessageWriter } from "vscode-jsonrpc/node";
import type { WorkflowReply } from "../src/SargaProtocol";

/** Checks a CLI-installed candidate through its packaged runtime and language server. */
export async function verifyCandidateHost(extension: string, profile: string, workspace: string): Promise<void> {
    const sdk = process.env.SARGA_SDK_EXECUTABLE;
    assert.ok(sdk && process.env.SARGA_HOME, "Expected the pinned Sarga SDK for the installed VSIX");
    const { PresentationProvisioning } =
        require(join(extension, "out/src/PresentationProvisioning")) as typeof import("../src/PresentationProvisioning");
    await mkdir(join(workspace, "src/main/storyboards"), { recursive: true });
    const store = join(profile, "Presentation");
    const provisioning = new PresentationProvisioning(join(extension, "presentation"), store);
    const pin = await provisioning.ensure(workspace);
    assert.ok(pin, "The installed VSIX must provision its signed Presentation bundle");
    const receipt = join(store, "releases", pin.version, pin.manifestSha256, "presentation-install.json");
    const original = await stat(receipt);
    assert.deepEqual(await provisioning.ensure(workspace), pin);
    assert.equal((await stat(receipt)).ino, original.ino);
    const installedManifest = JSON.parse(await readFile(join(extension, "package.json"), "utf8")) as { version: string };
    assert.equal(installedManifest.version, process.env.SARGA_EDITOR_PACKAGE_VERSION);

    const child = spawn(join(extension, "presentation-java/bin/java"), [
        "-Djava.awt.headless=true", "-cp", join(extension, "servers/language-server/lib/*"),
        "aurora.dreamiverse.sarga.ide.adapter.languageserver.LanguageServerMain",
    ], { stdio: ["pipe", "pipe", "inherit"], env: { ...process.env, SARGA_PRESENTATION_HOME: store } });
    const connection = createMessageConnection(new StreamMessageReader(child.stdout), new StreamMessageWriter(child.stdin));
    connection.listen();
    const timeout = setTimeout(() => child.kill(), 90_000);
    const read = async <T>(method: string, input: unknown): Promise<T> => {
        const response = await connection.sendRequest<WorkflowReply<T>>(method, input);
        assert.ok(response.value, JSON.stringify(response.diagnostics));
        return response.value;
    };
    try {
        await connection.sendRequest("initialize", { capabilities: {} });
        await connection.sendNotification("initialized", {});
        const root = pathToFileURL(workspace).href;
        const project = await read<{ workspace: unknown }>("sarga/project/open", { root });
        const starters = await read<Array<{ toolchainId?: string }>>("sarga/project/starters", {
            workspace: project.workspace, parent: root, kind: "project", dialect: "KOTLIN", sdk,
        });
        assert.ok(starters.some(starter => starter.toolchainId), "The pinned SDK did not return a toolchain-backed starter");
        await connection.sendRequest("shutdown");
        await connection.sendNotification("exit");
        console.log("The CLI-installed VSIX provisioned Presentation and connected to the pinned Sarga SDK.");
    } finally {
        clearTimeout(timeout);
        connection.dispose();
        child.kill();
    }
}
