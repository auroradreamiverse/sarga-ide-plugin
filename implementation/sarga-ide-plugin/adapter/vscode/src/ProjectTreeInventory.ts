import { basename } from "node:path";
import type { CancellationToken } from "vscode";
import type { ActionContextSubject, SourceSpan } from "./ActionContextProtocol";
import type { BuildMeasurementQuery, BuildMeasurementSet } from "./BuildMeasurementProtocol";
import type { BuildHierarchy, BuildItemSourceQuery } from "./BuildHierarchyProtocol";
import type { AssetView, PipelineEntry, StoryboardView } from "./CreativeProtocol";
import type { ArtefactSummary, BuildAction, Page, RunRef, TargetRef, TestCaseRef, WorkspaceRef } from "./SargaProtocol";
import type { SargaRequests } from "./SargaRequests";

export const inventorySections = {
    pipelines: "Pipelines",
    storyboards: "Storyboards",
    assets: "Assets",
    results: "Results",
    tests: "Tests",
    runs: "Active Runs",
} as const;

export type InventorySection = keyof typeof inventorySections;

export interface InventoryEntry {
    readonly id: string;
    readonly label: string;
    readonly detail?: string;
    readonly resource?: string;
    readonly actionSubject?: ActionContextSubject;
}

/** Maps target-scoped reads to inventory labels while retaining the exact server selection. */
export class ProjectTreeInventory {
    constructor(private readonly requests: Pick<SargaRequests, "read">,
        private readonly activeRuns: (target: TargetRef) => readonly RunRef[],
        private readonly uriPath: (resource: string) => string) {}

    hierarchy(workspace: WorkspaceRef, token: CancellationToken): Promise<BuildHierarchy> {
        return this.requests.read<BuildHierarchy>("sarga/project/buildHierarchy", workspace, token);
    }

    buildItemSource(query: BuildItemSourceQuery): Promise<SourceSpan> {
        return this.requests.read<SourceSpan>("sarga/project/buildItemSource", query);
    }

    measurements(query: BuildMeasurementQuery): Promise<BuildMeasurementSet> {
        return this.requests.read<BuildMeasurementSet>("sarga/project/measurements", query);
    }

    async pipeline(target: TargetRef, id: string): Promise<PipelineEntry | undefined> {
        let cursor: string | undefined;
        let revision: string | undefined;
        const seen = new Set<string>();
        do {
            const page = await this.requests.read<Page<PipelineEntry>>("sarga/pipelines/list", { target, cursor });
            if (revision !== undefined && revision !== page.revision) throw new Error("The pipeline catalogue changed. Open the selected item again.");
            revision = page.revision;
            const entry = page.items.find(item => item.id === id);
            if (entry) return entry;
            cursor = page.next ?? undefined;
            if (cursor && seen.has(cursor)) throw new Error("The Sarga pipeline catalogue repeated a page.");
            if (cursor) seen.add(cursor);
        } while (cursor);
        return undefined;
    }

    async gameEntries(target: TargetRef, token: CancellationToken): Promise<readonly NativeGameEntry[]> {
        return gameEntrySelections(await this.requests.read<readonly BuildAction[]>("sarga/build/actions", target, token));
    }

    async read(section: InventorySection, target: TargetRef, cursor: string | undefined,
        token: CancellationToken): Promise<Page<InventoryEntry>> {
        const scope = { target, cursor };
        switch (section) {
            case "pipelines":
                return this.page<PipelineEntry>("sarga/pipelines/list", scope, token, pipeline => ({
                    id: pipeline.id, label: pipeline.name, detail: pipeline.id, resource: pipeline.ref?.uri,
                    actionSubject: pipeline.ref && { workflow: { pipeline: {
                        request: { target, pipeline: pipeline.ref, registration: pipeline, inputs: [] },
                    } } },
                }));
            case "storyboards":
                return this.page<StoryboardView>("sarga/storyboards/list", scope, token, view => ({
                    id: artefactId(view.board), label: view.title, detail: view.board.format, resource: view.board.uri,
                    actionSubject: { evidence: { storyboard: { board: view.board } } },
                }));
            case "assets":
                return this.page<AssetView>("sarga/assets/search", { ...scope, locations: [] }, token, view => ({
                    id: artefactId(view.asset), label: view.metadata.name ?? this.resourceName(view.asset.uri),
                    detail: view.metadata.availability, resource: view.asset.uri,
                    actionSubject: { evidence: { asset: view.asset } },
                }));
            case "results":
                return this.page<ArtefactSummary>("sarga/artefacts/list", scope, token, view => ({
                    id: artefactId(view.ref), label: this.resourceName(view.ref.uri),
                    detail: [view.ref.format, view.metadata.availability].filter(Boolean).join(" · "),
                    resource: view.ref.uri, actionSubject: { evidence: { result: view.ref } },
                }));
            case "tests": {
                const tests = await this.requests.read<readonly TestCaseRef[]>("sarga/tests/discover", target, token);
                const suites = new Map<string, TestCaseRef>();
                for (const test of tests) if (!suites.has(test.suite)) suites.set(test.suite, test);
                const suiteEntries = [...suites].map(([label, test]) => ({
                    id: JSON.stringify(["suite", label]), label, detail: "Test suite",
                    actionSubject: { workflow: { test: { test, suite: true } } },
                }));
                const caseEntries = tests.map(test => ({
                    id: JSON.stringify([test.suite, test.id]), label: test.id, detail: test.suite,
                    resource: test.native?.source, actionSubject: { workflow: { test: { test } } },
                }));
                return { revision: target.graphFingerprint, items: [...suiteEntries, ...caseEntries] };
            }
            case "runs":
                return { revision: target.graphFingerprint, items: this.activeRuns(target).map(run => ({
                    id: JSON.stringify([run.id, run.role]), label: run.entryId ?? run.role,
                    detail: `${run.role} · ${run.destinationId} · process ${run.processId}`,
                    actionSubject: { workflow: { run } },
                })) };
        }
    }

    private async page<T>(method: string, scope: { target: TargetRef; cursor?: string; locations?: readonly string[] },
        token: CancellationToken, map: (entry: T) => InventoryEntry): Promise<Page<InventoryEntry>> {
        const page = await this.requests.read<Page<T>>(method, scope, token);
        return { ...page, items: page.items.map(map) };
    }

    private resourceName(value: string): string {
        const path = this.uriPath(value);
        return basename(path) || path || value;
    }
}

export interface NativeGameEntry {
    readonly id: string;
    readonly actions: readonly BuildAction[];
}

export function gameEntrySelections(actions: readonly BuildAction[]): readonly NativeGameEntry[] {
    const selections = new Map<string, BuildAction[]>();
    for (const action of actions) {
        for (const id of new Set(action.native?.entryIds ?? [])) {
            const matches = selections.get(id) ?? [];
            matches.push(action);
            selections.set(id, matches);
        }
    }
    return [...selections].map(([id, candidates]) => ({ id, actions: candidates }));
}

function artefactId(ref: { receiptId?: string; uri: string; identity: string }): string {
    return ref.receiptId ?? JSON.stringify([ref.uri, ref.identity]);
}
