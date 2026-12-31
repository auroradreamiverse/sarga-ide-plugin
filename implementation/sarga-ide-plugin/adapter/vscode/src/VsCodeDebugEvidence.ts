import { escapeHtml } from "./ReadOnlyViews";
import type { ArtefactRef, RunRef, RuntimeCapture, RuntimeCaptureOption, RuntimeObservation } from "./SargaProtocol";
import type { RunDebuggerState } from "./VsCodeRunDebugger";

export type DebugEvidenceActions = {
    read(run: RunRef, receipt?: ArtefactRef): Promise<RuntimeObservation>;
    capture(run: RunRef, observation: RuntimeObservation, option: RuntimeCaptureOption): Promise<RuntimeCapture | undefined>;
    open(ref: ArtefactRef): Promise<void>;
};

/** Shows provider-reported facts and saves captures in the originating debugger pane. */
export class VsCodeDebugEvidence {
    private debug?: RunDebuggerState;
    private observation?: RuntimeObservation;
    private receipts: RuntimeCapture[] = [];
    private message = "";
    private visible = false;
    private loading = false;
    private saving = false;
    private request = 0;

    constructor(private readonly actions: DebugEvidenceActions) {}

    accept(debug: RunDebuggerState, render: () => void): void {
        const previous = this.debug;
        if (previous?.session !== debug.session) {
            this.request++;
            this.receipts = [];
            this.observation = undefined;
            this.message = "";
            this.loading = false;
        }
        this.debug = debug;
        if (this.visible && debug.state !== "Disconnected" &&
            (previous?.session !== debug.session || previous.state !== debug.state)) {
            void this.load(render);
        }
    }

    async select(action: string, render: () => void): Promise<void> {
        const debug = this.debug;
        if (!debug) return;
        try {
            if (action === "gameplay") {
                this.visible = true;
                await this.load(render);
            } else if (action.startsWith("capture:") && !this.loading && !this.saving && debug.state !== "Disconnected") {
                const observation = this.observation;
                const option = observation?.captureOptions?.[Number(action.slice("capture:".length))];
                if (!observation || !option || option.state !== "supported" || option.prerequisites.length) return;
                this.saving = true;
                render();
                try {
                    const bound = await this.actions.capture(debug.run, observation, option);
                    if (bound && this.debug?.session === debug.session) this.receipts.push(bound);
                } finally {
                    this.saving = false;
                }
            } else if (action.startsWith("runtime-receipt:")) {
                const capture = this.receipts[Number(action.slice("runtime-receipt:".length))];
                if (!capture) return;
                if (capture.kind === "trace") await this.load(render, capture.artefact);
                else await this.actions.open(capture.artefact);
            }
        } catch (failure) {
            if (this.debug?.session === debug.session) this.message = failure instanceof Error ? failure.message : String(failure);
        } finally {
            render();
        }
    }

    private async load(render: () => void, recorded?: ArtefactRef): Promise<void> {
        const debug = this.debug;
        if (!debug || (!recorded && debug.state === "Disconnected")) return;
        const id = ++this.request;
        this.loading = true;
        this.message = "";
        render();
        try {
            const observation = await this.actions.read(debug.run, recorded);
            if (id === this.request) this.observation = observation;
        } catch (failure) {
            if (id === this.request) this.message = failure instanceof Error ? failure.message : String(failure);
        } finally {
            if (id === this.request) {
                this.loading = false;
                render();
            }
        }
    }

    render(): string {
        const current = this.debug;
        if (!current) return "";
        const observation = this.observation;
        const recorded = observation?.mode === "recorded" || observation?.availability === "retained";
        const active = current.state !== "Disconnected";
        const upper = recorded ? "Recorded" : current.state === "Paused" ? "Paused" : active ? "Live" : "Last observed";
        const controls = `<button data-action="gameplay"${this.loading || !active ? " disabled" : ""}>Gameplay</button>`;
        if (!this.visible) return controls;
        const facts = observation?.gameRecords ?? [];
        return `<section aria-label="Gameplay"><h2>Gameplay</h2>${controls}
${observation ? `<p>${escapeHtml([upper, observation.mode, current.run.role, observation.world, observation.profile].filter(Boolean).join(" · "))}</p>` : ""}
${this.message ? `<p role="status">${escapeHtml(this.message)}</p>` : ""}
${facts.map(record => `<article><h3>${escapeHtml([record.topic, record.entity].filter(Boolean).join(" · "))}</h3>
<dl>${Object.entries(record.values).map(([key, value]) => `<dt>${escapeHtml(key)}</dt><dd>${escapeHtml(value)}</dd>`).join("")}</dl></article>`).join("")}
${observation && !facts.length ? "<p>Sarga reported no gameplay facts at this checkpoint.</p>" : ""}
${active && !recorded ? observation?.captureOptions?.map((option, index) => {
        const prohibited = this.saving || this.loading || option.state !== "supported" || option.prerequisites.length > 0;
        const label = option.id === "unreal-frame" ? "Capture Frame" : option.id;
        return `<button data-action="capture:${index}"${prohibited ? " disabled" : ""} title="${escapeHtml(option.prerequisites.map(issue => issue.message).join(" "))}">${escapeHtml(label)}</button>`;
    }).join("") ?? "" : ""}
${this.receipts.map(({ artefact, kind }, index) => `<button data-action="runtime-receipt:${index}">${escapeHtml(kind === "trace"
        ? "View Recorded Evidence" : `Open ${artefact.format}`)}</button>`).join("")}</section>`;
    }
}
