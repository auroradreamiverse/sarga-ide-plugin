import type { ProjectItemCommand } from "./ProjectItemMenu";

export interface SidebarRow {
    readonly id: string;
    readonly label: string;
    readonly description?: string;
    readonly tooltip?: string;
    readonly icon?: string;
    readonly expandable: boolean;
    readonly paged: boolean;
    readonly expanded: boolean;
    readonly openable: boolean;
    readonly actionable: boolean;
    readonly actions: readonly ProjectItemCommand[];
    readonly blockedActions?: readonly ProjectItemCommand[];
}

export type SidebarEvent =
    | { readonly type: "ready" }
    | { readonly type: "newModule"; readonly revision: number; readonly root: string }
    | { readonly type: "select"; readonly revision: number; readonly root: string }
    | { readonly type: "expand" | "open"; readonly revision: number; readonly id: string };

interface SidebarProjectChoice {
    readonly root: string;
    readonly label: string;
    readonly path: string;
}

export type SidebarUpdate =
    | {
        readonly type: "project";
        readonly revision: number;
        readonly root?: string;
        readonly choices: readonly SidebarProjectChoice[];
        readonly rows: readonly SidebarRow[];
        readonly project?: string;
        readonly canAddModule: boolean;
        readonly projectActions?: readonly ProjectItemCommand[];
    }
    | { readonly type: "children"; readonly revision: number; readonly id: string; readonly rows: readonly SidebarRow[] }
    | { readonly type: "choices"; readonly revision: number; readonly choices: readonly SidebarProjectChoice[] }
    | { readonly type: "invalidate"; readonly revision: number; readonly id: string }
    | { readonly type: "reveal"; readonly revision: number; readonly path: readonly string[]; readonly select: boolean }
    | { readonly type: "collapse"; readonly revision: number };

export interface SidebarContext {
    readonly sargaRow?: string;
    readonly sargaRevision?: number;
    readonly sargaActionable: boolean;
}
