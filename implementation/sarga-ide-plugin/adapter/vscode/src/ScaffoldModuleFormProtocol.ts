import type { ScaffoldModulePlan } from "./SargaProtocol";

export type ModuleFormRequest =
    | { readonly type: "cancel" | "invalidate" }
    | { readonly type: "create"; readonly request: number }
    | { readonly type: "review"; readonly request: number; readonly parentId: string; readonly layoutId: string; readonly name: string };

export type ModuleFormUpdate =
    | { readonly type: "plan"; readonly request: number; readonly plan: ScaffoldModulePlan }
    | { readonly type: "problem"; readonly request: number; readonly message: string };
