import { posix } from "node:path";
import { URI } from "vscode-uri";
import { BuildHierarchyKind, type BuildItemReview } from "./BuildHierarchyProtocol";
import type { TargetModel } from "./SargaProtocol";
import type { ProjectTreeItem } from "./VsCodeProjectTree";

export const projectItemCommands = [
    "open", "source", "build", "run", "debug", "runGame", "debugGame", "artefacts", "tests",
] as const;

export type ProjectItemCommand = typeof projectItemCommands[number];

export function projectItemMenu(item: ProjectTreeItem, target?: TargetModel,
    scope: readonly TargetModel[] = [], buildAvailable = !!target): readonly ProjectItemCommand[] {
    const { buildItem, gameEntry, measurement, entry } = item.selection;
    const workflow = entry?.actionSubject && "workflow" in entry.actionSubject ? entry.actionSubject.workflow : undefined;
    if (workflow && "test" in workflow) return ["tests"];
    if (item.contextValue === "sarga.storyboard" && item.command) return ["open"];
    const available = target?.capabilities.available ?? [];
    const applies = (capability: string) => available.includes(capability) || !!target?.capabilities.unavailable?.[capability];
    if (item.gameTarget || gameEntry) {
        const roles = gameEntry?.actions.flatMap(action => action.roles);
        const launchable = gameEntry ? !!roles?.length : target?.gameTarget?.target.role !== "content";
        return ordered({
            open: true,
            source: !gameEntry && !!target,
            build: !gameEntry && !!target,
            runGame: launchable && applies("run.plan"),
            debugGame: launchable && (applies("run.plan") || applies("debug.launch")),
            artefacts: applies("receipts.list"),
            tests: !gameEntry && applies("tests.discover"),
        });
    }
    if (buildItem) {
        const pipeline = buildItem.kind === BuildHierarchyKind.Pipeline;
        const canRun = (pipeline && buildAvailable) || applies("run.plan");
        return ordered({
            open: true,
            source: !!(measurement || buildItem.source || buildItem.sourceType),
            build: buildAvailable,
            run: canRun,
            debug: canRun || applies("debug.launch"),
            artefacts: (pipeline && !!target) || applies("receipts.list"),
        });
    }
    const canTest = ["project", "module", "target"].includes(item.kind) ||
        (item.kind === "section" && item.selection.section === "tests");
    return canTest && scope.some(model => model.kind === "TEST" || model.capabilities.available.includes("tests.discover") ||
        !!model.capabilities.unavailable?.["tests.discover"]) ? ["tests"] : [];
}

function ordered(enabled: Partial<Record<ProjectItemCommand, boolean>>): ProjectItemCommand[] {
    return projectItemCommands.filter(action => enabled[action]);
}


export function projectItemProblem(item: ProjectTreeItem, action: ProjectItemCommand,
    target?: TargetModel, reviewed?: BuildItemReview["measurements"]): string | undefined {
    if (action === "debug") {
        if (item.selection.pipelineStage) return "The installed Sarga SDK exposes no debugger launch for this pipeline step.";
        if (item.selection.buildItem?.kind === BuildHierarchyKind.Pipeline) {
            return "The installed Sarga SDK exposes no debugger launch for this pipeline.";
        }
    }
    const explicit = item.selection.measurement?.binding;
    const bindings = reviewed ?? item.runMeasurements ?? (explicit ? [explicit] : []);
    if (action === "debug" && bindings.some(binding => {
        const { query } = binding;
        const declared = posix.join(URI.parse(query.workspace.root).path, query.input);
        return declared !== URI.parse(binding.variant).path;
    })) return "This Sarga action does not admit a measurement override.";
    if ((action === "build" || action === "run") && item.selection.buildItem) return undefined;
    const capability = requirements[action];
    if (!capability || target?.capabilities.available.includes(capability)) return undefined;
    if (capability === "debug.launch") {
        return target?.capabilities.unavailable?.[capability]?.message ?? "Sarga does not advertise an interactive debugger for this target.";
    }
    if (!target) return undefined;
    if ((action === "build" || action === "tests") && target.capabilities.available.includes("gradle")) return undefined;
    return target.capabilities.unavailable?.[capability]?.message;
}

const requirements: Partial<Record<ProjectItemCommand, string>> = {
    build: "build.actions.list", run: "run.plan", debug: "debug.launch", runGame: "run.plan",
    debugGame: "debug.launch", artefacts: "receipts.list", tests: "tests.discover",
};
