import { strict as assert } from "node:assert";
import { execFile } from "node:child_process";
import { cp, mkdir, open, readFile, readdir, realpath, writeFile } from "node:fs/promises";
import { join, resolve } from "node:path";
import { promisify } from "node:util";
import { resolveCliArgsFromVSCodeExecutablePath } from "@vscode/test-electron";
import { verifyPresentationInstallation } from "./PresentationVsixAcceptanceTest";

const execute = promisify(execFile);

async function main(): Promise<void> {
    const [archive, executable, source, evidence] = process.argv.slice(2);
    if (![archive, executable, source, evidence].every(Boolean)) {
        throw new Error("Supply the local VSIX, VS Code executable, LotusRing Kotlin directory and new acceptance workspace.");
    }
    assert.equal(process.platform, "darwin");
    assert.equal(process.arch, "arm64");
    const root = resolve(evidence);
    await mkdir(root);
    delete process.env.SARGA_HOME;
    delete process.env.SARGA_SDK_EXECUTABLE;
    delete process.env.JAVA_HOME;
    process.env.PATH = "/usr/bin:/bin:/usr/sbin:/sbin";
    const [cli, ...cliArgs] = resolveCliArgsFromVSCodeExecutablePath(executable, { reuseMachineInstall: true });

    async function prepare(name: string) {
        const folder = join(root, name);
        const workspace = join(folder, "LotusRing");
        const storyboards = "src/main/storyboards";
        await mkdir(join(workspace, "src/main"), { recursive: true });
        await cp(join(source, storyboards), join(workspace, storyboards), { recursive: true, errorOnExist: true });
        const user = join(folder, "profile");
        const extensions = join(folder, "extensions");
        const store = join(folder, "Presentation");
        await mkdir(join(user, "User"), { recursive: true });
        await writeFile(join(user, "User", "settings.json"), JSON.stringify({
            "chat.disableAIFeatures": true, "workbench.startupEditor": "none",
            "extensions.autoUpdate": false, "extensions.autoCheckUpdates": false,
            "update.mode": "none", "telemetry.telemetryLevel": "off",
        }));
        const isolated = ["--user-data-dir", user, "--extensions-dir", extensions];
        const install = await execute(cli, [...cliArgs, ...isolated, "--install-extension", archive, "--force"],
            { timeout: 60_000 });
        await writeFile(join(folder, "install.log"), install.stdout + install.stderr);
        const installed = (await readdir(extensions)).filter(name => name.startsWith("auroradreamiverse.sarga-ide-plugin-"));
        assert.equal(installed.length, 1);
        const extension = await realpath(join(extensions, installed[0]));
        return { workspace, extension, store };
    }

    async function verify(profile: Awaited<ReturnType<typeof prepare>>, scenario: string) {
        const result = join(root, `${scenario}.json`);
        const proof = await verifyPresentationInstallation(profile, scenario);
        await writeFile(result, JSON.stringify(proof, null, 2) + "\n");
        return proof;
    }

    const normal = await prepare("normal");
    const fresh = await verify(normal, "fresh");
    const reopened = await verify(normal, "reopen");
    assert.deepEqual(reopened.active, fresh.active);
    assert.equal(reopened.receiptInode, fresh.receiptInode);
    assert.equal(reopened.launcherInode, fresh.launcherInode);
    assert.deepEqual(reopened.boards, fresh.boards);

    const mismatch = await prepare("mismatched-pin");
    const lock = join(mismatch.workspace, "gradle", "presentation.lock.json");
    await mkdir(join(mismatch.workspace, "gradle"));
    const mismatchedPin = JSON.stringify({ ...(fresh.active as object), manifestSha256: "f".repeat(64) }) + "\n";
    await writeFile(lock, mismatchedPin);
    await verify(mismatch, "mismatch");
    assert.equal(await readFile(lock, "utf8"), mismatchedPin);

    const altered = await prepare("changed-payload");
    const codec = join(altered.extension, "presentation/bundle/hosts/macos-arm64/application/libexec/media/ffmpeg");
    const file = await open(codec, "r+");
    try {
        const byte = Buffer.alloc(1);
        await file.read(byte, 0, 1, 0);
        byte[0] ^= 1;
        await file.write(byte, 0, 1, 0);
    } finally {
        await file.close();
    }
    await verify(altered, "tamper");
    console.log("Headless VSIX acceptance opened both authored boards and stills, reused the release, and rejected the wrong and tampered bundles.");
}

void main().catch((error: unknown) => {
    console.error(error);
    process.exitCode = 1;
});
