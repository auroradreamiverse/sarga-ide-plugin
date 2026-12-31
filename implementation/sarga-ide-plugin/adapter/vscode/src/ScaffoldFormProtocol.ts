import type { ScaffoldProjectReview, ScaffoldProjectSelection } from "./SargaProtocol";

export type ScaffoldFormEvent =
    | { readonly type: "chooseLocation" }
    | { readonly type: "invalidate" }
    | { readonly type: "create"; readonly request: number }
    | { readonly type: "review"; readonly request: number; readonly selection: Omit<ScaffoldProjectSelection, "location"> };

export type ScaffoldFormUpdate =
    | { readonly type: "location"; readonly path: string }
    | { readonly type: "review"; readonly request: number; readonly path: string; readonly plan: ScaffoldProjectReview }
    | { readonly type: "created"; readonly request: number; readonly path: string }
    | { readonly type: "failure"; readonly request: number; readonly message: string };
