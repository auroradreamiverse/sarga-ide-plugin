import { mkdir, mkdtemp, rm, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join, resolve } from "node:path";
import { runTests } from "@vscode/test-electron";

async function main(): Promise<void> {
    const vscodeExecutablePath = process.env.SARGA_VSCODE_EXECUTABLE;
    if (!vscodeExecutablePath) throw new Error("Set SARGA_VSCODE_EXECUTABLE to the VS Code executable.");
    const profile = await mkdtemp(join(tmpdir(), "sarga-vscode-host-"));
    try {
        const kotlin = join(profile, "Ring Animation");
        const java = join(profile, "Arena Tools");
        await Promise.all([mkdir(kotlin), mkdir(java)]);
        await Promise.all([
            writeFile(join(kotlin, "gradle.properties"), "sarga.dialect=kotlin\n"),
            writeFile(join(java, "gradle.properties"), "sarga.dialect=java\n"),
            writeFile(join(kotlin, "Turntable.sarga"), "val name = \"Ring 🎮\"\n"),
            writeFile(join(java, "Arena.sarga"), "var name = \"Arena\";\n"),
        ]);
        const workspace = join(profile, "test.code-workspace");
        await writeFile(workspace, JSON.stringify({ folders: [{ path: kotlin }, { path: java }] }));
        await runTests({
            vscodeExecutablePath,
            extensionDevelopmentPath: resolve("build/extension"),
            extensionTestsPath: resolve("out/test/VsCodeAdapterIntegrationTest.js"),
            launchArgs: [workspace, "--disable-workspace-trust", "--user-data-dir", join(profile, "user"),
                "--extensions-dir", join(profile, "extensions")],
        });
    } finally {
        await rm(profile, { recursive: true, force: true });
    }
}

void main().catch((failure: unknown) => {
    console.error(failure);
    process.exitCode = 1;
});
