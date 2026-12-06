import { isDeepStrictEqual } from "node:util";
import type { ContextualActionCandidate } from "./ActionContextProtocol";
import type { ArtefactRef, BuildAction, RunDestination, TargetRef } from "./SargaProtocol";

export type LaunchInputs = { readonly role: string; readonly entry?: string };

export function runDestinationKey(target: TargetRef): string {
    return `sarga.runDestination.${JSON.stringify([target.workspace.root, target.module, target.target])}`;
}

export function selectRole(choice: ContextualActionCandidate, roles?: readonly string[]): string | undefined {
    if (choice.role && roles && !roles.includes(choice.role)) {
        throw new Error("The SDK build does not declare the selected Sarga role.");
    }
    return choice.role ?? (roles?.length === 1 ? roles[0] : undefined);
}

export function matchesLaunchBuild(action: BuildAction, destination: RunDestination, inputs: LaunchInputs,
    reviewed?: BuildAction): boolean {
    const launchable = action.native
        ? action.native.entryIds.includes(inputs.entry ?? "") && action.native.role === inputs.role
        : action.id === "plan-archive" && destination.launchFormats.includes("sarga-plan-archive");
    return launchable && action.roles.includes(inputs.role) && (!reviewed ||
        action.id === reviewed.id && action.variant === reviewed.variant &&
        (action.native ? action.native.engine === reviewed.native?.engine : action.inputRevision === reviewed.inputRevision));
}

export function matchesSavedLaunch(ref: ArtefactRef, target: TargetRef, choice?: ContextualActionCandidate): boolean {
    if (choice && !isDeepStrictEqual(ref.target, target)) return false;
    const launch = ref.launch;
    if (!launch) return !choice?.entryId && !ref.receiptId && (ref.format === "jar" || ref.format === "splan");
    return (!choice?.entryId || launch.entries.includes(choice.entryId)) &&
        (!choice?.role || launch.roles.includes(choice.role));
}
