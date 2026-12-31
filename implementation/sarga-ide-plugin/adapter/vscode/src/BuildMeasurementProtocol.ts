import type { WorkspaceRef } from "./SargaProtocol";

export interface BuildMeasurementQuery {
    readonly workspace: WorkspaceRef;
    readonly itemSelector: string;
    readonly input: string;
}

export interface BuildMeasurementBinding {
    readonly query: BuildMeasurementQuery;
    readonly variant: string;
    readonly digest: { readonly algorithm: string; readonly digest: string };
}

export interface BuildMeasurementSet {
    readonly title: string;
    readonly variants: readonly BuildMeasurementVariant[];
}

interface BuildMeasurementVariant {
    readonly label: string;
    readonly binding: BuildMeasurementBinding;
    readonly sections: readonly BuildMeasurementSection[];
}

interface BuildMeasurementSection {
    readonly title: string;
    readonly values: readonly { readonly name: string; readonly value: string; readonly unit?: string }[];
}
