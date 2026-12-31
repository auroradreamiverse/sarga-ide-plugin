import { createHash } from "node:crypto";
import type { BuildItemReview } from "./BuildHierarchyProtocol";
import { escapeHtml, type ReadOnlyViews } from "./ReadOnlyViews";
import { VsCodeRunProgress, type BuildResultActions } from "./VsCodeRunProgress";
import type { BuildOutput, OperationProgress } from "./SargaProtocol";

export const warmCache = "Warm · Reuse when current";

export function cacheApproval(selection: string, scope?: string): string {
    return scope ? createHash("sha256").update([selection, "cold", scope].join("\u0000")).digest("hex") : selection;
}

export function cacheSummary(scope?: string): string {
    return scope ? `Cache · Cold · Refresh project ${scope}` : `Cache · ${warmCache}`;
}

export function openBuildItemReviewView(views: ReadOnlyViews, review: BuildItemReview, details: string,
    build: (scope: string | undefined, observe: (event: OperationProgress<BuildOutput>) => void) => Promise<BuildOutput | undefined>,
    resultActions?: BuildResultActions): void {
    const progress = new VsCodeRunProgress(resultActions);
    let scope: string | undefined;
    let busy = false;
    let disposed = false;
    let status = "";
    const script = `document.addEventListener("change", event => {
        if (event.target.id === "cache") host.postMessage({ action: event.target.value });
    });`;
    const panel = views.presentationPanel("Sarga Run", render(), [], true, event => {
        if (event.startsWith("step:") || event.startsWith("result")) {
            void progress.select(event, update).catch(showFailure);
            return;
        }
        if (busy) return;
        if (event === "build" && !review.diagnostics.length) void start();
        else if (event === "warm" || (event === "cold" && review.refreshScope)) {
            scope = event === "cold" ? review.refreshScope : undefined;
            progress.reset();
            status = "";
            update();
        }
    }, script);
    const update = () => {
        if (!disposed) views.updatePresentationPanel(panel, "Sarga Run", render(), [], true, script);
    };
    panel.onDidDispose(() => { disposed = true; });

    async function start(): Promise<void> {
        busy = true;
        status = "";
        progress.reset();
        update();
        try {
            progress.complete(await build(scope, event => {
                progress.report(event);
                update();
            }));
        } catch (failure) {
            status = failure instanceof Error ? failure.message : String(failure);
        } finally {
            busy = false;
            update();
        }
    }

    function showFailure(failure: unknown): void {
        status = failure instanceof Error ? failure.message : String(failure);
        update();
    }

    function render(): string {
        const cacheDetail = scope ? cacheSummary(scope) : review.refreshScope
            ? "Sarga reuses current inputs and rebuilds changed inputs."
            : "Cold is unavailable because the selected SDK does not advertise compiler refresh.";
        return `<style>header{display:flex;align-items:center;justify-content:space-between}
article{white-space:pre-wrap;overflow-wrap:anywhere;padding-block:1rem}
select{font:inherit;color:var(--vscode-dropdown-foreground);background:var(--vscode-dropdown-background);
padding:.45rem;border:1px solid var(--vscode-dropdown-border);margin-inline:.5rem}
button:disabled{opacity:.55;cursor:default}[role=status]{color:var(--vscode-errorForeground)}
</style><header><h1>Build</h1><button data-action="build"${busy || review.diagnostics.length ? " disabled" : ""}>${busy ? "Building…" : "Build"}</button></header>
<label>Cache <select id="cache"${busy ? " disabled" : ""}>
<option value="warm"${scope ? "" : " selected"}>${warmCache}</option>
<option value="cold"${review.refreshScope ? "" : " disabled"}${scope ? " selected" : ""}>Cold · Refresh</option>
</select></label><p><small>${escapeHtml(cacheDetail)}</small></p>
<article>${escapeHtml(details)}</article>
${status ? `<p role="status">${escapeHtml(status)}</p>` : ""}
${progress.render()}`;
    }
}
