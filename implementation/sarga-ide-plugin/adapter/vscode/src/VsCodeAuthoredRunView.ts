import { isDeepStrictEqual } from "node:util";
import { buildItemLabels, type BuildItemReview, type BuildItemReviewQuery } from "./BuildHierarchyProtocol";
import type { BuildMeasurementSet } from "./BuildMeasurementProtocol";
import { escapeHtml, type ReadOnlyViews } from "./ReadOnlyViews";

export async function showAuthoredRunReview(views: ReadOnlyViews, query: BuildItemReviewQuery,
    load: (query: BuildItemReviewQuery) => Promise<BuildItemReview>,
    measurements: (binding: BuildItemReview["measurements"][number]) => Promise<BuildMeasurementSet>,
    run: (review: BuildItemReview) => Promise<void>): Promise<void> {
    let review = await load(query);
    let choices = await Promise.all(review.measurements.map(measurements));
    let message = "";
    let busy = false;
    let closed = false;
    const script = `document.addEventListener("change", event => {
        if (event.target.matches("select[data-input]")) {
            host.postMessage({ action: "input:" + event.target.dataset.input + ":" + event.target.value });
        }
    });`;
    const panel = views.presentationPanel("Sarga Run", render(), [], true, event => {
        if (!busy) void select(event);
    }, script);
    panel.onDidDispose(() => { closed = true; });
    const update = () => {
        if (!closed) views.updatePresentationPanel(panel, "Sarga Run", render(), [], true, script);
    };

    async function select(event: string): Promise<void> {
        const measurement = /^input:(\d+):(\d+)$/u.exec(event);
        if (!measurement && event !== "run") return;
        busy = true;
        message = "";
        update();
        try {
            if (measurement) {
                const index = Number(measurement[1]);
                const binding = choices[index]?.variants[Number(measurement[2])]?.binding;
                if (binding) {
                    const inputs = review.measurements.map((prior, position) => position === index ? binding : prior);
                    review = await load({ ...query, measurements: inputs });
                }
            } else if (!review.diagnostics.length) {
                const current = await load(review.query);
                if (!isDeepStrictEqual(review, current)) {
                    choices = await Promise.all(current.measurements.map(measurements));
                    review = current;
                    message = "The authored inputs changed. Review the current selection.";
                } else if (!closed) {
                    await run(current);
                }
            }
        } catch (failure) {
            message = failure instanceof Error ? failure.message : String(failure);
        } finally {
            busy = false;
            update();
        }
    }

    function render(): string {
        const fields = review.measurements.map((binding, index) => {
            const set = choices[index];
            if (!set) return "";
            return `<label>${escapeHtml(binding.query.itemSelector + " · " + set.title)}
<select data-input="${index}"${busy ? " disabled" : ""}>${set.variants.map((variant, option) =>
                `<option value="${option}"${isDeepStrictEqual(binding, variant.binding) ? " selected" : ""}>${escapeHtml(variant.label)}</option>`).join("")}</select>
<small>${escapeHtml(binding.variant + " · " + binding.digest.digest)}</small></label>`;
        }).join("");
        const placement = review.placement;
        const identity = placement ? `${placement.pipeline.selector} › ${placement.stage.id}` : review.item.selector;
        const detail = [
            `Target · ${query.target.module} · ${query.target.target}`,
            `Source · ${review.source.uri} · ${review.source.contentDigest}`,
            placement && `Pipeline source · ${placement.source.uri} · ${placement.source.contentDigest}`,
            placement?.stage.dependencies.length && `Predecessor stages · ${placement.stage.dependencies.join(", ")}`,
        ].filter((line): line is string => typeof line === "string");
        const problems = [...review.diagnostics.map(item => item.message), message].filter(Boolean);
        return `<style>
header{display:flex;align-items:center;justify-content:space-between}
article{overflow-wrap:anywhere;padding-block:1rem}
label{display:block;margin:.7rem 0}label small{display:block;margin-bottom:.6rem;overflow-wrap:anywhere}
select{font:inherit;margin-inline:.5rem;padding:.35rem;color:var(--vscode-dropdown-foreground);background:var(--vscode-dropdown-background);
border:1px solid var(--vscode-dropdown-border)}button:disabled{opacity:.55}[role=status]{color:var(--vscode-errorForeground)}
</style><header><div><small>${escapeHtml(buildItemLabels[review.item.kind] + " · " + identity)}</small><h1>Run</h1></div>
<button data-action="run"${busy || review.diagnostics.length ? " disabled" : ""}>Run</button></header>
${fields ? `<section><h2>Measurement inputs</h2>${fields}</section>` : ""}
<article aria-label="Run inputs">${detail.map(line => `<p>${escapeHtml(line)}</p>`).join("")}</article>
${problems.length ? `<section role="status">${problems.map(line => `<p>${escapeHtml(line)}</p>`).join("")}</section>` : ""}`;
    }
}
