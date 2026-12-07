import { verifyAuthoringHost } from "./runAuthoringHost";
import { verifyTestControllerHost } from "./runTestControllerHost";
import { verifyCandidateHost } from "./verifyCandidateHost";
import { execFile } from "node:child_process";
import { access, mkdir, mkdtemp, readdir, realpath, rm, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { basename, dirname, join, resolve } from "node:path";
import { promisify } from "node:util";
import { downloadAndUnzipVSCode, resolveCliArgsFromVSCodeExecutablePath, runTests } from "@vscode/test-electron";

const execute = promisify(execFile);
const supportedEditor = "1.145.3";

async function main(): Promise<void> {
    const vsix = process.env.SARGA_VSCODE_VSIX;
    if (!vsix) throw new Error("Set SARGA_VSCODE_VSIX to the archive under verification.");
    await access(vsix);
    const vscodeExecutablePath = process.env.SARGA_VSCODE_EXECUTABLE ?? await downloadedEditor();
    const profile = await realpath(await mkdtemp(join(tmpdir(), "sarga-vscode-host-")));
    try {
        const kotlin = join(profile, "Ring Animation");
        const java = join(profile, "Arena Tools");
        const nested = join(kotlin, "Review Tools");
        await Promise.all([mkdir(nested, { recursive: true }), mkdir(java)]);
        await Promise.all([
            writeFile(join(kotlin, "settings.gradle.kts"), 'rootProject.name = "ring"\n'),
            writeFile(join(java, "settings.gradle.kts"), 'rootProject.name = "arena"\n'),
            writeFile(join(kotlin, "gradle.properties"), "sarga.dialect=kotlin\n"),
            writeFile(join(java, "gradle.properties"), "sarga.dialect=java\n"),
            writeFile(join(kotlin, "Turntable.sarga"), 'val name = "Ring 🎮"\n'),
            writeFile(join(java, "Arena.sarga"), 'var name = "Arena";\n'),
            writeFile(join(nested, "settings.gradle.kts"), 'rootProject.name = "review"\n'),
            writeFile(join(nested, "gradle.properties"), "sarga.dialect=java\n"),
            writeFile(join(nested, "LensReview.sarga"), "class LensReview {}\n"),
        ]);
        const workspace = join(profile, "test.code-workspace");
        await writeFile(workspace, JSON.stringify({ folders: [{ path: kotlin }, { path: java }] }));
        const extensions = join(profile, "extensions");
        const user = join(profile, "user");
        const settings = join(user, "User");
        await mkdir(settings, { recursive: true });
        await writeFile(join(settings, "settings.json"), JSON.stringify({
            "chat.disableAIFeatures": true,
            "workbench.startupEditor": "none",
        }));
        const isolated = ["--user-data-dir", user, "--extensions-dir", extensions];
        const [cli, ...arguments_] = resolveCliArgsFromVSCodeExecutablePath(vscodeExecutablePath, {
            reuseMachineInstall: true,
        });
        const outcome = await execute(cli, [...arguments_, ...isolated, "--install-extension", vsix, "--force"], {
            env: { ...process.env, DONT_PROMPT_WSL_INSTALL: "1" },
            timeout: 60_000,
        });
        console.log(outcome.stdout.trim());
        const installed = (await readdir(extensions, { withFileTypes: true })).filter(
            entry => entry.isDirectory() && entry.name.startsWith("auroradreamiverse.sarga-ide-plugin-")
        );
        if (installed.length !== 1) throw new Error("Expected one installed Sarga VSIX.");
        const extension = join(extensions, installed[0].name);
        if (process.env.SARGA_VSCODE_CANDIDATE_HEADLESS === "1") {
            await verifyCandidateHost(extension, profile, kotlin);
            return;
        }
        await runTests({
            vscodeExecutablePath,
            extensionDevelopmentPath: extension,
            extensionTestsPath: resolve("out/test/VsCodeAdapterIntegrationTest.js"),
            extensionTestsEnv: { SARGA_TEST_EDITOR_PORT_FILE: join(user, "DevToolsActivePort") },
            launchArgs: [workspace, ...isolated, "--remote-debugging-address=127.0.0.1", "--remote-debugging-port=0"],
        });
        await verifyTestControllerHost(profile, vscodeExecutablePath, extension, kotlin);
        const sdk = process.env.SARGA_SDK_EXECUTABLE;
        if (sdk && process.env.SARGA_HOME) await verifyAuthoringHost(profile, vscodeExecutablePath, extension, sdk);
    } finally {
        await rm(profile, { recursive: true, force: true });
    }
}

async function downloadedEditor(): Promise<string> {
    const cachePath = resolve("build/vscode-host");
    await mkdir(cachePath, { recursive: true });
    const executable = await downloadAndUnzipVSCode({ version: supportedEditor, cachePath });
    try {
        await access(executable);
        return executable;
    } catch (failure) {
        if (process.platform !== "darwin" || basename(executable) !== "Electron") throw failure;
        const code = join(dirname(executable), "Code");
        await access(code);
        return code;
    }
}

void main().catch((failure: unknown) => {
    console.error(failure);
    process.exitCode = 1;
});
