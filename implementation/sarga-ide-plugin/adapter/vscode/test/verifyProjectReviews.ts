import { strict as assert } from "node:assert";
import * as vscode from "vscode";
import type {
    ProjectChange, ProjectSnapshot, ScaffoldPlan, ScaffoldRequest, ScaffoldStarter, TargetModel, TargetRef,
} from "../src/SargaProtocol";
import { VsCodeProjectActions } from "../src/VsCodeProjectActions";
import { ProjectTreeItem } from "../src/VsCodeProjectTree";
import { sdkReviews } from "./SdkReviewFixture";
import { assertInputValidation, assertWorkbenchNotification, chooseDialogButton, chooseQuickPickItem, dismissQuickInput, fillInputBox } from "./WorkbenchSelection";

export async function verifyProjectReviews(root: vscode.Uri, portFile: string): Promise<void> {
    const workspace = { id: "course-project", root: root.toString(), revision: 1 };
    const courseRoot = vscode.Uri.joinPath(root, "course");
    const target: TargetRef = {
        workspace, module: ":course", target: "editor", sdk: "sarga", graphFingerprint: "course-graph", dialect: "KOTLIN",
        moduleRoot: courseRoot.toString(),
    };
    const model: TargetModel = {
        ref: target, sources: [], outputs: [], capabilities: { available: [], unavailable: {}, revision: target.graphFingerprint },
        dependencies: [], profileIds: [], buildActions: [], buildActionDiagnostics: [],
    };
    const project: ProjectSnapshot = { workspace, dialect: "KOTLIN", targets: [model], problems: [] };
    let change: ProjectChange | undefined = { root: workspace.root, needsImport: true, diagnostics: [] };
    const selection = {
        combinationId: "desktop-editor", engine: "unreal", engineBaseline: "unreal-5.8.4-58902052",
        moduleIds: [":course"], targets: [{
            targetId: ":course:editor", role: "editor", platform: "Mac", abi: "arm64", toolProfileId: "unreal-editor",
            toolProfileRevision: "unreal-macos-profile",
        }],
    };
    const starter: ScaffoldStarter = {
        id: "unreal-game", revision: 1, toolchainId: "unreal-editor", wrapperMode: "managed",
        parentModuleIds: [], targetIds: [":course:editor"], prerequisites: [],
        toolchain: { sdkRevision: "installed-sdk", releaseDigest: "sdk-package-digest", gradleVersion: "9.7.0",
            compilerVersion: "2.3.20", jvmTarget: 21 },
        gameCombinations: [
            { selection, dialects: ["JAVA"], prerequisites: [] },
            { selection: { ...selection, combinationId: "android-client" }, dialects: ["JAVA"], prerequisites: [{
                code: "UNREAL_ANDROID_TOOLCHAIN_REQUIRED", severity: "error", message: "Verify the Android SDK in Sarga Setup.",
            }] },
        ],
    };
    const newProject = { workspace, parent: workspace.root, kind: "project", sdk: "sarga", dialect: "JAVA" } as const;
    const gameRequest: ScaffoldRequest = {
        ...newProject, name: "Course", selectedStarter: starter, starter: undefined, modules: [], capabilities: [],
        targets: [], wrapper: true, parentModule: undefined, gameSelection: selection,
    };
    const childRoot = vscode.Uri.joinPath(root, "course", "levels");
    const newChild = { workspace, parent: courseRoot.toString(), kind: "submodule", sdk: "sarga", dialect: "KOTLIN" } as const;
    const childRequest: ScaffoldRequest = {
        ...newChild, name: "levels", selectedStarter: undefined, starter: "empty", modules: [], capabilities: [],
        targets: [], wrapper: false, parentModule: ":course", gameSelection: undefined,
    };
    const rootOnly = { ...project, targets: [{ ...model, ref: { ...target, module: ":", moduleRoot: workspace.root } }] };
    const discovered = {
        ...project, workspace: { ...workspace, revision: 2 },
        declaredModules: { ":": workspace.root, ":course": courseRoot.toString(), ":course:levels": childRoot.toString() },
    };
    const moduleOnly = { workspace, parent: workspace.root, kind: "module", sdk: "sarga", dialect: "KOTLIN" } as const;
    const moduleStarter = { ...starter, id: "sarga-assets", gameCombinations: undefined, targetIds: [], parentModuleIds: [] };
    const moduleRequest: ScaffoldRequest = {
        ...moduleOnly, name: "levels", selectedStarter: moduleStarter, starter: undefined, wrapper: false,
        modules: [], capabilities: [], targets: [], gameSelection: undefined, parentModule: undefined,
    };
    const digest = { algorithm: "SHA-256", digest: "reviewed-component-source" };
    const review: ScaffoldPlan = {
        workspace, destination: vscode.Uri.joinPath(root, "Course").toString(), fingerprint: "desktop-starter-1",
        changes: [], diagnostics: [], review: {
            selection: { kind: "project", dialect: "JAVA", starter, gameSelection: selection },
            files: [
                { path: vscode.Uri.joinPath(root, "Course", "settings.gradle.kts").toString(), after: digest },
                { path: vscode.Uri.joinPath(root, "Course", "sarga.project.json").toString(), before: digest, after: digest },
            ],
            registrations: [{ moduleId: ":course", targetIds: starter.targetIds,
                gameTargets: [{ engineBaseline: selection.engineBaseline, engine: selection.engine, target: selection.targets[0] }] }],
        },
    };
    const child: ScaffoldPlan = {
        workspace, destination: childRoot.toString(), fingerprint: "course-levels", diagnostics: [],
        changes: [{ path: vscode.Uri.joinPath(childRoot, "build.gradle.kts").toString(), executable: false, after: { content: [] } }],
    };
    const refreshedTarget = { ...target, workspace: { ...workspace, revision: 3 } };
    const refreshedModel = { ...model, ref: refreshedTarget };
    const defaultPlan: ScaffoldPlan = { ...child, workspace, destination: vscode.Uri.joinPath(root, "preview").toString(),
        review: { selection: { kind: "module", dialect: "KOTLIN", starter: moduleStarter }, files: [],
            registrations: [{ moduleId: ":preview", targetIds: [":preview:render"] }] } };
    const reviewedModule = { ...moduleRequest, name: "preview" };
    const unregistered = { ...project, declaredModules: { ":preview": defaultPlan.destination } };
    const discoveryCases = [
        { published: { ...unregistered, problems: [{ code: "MISSING_SDK", severity: "error", message: "Verify project SDK" }] },
            problem: "MISSING_SDK: Verify project SDK" },
        { published: { ...unregistered, dialect: "JAVA" }, problem: "different Sarga dialect" },
        { published: { ...unregistered, declaredModules: {} }, problem: "do not register module :preview" },
        { published: { ...unregistered, declaredModules: { ":preview": courseRoot.toString() } }, problem: "at the reviewed location" },
        { published: unregistered, problem: "omit the reviewed targets :preview:render" },
        { published: undefined, problem: "SDK discovery transport unavailable" },
    ] as const;
    const sdk = sdkReviews(target, [
        { method: "sarga/project/open", input: { root: workspace.root }, result: project },
        { method: "sarga/project/refresh", input: {}, grantOnly: true, grantAction: "gradle.import",
            grantFingerprint: "", result: project },
        { method: "sarga/project/select", input: target, result: model },
        { method: "sarga/project/starters", input: newProject, result: [starter] },
        { method: "sarga/project/starters", input: newProject, result: [starter] },
        { method: "sarga/project/preview", input: gameRequest, result: review },
        { method: "sarga/project/starters", input: newChild, result: [] },
        { method: "sarga/project/preview", input: childRequest, result: child },
        { method: "sarga/project/create", input: { selection: child }, grantAction: "project.create",
            grantFingerprint: child.fingerprint, result: child.destination },
        { method: "sarga/project/open", input: { root: workspace.root }, result: discovered },
        { method: "sarga/project/starters", input: moduleOnly, result: [moduleStarter] },
        { method: "sarga/project/open", input: { root: workspace.root }, result: project },
        { method: "sarga/project/starters", input: newProject, result: [starter] },
        { method: "sarga/project/starters", input: moduleOnly, result: [moduleStarter] },
        { method: "sarga/project/preview", input: moduleRequest, result: { ...child, diagnostics: [{
            code: "MODULE_ALREADY_EXISTS", severity: "error", message: "The levels module is already registered.",
        }] } },
        { method: "sarga/project/select", input: refreshedTarget, result: refreshedModel },
        { method: "sarga/project/starters", input: { ...newChild, workspace: discovered.workspace }, result: [moduleStarter] },
        { method: "sarga/project/starters", input: { ...newChild, workspace: discovered.workspace, parent: childRoot.toString() },
            result: [{ ...moduleStarter, id: "empty", parentModuleIds: [":course:levels"] }] },
        ...discoveryCases.flatMap(({ published, problem }) => [
            { method: "sarga/project/starters", input: moduleOnly, result: [moduleStarter] },
            { method: "sarga/project/preview", input: reviewedModule, result: defaultPlan },
            { method: "sarga/project/create", input: { selection: defaultPlan }, grantAction: "project.create",
                grantFingerprint: defaultPlan.fingerprint, result: defaultPlan.destination },
            { method: "sarga/project/open", input: { root: workspace.root }, result: published,
                failure: published ? undefined : new Error(problem) },
        ]),
    ]);
    const actions = new VsCodeProjectActions({ projectFor: async () => change }, sdk.requests);
    const bindings = actions.bind();
    try {
        await assert.rejects(actions.activeTarget(root), /Import the updated Sarga project/u);
        await assert.rejects(Promise.resolve(vscode.commands.executeCommand("sarga.selectTarget", root)), /Import the Sarga project/u);
        change = undefined;
        await assert.rejects(actions.activeTarget(root), /Import the Sarga project/u);

        const importing = vscode.commands.executeCommand("sarga.importProject", root);
        await chooseDialogButton(portFile, "Import the selected Sarga project?", "Approve");
        await importing;

        change = { root: workspace.root, needsImport: false, diagnostics: [], project };
        const choosing = actions.activeTarget(root);
        await chooseQuickPickItem(portFile, "Sarga target", ":course · editor");
        assert.deepEqual(await choosing, target);
        const activating = vscode.commands.executeCommand("sarga.selectTarget", root);
        await chooseQuickPickItem(portFile, "Sarga target", ":course · editor");
        await activating;

        const unavailable = assert.rejects(Promise.resolve(vscode.commands.executeCommand("sarga.newProject", root)),
            /Verify the Android SDK/u);
        await chooseQuickPickItem(portFile, "Project-wide Sarga syntax", "Java syntax");
        await chooseQuickPickItem(portFile, "Sarga starter", "unreal-game · android-client");
        await unavailable;

        const cancelled = vscode.commands.executeCommand("sarga.newProject", root);
        await chooseQuickPickItem(portFile, "Project-wide Sarga syntax", "Java syntax");
        await chooseQuickPickItem(portFile, "Sarga starter", "unreal-game · desktop-editor");
        await fillInputBox(portFile, "New Sarga project", "../outside");
        await assertInputValidation(portFile, "New Sarga project", "Use letters, digits, hyphens, or underscores.");
        await enterDirectory(portFile, "New Sarga project", "Course");
        await chooseDialogButton(portFile, "Apply the reviewed Sarga project files?", "Cancel");
        await cancelled;

        await vscode.workspace.fs.createDirectory(courseRoot);
        const nesting = vscode.commands.executeCommand("sarga.newSubmodule", courseRoot);
        await chooseQuickPickItem(portFile, "Sarga starter", "Empty submodule");
        await enterDirectory(portFile, "New Sarga module", "levels");
        await vscode.workspace.fs.createDirectory(childRoot);
        await chooseDialogButton(portFile, "Apply the reviewed Sarga project files?", "Approve");
        await nesting;

        change = { root: workspace.root, needsImport: false, diagnostics: [], project: rootOnly };
        const missingParent = assert.rejects(Promise.resolve(vscode.commands.executeCommand("sarga.newSubmodule", root)),
            /Choose an existing Gradle module/u);
        await missingParent;

        const module = vscode.commands.executeCommand("sarga.newModule", childRoot);
        await chooseQuickPickItem(portFile, "Sarga starter", moduleStarter.id);
        await dismissQuickInput(portFile, "New Sarga module");
        await module;

        change = { root: workspace.root, needsImport: false, diagnostics: [], project: { ...project, active: target } };
        assert.deepEqual(await actions.activeTarget(root), target);
        const importCancelled = vscode.commands.executeCommand("sarga.importProject");
        await chooseDialogButton(portFile, "Import the selected Sarga project?", "Cancel");
        await importCancelled;
        const dialectCancelled = vscode.commands.executeCommand("sarga.newProject", root);
        await dismissQuickInput(portFile, "Project-wide Sarga syntax");
        await dialectCancelled;
        const starterCancelled = vscode.commands.executeCommand("sarga.newProject", root);
        await chooseQuickPickItem(portFile, "Project-wide Sarga syntax", "Java syntax");
        await dismissQuickInput(portFile, "Sarga starter");
        await starterCancelled;
        const parentCancelled = vscode.commands.executeCommand("sarga.newSubmodule", root);
        await dismissQuickInput(portFile, "Parent Gradle module");
        await parentCancelled;
        const conflict = assert.rejects(Promise.resolve(vscode.commands.executeCommand("sarga.newModule", childRoot)),
            /levels module is already registered/u);
        await chooseQuickPickItem(portFile, "Sarga starter", moduleStarter.id);
        await enterDirectory(portFile, "New Sarga module", "levels");
        await conflict;

        const asNode = (module?: string, selected?: TargetRef, rootUri = workspace.root) =>
            new ProjectTreeItem(selected ? "target" : module ? "module" : "project", module ?? "project", "Course",
                { root: rootUri, module, target: selected });
        const current = { ...project, workspace: refreshedTarget.workspace, targets: [refreshedModel], active: refreshedTarget };
        change = { root: workspace.root, needsImport: false, diagnostics: [], project: current };
        assert.deepEqual(await actions.workspaceFor(root), refreshedTarget.workspace);
        assert.deepEqual(await actions.activeTarget(asNode(undefined, target)), refreshedTarget);
        assert.deepEqual(await actions.activeTarget(asNode(":course")), refreshedTarget);
        await vscode.commands.executeCommand("sarga.selectTarget", asNode(":course", target));
        await assert.rejects(actions.activeTarget(asNode(":missing")), /no declared targets/u);
        await assert.rejects(actions.activeTarget(asNode(undefined, { ...target, target: "old" })), /no longer available/u);
        await assert.rejects(actions.activeTarget(asNode(undefined, target, "file:///unopened-project")), /Refresh the selected Sarga project/u);
        change = { ...change, needsImport: true };
        await assert.rejects(actions.workspaceFor(root), /Import the updated Sarga project before opening its storyboard/u);
        await assert.rejects(actions.activeTarget(asNode(":course")), /Refresh the selected Sarga project/u);
        change = { ...change, project: undefined, diagnostics: [{ severity: "error", code: "NO_PROJECT", message: "No registered project" }] };
        await assert.rejects(Promise.resolve(vscode.commands.executeCommand("sarga.newModule", root)), /No registered project/u);
        change = { root: workspace.root, needsImport: false, diagnostics: [], project: discovered };
        await assert.rejects(Promise.resolve(vscode.commands.executeCommand("sarga.newSubmodule", asNode(":moved"))), /parent module is no longer available/u);
        const choice = vscode.commands.executeCommand("sarga.newSubmodule", asNode(":course"));
        await dismissQuickInput(portFile, "Sarga starter");
        await choice;
        const selectedParent = vscode.commands.executeCommand("sarga.newSubmodule", root);
        await chooseQuickPickItem(portFile, "Parent Gradle module", ":course:levels");
        await chooseQuickPickItem(portFile, "Sarga starter", "Empty submodule");
        await dismissQuickInput(portFile, "New Sarga module");
        await selectedParent;
        const descriptor = vscode.Uri.joinPath(root, "sarga.project.json");
        const other = vscode.Uri.joinPath(root, "notes.txt");
        await vscode.workspace.fs.writeFile(descriptor, Buffer.from("{}"));
        await vscode.workspace.fs.writeFile(other, Buffer.from("notes"));
        try {
            const fromDescriptor = vscode.commands.executeCommand("sarga.newProject", descriptor);
            await dismissQuickInput(portFile, "Project-wide Sarga syntax");
            await fromDescriptor;
            await assert.rejects(Promise.resolve(vscode.commands.executeCommand("sarga.newProject", other)), /Choose a local folder/u);
        } finally {
            await vscode.workspace.fs.delete(descriptor);
            await vscode.workspace.fs.delete(other);
        }
        change = { root: workspace.root, needsImport: false, diagnostics: [], project };
        for (const { problem } of discoveryCases) {
            const approved = vscode.commands.executeCommand("sarga.newModule", root);
            await chooseQuickPickItem(portFile, "Sarga starter", moduleStarter.id);
            await enterDirectory(portFile, "New Sarga module", "preview");
            await chooseDialogButton(portFile, "Apply the reviewed Sarga project files?", "Approve");
            await approved;
            await assertWorkbenchNotification(portFile, problem);
        }
        sdk.verify();
    } finally {
        for (const binding of bindings) binding.dispose();
    }
}

async function enterDirectory(portFile: string, title: string, name: string) {
    await fillInputBox(portFile, title, name);
    await vscode.commands.executeCommand("workbench.action.acceptSelectedQuickOpenItem");
}
