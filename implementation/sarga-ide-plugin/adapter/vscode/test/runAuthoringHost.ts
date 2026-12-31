import { execFile } from "node:child_process";
import { copyFile, cp, mkdir, readFile, writeFile } from "node:fs/promises";
import { basename, dirname, join } from "node:path";
import { javaFixture, moveDestinationFixture, peerFixture, refactorFixture, reviewFixture } from "./AuthoringFixtures";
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
    await writeFile(join(project, "sarga.project.json"), JSON.stringify({
        schemaVersion: 1,
        projects: [{ projectPath: ":", directory: "" }],
        targets: [{
            id: ":main", kind: "MODEL", providerClass: "example.MainModel",
            sourceRoots: [{ id: "main", sargaRoot: "src/main/sarga", kotlinRoot: "src/main/kotlin" }],
            runtimeLibraries: [{
                kind: "jvmModule", coordinate: { group: "org.joml", module: "joml", version: "1.10.8" },
            }],
        }],
    }));
    await Promise.all([
        writeFile(join(dirname(main), "Review.sarga"), reviewFixture),
        writeFile(join(dirname(main), "Peer.sarga"), peerFixture),
        writeFile(join(dirname(main), "Refactor.sarga"), refactorFixture),
        writeFile(join(dirname(main), "Destination.sarga"), moveDestinationFixture),
    ]);
    const reference = process.env.SARGA_REFERENCE_CHECKOUT;
    if (reference) {
        const pipelines = join(project, "pipelines");
        await mkdir(pipelines, { recursive: true });
        await copyFile(join(reference, "examples", "blender", "acting", "pipelines", "preview.yaml"), join(pipelines, "preview.yaml"));
        await writeFile(join(project, "sarga.run.json"), JSON.stringify({
            pipelines: [{ id: ":acting-preview", source: "pipelines/preview.yaml" }],
        }));
    }
    const preparation = join(profile, "SDK Gradle Preparation");
    await execute(sdk, ["init", preparation], { timeout: 60_000 });
    await writeFile(join(preparation, "sarga.project.json"), JSON.stringify({
        schemaVersion: 1,
        projects: [{ projectPath: ":", directory: "" }],
        targets: [{
            id: ":main", kind: "MODEL", providerClass: "example.MainModel",
            sourceRoots: [{ id: "main", sargaRoot: "src/main/sarga", kotlinRoot: "src/main/kotlin" }],
        }],
    }));
    const java = join(profile, "SDK Java Authoring");
    const javaSource = join(java, "src", "main", "sarga", "studio", "GearPreview.sarga");
    await mkdir(dirname(javaSource), { recursive: true });
    await Promise.all([
        writeFile(javaSource, javaFixture),
        writeFile(join(java, "sarga.project.json"), JSON.stringify({
            schemaVersion: 1, dialect: "java",
            projects: [{ projectPath: ":", directory: "" }],
            targets: [{ id: ":main", kind: "MODEL", providerClass: "studio.GearPreview",
                sourceRoots: [{ id: "main", sargaRoot: "src/main/sarga", kotlinRoot: "src/main/kotlin" }] }],
        })),
    ]);
    const workspace = await authoringWorkspace(profile, project, preparation, java);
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
        ...["AuthoringHostEntry.js", "AuthoringFixtures.js", "WorkbenchSelection.js", "verifySourceActions.js", "verifyCreativeWorkflow.js", "verifySavedBandConfiguration.js",
            "verifyDeliveryRoundTrip.js"].map(file =>
            copyFile(join(__dirname, file), join(companion, file)),
        ),
    ]);
    const result = join(profile, "authoring-result.json");
    await execute(executable, [
        workspace,
        "--user-data-dir", user,
        "--extensions-dir", join(profile, "authoring-extensions"),
        "--skip-welcome", "--skip-release-notes", "--disable-updates", "--disable-workspace-trust",
        "--remote-debugging-address=127.0.0.1", "--remote-debugging-port=0",
        `--extensionDevelopmentPath=${extension}`, `--extensionDevelopmentPath=${companion}`,
    ], {
        env: {
            ...process.env,
            SARGA_TEST_AUTHORED_SOURCE: main,
            SARGA_TEST_JAVA_SOURCE: javaSource,
            SARGA_TEST_TREE_PIPELINE: reference ? ":acting-preview" : "",
            SARGA_TEST_EDITOR_PORT_FILE: join(user, "DevToolsActivePort"),
            SARGA_TEST_AUTHORING_RESULT: result,
        },
        maxBuffer: 2 * 1024 * 1024,
        timeout: 240_000,
    });
    const outcome = JSON.parse(await readFile(result, "utf8")) as { passed: boolean; creative?: boolean; details?: string };
    if (!outcome.passed) throw new Error(outcome.details ?? "SDK authoring verification failed.");
    console.log("Verified real Sarga import approval, completion, navigation, hover, semantic tokens, and unsaved diagnostics in VS Code.");
    if (outcome.creative) console.log("Verified the LotusRing pipeline, storyboard, saved Blender run, and reviewed local delivery in VS Code.");
    else if (process.env.SARGA_VSCODE_LOTUS_PROJECT) throw new Error("The LotusRing editor checks were not run.");
}


async function authoringWorkspace(profile: string, project: string, preparation: string, java: string): Promise<string> {
    const paths = [project, preparation, java];
    const source = process.env.SARGA_VSCODE_LOTUS_PROJECT;
    if (source) {
        const lotus = join(profile, "LotusRing");
        const ignored = new Set([".git", ".gradle", "build"]);
        await cp(source, lotus, {
            recursive: true,
            filter: file => !ignored.has(basename(file)),
        });
        paths.push(lotus);
    }
    const workspace = join(profile, "authoring.code-workspace");
    await writeFile(workspace, JSON.stringify({ folders: paths.map(path => ({ path })) }));
    return workspace;
}
