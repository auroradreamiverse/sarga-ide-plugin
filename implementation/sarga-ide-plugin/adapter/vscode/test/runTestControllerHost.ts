import { execFile } from "node:child_process";
import { cp, mkdir, readFile, symlink, writeFile } from "node:fs/promises";
import { dirname, join, resolve } from "node:path";
import { promisify } from "node:util";

const execute = promisify(execFile);

export async function verifyTestControllerHost(
    profile: string, executable: string, extension: string, workspace: string,
): Promise<void> {
    const companion = join(profile, "test-controller");
    const user = join(profile, "test-controller-user");
    const settings = join(user, "User");
    await Promise.all([mkdir(companion), mkdir(settings, { recursive: true })]);
    await Promise.all([
        cp(dirname(__dirname), join(companion, "out"), { recursive: true }),
        symlink(join(extension, "node_modules"), join(companion, "node_modules"), "dir"),
        symlink(join(extension, "servers"), join(companion, "servers"), "dir"),
        writeFile(join(companion, "package.json"), JSON.stringify({
            name: "sarga-test-controller",
            publisher: "sarga-test",
            version: "1.0.0",
            engines: { vscode: "^1.95.0" },
            main: "./out/test/TestControllerHostEntry.js",
            activationEvents: ["onStartupFinished"],
            contributes: { debuggers: [{ type: "sarga", label: "Sarga" }] },
        })),
        writeFile(join(settings, "settings.json"), JSON.stringify({
            "chat.disableAIFeatures": true,
            "workbench.startupEditor": "none",
            "window.dialogStyle": "custom",
            "testing.openTesting": "neverOpen",
        })),
    ]);

    // A normal isolated workbench presents the genuine approval dialogs used by the Test Controller.
    const result = resolve(profile, "test-controller-result.json");
    await execute(executable, [
        workspace, "--user-data-dir", user, "--extensions-dir", join(profile, "test-controller-extensions"),
        "--no-sandbox", "--skip-welcome", "--skip-release-notes", "--disable-updates", "--disable-workspace-trust",
        "--remote-debugging-address=127.0.0.1", "--remote-debugging-port=0", `--extensionDevelopmentPath=${companion}`,
    ], {
        env: {
            ...process.env, SARGA_TEST_EDITOR_PORT_FILE: join(user, "DevToolsActivePort"), SARGA_TEST_CONTROLLER_RESULT: result,
        },
        timeout: 160_000,
        maxBuffer: 2 * 1024 * 1024,
    });
    const outcome = JSON.parse(await readFile(result, "utf8")) as { passed: boolean; details?: string };
    if (!outcome.passed) throw new Error(outcome.details ?? "Native Sarga Test Controller verification failed.");
    console.log("Verified native test selection, saved-matrix retry, reviewed run, and debugger routing in the headless VS Code workbench.");
    console.log("Verified reviewed pipeline inputs, asset reimport, storyboard production and media selections in the same headless workbench.");
    console.log("Verified destination-bound builds, exact runtime captures, frame rejection and saved trace handoff.");
}
