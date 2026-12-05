import { realpath } from "node:fs/promises";
import { basename, isAbsolute, relative, sep } from "node:path";
import * as vscode from "vscode";
import type { ArtefactView } from "./CreativeProtocol";
import type { ReadOnlyViews } from "./ReadOnlyViews";
import type { Diagnostic, ProjectSnapshot, TargetModel, TargetRef } from "./SargaProtocol";
import type { SargaRequests } from "./SargaRequests";
import { ProjectTreeItem } from "./VsCodeProjectTree";
import type { VsCodeSourceFeatures } from "./VsCodeSourceFeatures";

/** Opens the published project facts for one selection without preparing Gradle. */
export class VsCodeTargetDetails {
    constructor(
        private readonly source: Pick<VsCodeSourceFeatures, "projectFor">,
        private readonly requests: Pick<SargaRequests, "command" | "read">,
        private readonly views: Pick<ReadOnlyViews, "open">,
    ) {}

    bind(): vscode.Disposable {
        return this.requests.command("sarga.inspectTarget", location => this.open(location));
    }

    private async open(location: unknown): Promise<void> {
        const tree = location instanceof ProjectTreeItem ? location.selection : undefined;
        const resource = tree ? vscode.Uri.parse(tree.root) : await selectedResource(location);
        if (!resource) return;
        const change = await this.source.projectFor(resource);
        if (!change || (tree && change.root !== tree.root)) {
            throw new Error("Choose a resource in a discovered Sarga project.");
        }
        if (!change.project) {
            await this.views.open("Sarga target details", [change.root, ...change.diagnostics.map(diagnostic)].join("\n"));
            return;
        }
        const project = await this.requests.read<ProjectSnapshot>("sarga/project/current", change.project.workspace);
        const modules = moduleRoots(project);
        const module = tree ? tree.module : await moduleForResource(resource, modules);
        const selectedTarget = tree?.target;
        const targets = project.targets.filter(({ ref }) => selectedTarget
            ? sameTarget(ref, selectedTarget)
            : module === undefined || ref.module === module);
        if (tree?.target && !targets.length) throw new Error("The selected Sarga target is no longer available.");
        if (tree?.module !== undefined && !modules.has(tree.module)) {
            throw new Error("The selected Sarga module is no longer available.");
        }

        const declaration = vscode.Uri.joinPath(vscode.Uri.parse(project.workspace.root), "sarga.project.json");
        const declared = await vscode.workspace.fs.stat(declaration).then(
            entry => (entry.type & vscode.FileType.File) !== 0,
            () => false,
        );
        const title = tree?.target ? `Sarga target · ${tree.target.target}` :
            `Sarga targets · ${module ?? basename(vscode.Uri.parse(project.workspace.root).fsPath)}`;
        const lines = [
            title, project.workspace.root, project.dialect === "JAVA" ? "Java syntax" : "Kotlin syntax",
            ...(declared ? [`Project declaration: ${declaration}`] : []),
            "", "Modules", ...[...modules].map(([id, root]) => `  ${id} · ${root}`),
            ...targets.flatMap(targetDetails),
            ...(!targets.length ? ["", "No targets are declared for this selection."] : []),
            ...[...new Set([...project.problems, ...change.diagnostics].map(diagnostic))],
        ];
        await this.views.open(title, lines.join("\n"));
        await this.browseCompiled(targets);
    }

    private async browseCompiled(targets: readonly TargetModel[]): Promise<void> {
        const options = targets.flatMap(({ ref, dependencies }) => dependencies.flatMap(dependency =>
            dependency.binary ? [{
                label: dependency.coordinate,
                description: [ref.module, ref.target, dependency.scope].filter(Boolean).join(" · "),
                ref: { ...dependency.binary, target: ref },
            }] : []));
        if (!options.length) return;
        const selected = await vscode.window.showQuickPick(options, { title: "Inspect compiled dependency (optional)" });
        if (!selected) return;

        const view = await this.requests.read<ArtefactView>("sarga/artefacts/open", selected.ref);
        await this.views.open(selected.label, [
            `${view.ref.format} · ${view.ref.identity}`, view.ref.uri, "",
            view.representation ?? "The installed SDK did not return a readable archive view.",
            ...view.diagnostics.map(diagnostic),
        ].join("\n"));
    }
}

async function selectedResource(location: unknown): Promise<vscode.Uri | undefined> {
    if (location instanceof vscode.Uri) return location;
    const active = vscode.window.activeTextEditor?.document.uri;
    if (active?.scheme === "file") return active;
    return (await vscode.window.showWorkspaceFolderPick())?.uri;
}

function moduleRoots(project: ProjectSnapshot): ReadonlyMap<string, string> {
    const roots = new Map([[":", project.workspace.root], ...Object.entries(project.declaredModules ?? {})]);
    for (const { ref } of project.targets) {
        if (ref.moduleRoot && !roots.has(ref.module)) roots.set(ref.module, ref.moduleRoot);
    }
    return roots;
}

async function moduleForResource(resource: vscode.Uri, roots: ReadonlyMap<string, string>): Promise<string | undefined> {
    const path = await realpath(resource.fsPath).catch(() => resource.fsPath);
    let owner: { module: string; depth: number } | undefined;
    for (const [module, uri] of roots) {
        if (module === ":") continue;
        const root = vscode.Uri.parse(uri).fsPath;
        const suffix = relative(root, path);
        if (suffix === ".." || suffix.startsWith(`..${sep}`) || isAbsolute(suffix)) continue;
        if (!owner || root.length > owner.depth) owner = { module, depth: root.length };
    }
    return owner?.module;
}

function sameTarget(left: TargetRef, right: TargetRef): boolean {
    return left.workspace.id === right.workspace.id && left.module === right.module && left.target === right.target;
}

function targetDetails(target: TargetModel): string[] {
    const { ref, capabilities, buildActions, dependencies, profileIds } = target;
    const tools = new Set([
        ...profileIds,
        ...buildActions.map(action => [action.toolchain, action.profile, action.platform, action.architecture].join(" · ")),
    ]);
    return [
        "", `${ref.module} · ${ref.target}`, `SDK: ${ref.sdk} · ${capabilities.revision}`,
        `Tool profiles: ${[...tools].join(", ") || "None reported"}`,
        `Available capabilities: ${capabilities.available.join(", ") || "None reported"}`,
        ...target.sources.map(source => `  Source root: ${source}`),
        ...dependencies.map(({ coordinate, kind, scope, sources, binary }) => {
            const type = kind === "jvmModule" ? "JVM dependency" : "Sarga library";
            return [`  ${type}: ${coordinate}${scope ? ` (${scope})` : ""}`,
                sources ? `    Attached source: ${sources}` : "",
                binary ? `    Compiled reference: ${binary.format} · ${binary.identity}` : "",
            ].filter(Boolean).join("\n");
        }),
        ...new Set([...target.buildActionDiagnostics, ...Object.values(capabilities.unavailable)].map(diagnostic)),
    ];
}

function diagnostic(item: Diagnostic): string {
    return `${item.severity} [${item.code}] ${item.message}`;
}
