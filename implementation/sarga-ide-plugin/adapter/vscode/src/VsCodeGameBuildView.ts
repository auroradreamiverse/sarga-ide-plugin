import { warmCache } from "./VsCodeBuildItemReviewView";
import { escapeHtml, type ReadOnlyViews } from "./ReadOnlyViews";
import { VsCodeRunProgress, type BuildResultActions } from "./VsCodeRunProgress";
import type { BuildAction, BuildOutput, OperationProgress } from "./SargaProtocol";

const packageAction = (action: BuildAction) => action.stages.some(stage => stage === "package" || stage === "sign");
const stageLabel = (action: BuildAction) => packageAction(action) ? "Package" : "Build";
const actionKey = (action: BuildAction) => `${stageLabel(action)} · ${action.id}`;
const fields = [
    { label: "Action", value: actionKey },
    { label: "Platform", value: (action: BuildAction) => action.platform },
    { label: "Role", value: (action: BuildAction) => action.roles.join(", ") },
    { label: "Architecture", value: (action: BuildAction) => action.architecture },
    { label: "Variant", value: (action: BuildAction) => action.variant },
    { label: "Profile", value: (action: BuildAction) => action.profile },
    { label: "Toolchain", value: (action: BuildAction) => action.toolchain },
];

export function openGameBuildView(views: ReadOnlyViews, owner: string, offered: readonly BuildAction[],
    refresh: () => Promise<readonly BuildAction[]>,
    build: (action: BuildAction, observe: (event: OperationProgress<BuildOutput>) => void) => Promise<BuildOutput | undefined>,
    resultActions?: BuildResultActions): void {
    const progress = new VsCodeRunProgress(resultActions);
    let actions = offered;
    let selected = offered[0];
    let running = false;
    let message = "";
    const script = `document.addEventListener("change", event => {
        if (event.target.matches("select[data-choice]")) host.postMessage({ action: "select:" + event.target.value });
    });`;
    const panel = views.presentationPanel("Sarga Run", render(), [], true, event => {
        if (event.startsWith("step:") || event.startsWith("result")) {
            void progress.select(event, update).catch(failure => {
                message = failure instanceof Error ? failure.message : String(failure);
                update();
            });
            return;
        }
        if (running) return;
        if (event.startsWith("select:")) {
            const choice = actions[Number(event.slice("select:".length))];
            if (!choice) return;
            selected = choice;
            progress.reset();
            message = "";
            update();
        } else if (event === "build" && selected && !selected.prerequisites.length) {
            void run(selected);
        }
    }, script);
    let disposed = false;
    const update = () => {
        if (!disposed) views.updatePresentationPanel(panel, "Sarga Run", render(), [], true, script);
    };
    panel.onDidDispose(() => { disposed = true; });

    async function run(action: BuildAction): Promise<void> {
        running = true;
        message = "";
        progress.reset();
        update();
        try {
            progress.complete(await build(action, event => {
                progress.report(event);
                if (!disposed) update();
            }));
        } catch (failure) {
            message = failure instanceof Error ? failure.message : String(failure);
            if (/sdk\.build-selection-stale|[A-Z_]*BUILD[A-Z_]*STALE/u.test(message)) {
                try {
                    actions = await refresh();
                    selected = actions.find(next => fields.every(field => field.value(next) === field.value(action))) ?? actions[0];
                    message += "\nReview the current SDK selection before building.";
                } catch (error) {
                    message += "\n" + (error instanceof Error ? error.message : String(error));
                }
            }
        } finally {
            running = false;
            if (!disposed) update();
        }
    }

    function render(): string {
        const action = selected;
        const enabled = !!action && !running && !action.prerequisites.length;
        const heading = `<header class="build-heading"><div><small>${escapeHtml(owner)}</small><h1>Build</h1></div>
<button data-action="build"${enabled ? "" : " disabled"}>${running ? "Building…" : "Build"}</button></header>`;
        if (!action) return heading + "<p>No build action is available for this target.</p>" + problem(message);
        const controls = fields.map((field, index) => {
            const values = new Map<string, number>();
            for (const candidate of actions) {
                if (!fields.slice(0, index).every(previous => previous.value(candidate) === previous.value(action))) continue;
                const value = field.value(candidate);
                if (!values.has(value)) values.set(value, actions.indexOf(candidate));
            }
            return `<label>${field.label}<select data-choice${running ? " disabled" : ""}>${[...values].map(([value, index]) =>
                `<option value="${index}"${field.value(action) === value ? " selected" : ""}>${escapeHtml(value)}</option>`).join("")}</select></label>`;
        }).join("");
        const signed = action.stages.includes("sign") ? "Sign stage · SDK prerequisites below" : "No sign stage declared";
        const inputs = action.native?.inputIds.join(", ") || "No input receipts required";
        const output = packageAction(action) ? "Package" : "SDK build output";
        return `<style>
.build-heading{display:flex;align-items:center;justify-content:space-between;gap:1rem}
.build-heading h1{margin:.45rem 0 .95rem}.build-heading button{background:var(--vscode-button-background);color:var(--vscode-button-foreground);border-radius:3px}
.build-heading button:disabled{opacity:.55;cursor:default}
.build-grid{display:grid;grid-template-columns:repeat(auto-fit,minmax(12rem,1fr));gap:.9rem;max-width:75rem}
.build-grid label{color:var(--vscode-descriptionForeground)}
.build-grid select{display:block;width:100%;margin-top:.35rem;padding:.45rem;color:var(--vscode-dropdown-foreground);background:var(--vscode-dropdown-background);border:1px solid var(--vscode-dropdown-border);font:inherit}
.build-summary{display:grid;grid-template-columns:repeat(auto-fit,minmax(20rem,1fr));gap:.8rem;margin-top:1rem}
.build-summary section{padding:.75rem 1rem;background:var(--vscode-sideBar-background);border:1px solid var(--vscode-panel-border);border-radius:4px;overflow-wrap:anywhere}
.build-summary h2{margin:.2rem 0 .7rem;font-size:1.05rem}
.build-summary dl{display:grid;grid-template-columns:max-content 1fr;gap:.45rem .8rem;margin:0}
.build-summary dd{margin:0}.build-problem{color:var(--vscode-errorForeground);white-space:pre-wrap}
</style>${heading}<section class="build-grid" aria-label="Build selection">${controls}<label>Cache<select disabled><option>${warmCache}</option></select></label></section>
<p><small>Cold is unavailable for SDK-managed builds.</small></p>
<div class="build-summary"><section><h2>Toolchain</h2><dl>
<dt>Engine</dt><dd>${escapeHtml(action.native?.engineBaseline ?? action.toolchain)}</dd>
<dt>Profile</dt><dd>${escapeHtml(action.profile)}</dd><dt>Signing</dt><dd>${escapeHtml(signed)}</dd>
</dl></section><section><h2>Expected output</h2><dl>
<dt>Product</dt><dd>${output}</dd>${packageAction(action) ? "<dt>Package format</dt><dd>Verified on the receipt</dd>" : ""}
<dt>Inputs</dt><dd>${escapeHtml(inputs)}</dd>
<dt>Revision</dt><dd>${escapeHtml(action.inputRevision)}</dd>
</dl></section></div>
${problem([...action.prerequisites.map(issue => issue.message), message].filter(Boolean).join("\n"))}
${progress.render()}`;
    }
}

function problem(text: string): string {
    return text ? `<p class="build-problem" role="status">${escapeHtml(text)}</p>` : "";
}
