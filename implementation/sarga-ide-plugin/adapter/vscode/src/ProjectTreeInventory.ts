import type { CancellationToken } from "vscode";
import type { ActionContextSubject, SourceSpan } from "./ActionContextProtocol";
import type { BuildMeasurementQuery, BuildMeasurementSet } from "./BuildMeasurementProtocol";
import type { BuildHierarchy, BuildItemSourceQuery } from "./BuildHierarchyProtocol";
import type { PipelineEntry } from "./CreativeProtocol";
import type { BuildAction, Page, TargetRef, TestCaseRef, WorkspaceRef } from "./SargaProtocol";
import type { SargaRequests } from "./SargaRequests";

export interface InventoryEntry {
    readonly id: string;
    readonly label: string;
    readonly detail?: string;
    readonly resource?: string;
    readonly actionSubject?: ActionContextSubject;
}

/** Maps target-scoped reads to inventory labels while retaining the exact server selection. */
export class ProjectTreeInventory {
    constructor(private readonly requests: Pick<SargaRequests, "read">) {}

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

    async tests(target: TargetRef, token: CancellationToken): Promise<readonly InventoryEntry[]> {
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
        return [...suiteEntries, ...caseEntries];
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
