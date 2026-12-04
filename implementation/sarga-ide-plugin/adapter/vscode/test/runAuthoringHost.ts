import { execFile } from "node:child_process";
import { copyFile, mkdir, readFile, writeFile } from "node:fs/promises";
import { join } from "node:path";
import { promisify } from "node:util";

const execute = promisify(execFile);

// VS Code's extension test mode suppresses modal prompts. Launch this project with real editor prompts.
export async function verifyAuthoringHost(
    profile: string, executable: string, extension: string, sdk: string,
): Promise<void> {
    const project = join(profile, "SDK Authoring");
    await execute(sdk, ["init", project], { timeout: 60_000 });
    const main = join(project, "src", "main", "sarga", "example", "Main.sarga");
    const source = (await readFile(main, "utf8"))
        .replaceAll("aurora.dreamiverse.sarga.creative.foundation.", "aurora.dreamiverse.sarga.libraries.foundation.");
    await writeFile(main, source + "\nfun shadeValue() = 1\nfun studioShade() = shadeValue()\n");
    const companion = join(profile, "authoring-test");
    const user = join(profile, "ui");
    const settings = join(user, "User");
    await Promise.all([mkdir(companion), mkdir(settings, { recursive: true })]);
    await Promise.all([
        writeFile(join(companion, "package.json"), JSON.stringify({
            name: "sarga-authoring-test",
            publisher: "sarga-test",
            version: "1.0.0",
            engines: { vscode: "^1.95.0" },
            main: "./AuthoringHostEntry.js",
            activationEvents: ["onStartupFinished"],
        })),
        writeFile(join(settings, "settings.json"), JSON.stringify({
            "chat.disableAIFeatures": true,
            "workbench.startupEditor": "none",
            "window.dialogStyle": "custom",
            "editor.wordBasedSuggestions": "off",
        })),
        ...["AuthoringHostEntry.js", "WorkbenchSelection.js"].map(file =>
            copyFile(join(__dirname, file), join(companion, file)),
        ),
    ]);
    const result = join(profile, "authoring-result.json");
    await execute(executable, [
        project,
        "--user-data-dir", user,
        "--extensions-dir", join(profile, "authoring-extensions"),
        "--skip-welcome", "--skip-release-notes", "--disable-updates", "--disable-workspace-trust",
        "--remote-debugging-address=127.0.0.1", "--remote-debugging-port=0",
        `--extensionDevelopmentPath=${extension}`, `--extensionDevelopmentPath=${companion}`,
    ], {
        env: {
            ...process.env,
            SARGA_TEST_AUTHORED_SOURCE: main,
            SARGA_TEST_EDITOR_PORT_FILE: join(user, "DevToolsActivePort"),
            SARGA_TEST_AUTHORING_RESULT: result,
        },
        maxBuffer: 2 * 1024 * 1024,
        timeout: 180_000,
    });
    const outcome = JSON.parse(await readFile(result, "utf8")) as { passed: boolean; details?: string };
    if (!outcome.passed) throw new Error(outcome.details ?? "SDK authoring verification failed.");
    console.log("Verified real Sarga import approval, completion, navigation, hover, semantic tokens, and unsaved diagnostics in VS Code.");
}
