import type { SourceSpan } from "./ActionContextProtocol";
import type { BuildMeasurementBinding, BuildMeasurementQuery } from "./BuildMeasurementProtocol";
import type { Diagnostic, TargetRef, WorkspaceRef } from "./SargaProtocol";

export enum BuildHierarchyKind {
    Pipeline = 0,
    Assembly = 1,
    Component = 2,
    Operation = 3,
    GameTarget = 4,
}

export interface BuildHierarchy {
    readonly items: readonly BuildHierarchyItem[];
    readonly diagnostics: readonly Diagnostic[];
}

export interface BuildHierarchyItem {
    readonly id: string;
    readonly selector: string;
    readonly kind: BuildHierarchyKind;
    readonly targetId?: string;
    readonly source?: string;
    readonly sourceType?: string;
    readonly outputs: readonly string[];
    readonly uses: readonly string[];
    readonly usedBy: readonly string[];
    readonly stages?: readonly BuildHierarchyStage[];
    readonly measurementInputs?: readonly string[];
    readonly libraryTargets?: readonly string[];
    readonly inputProducers?: readonly string[];
}

export interface BuildHierarchyStage {
    readonly id: string;
    readonly selector: string;
    readonly itemId: string;
    readonly dependencies: readonly string[];
}

export function buildItemTitle(item: BuildHierarchyItem): string {
    return item.selector.split(":").at(-1) || item.selector;
}

export const buildItemLabels: Readonly<Record<BuildHierarchyKind, string>> = {
    [BuildHierarchyKind.Pipeline]: "Pipeline",
    [BuildHierarchyKind.Assembly]: "Assembly",
    [BuildHierarchyKind.Component]: "Component",
    [BuildHierarchyKind.Operation]: "Operation",
    [BuildHierarchyKind.GameTarget]: "Game target",
};

export interface BuildItemSourceQuery {
    readonly workspace: WorkspaceRef;
    readonly itemId?: string;
    readonly measurement?: BuildMeasurementQuery;
    readonly variant?: string;
    readonly gameTarget?: TargetRef;
}

export interface BuildItemReviewQuery {
    readonly target: TargetRef;
    readonly itemId: string;
    readonly measurements: readonly BuildMeasurementBinding[];
    readonly runScope?: { readonly pipelineId?: string; readonly stageId?: string };
}

export interface BuildItemReview {
    readonly query: BuildItemReviewQuery;
    readonly item: BuildHierarchyItem;
    readonly source: SourceSpan;
    readonly measurements: readonly BuildMeasurementBinding[];
    readonly fingerprint: string;
    readonly diagnostics: readonly Diagnostic[];
    readonly refreshScope?: string;
    readonly publicRun?: boolean;
    readonly placement?: { readonly pipeline: BuildHierarchyItem; readonly source: SourceSpan; readonly stage: BuildHierarchyStage };
}
