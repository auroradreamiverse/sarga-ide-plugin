type ScaffoldFormCatalogue = import("../SargaProtocol").ScaffoldProjectCatalogue;
type ScaffoldFormLayout = import("../SargaProtocol").ScaffoldLayoutOption;
type ScaffoldFormMessage = import("../ScaffoldFormProtocol").ScaffoldFormUpdate;
type ScaffoldFormRequest = import("../ScaffoldFormProtocol").ScaffoldFormEvent;

(() => {
    const get = <T extends HTMLElement>(id: string) => document.getElementById(id) as T;
    const root = document.querySelector("main");
    const data = root?.dataset.catalogue;
    if (!data) return;
    const catalogue = JSON.parse(data) as ScaffoldFormCatalogue;
    const host = acquireVsCodeApi<ScaffoldFormRequest>();
    const types = get<HTMLSelectElement>("type");
    const layouts = get<HTMLSelectElement>("layout");
    const syntax = get<HTMLSelectElement>("syntax");
    const location = get<HTMLInputElement>("location");
    const name = get<HTMLInputElement>("name");
    const profiles = get<HTMLSelectElement>("profile");
    const folders = get<HTMLDivElement>("folders");
    const problem = get<HTMLParagraphElement>("problem");
    const details = get<HTMLFormElement>("details");
    const review = get<HTMLElement>("review-panel");
    const reviewTab = get<HTMLButtonElement>("review-tab");
    const button = get<HTMLButtonElement>("review");
    const create = get<HTMLButtonElement>("create");
    const back = get<HTMLButtonElement>("back");
    const detailsTab = get<HTMLButtonElement>("details-tab");
    const status = get<HTMLParagraphElement>("created-status");
    const selectedFolders = new Map<string, string>();
    const selectedLayout = new Map<string, string>();
    const selectedProfiles = new Map<string, string>();
    let sequence = 0;
    let hasReview = false;

    const type = () => catalogue.projectTypes.find(option => option.id === types.value);
    const layout = () => type()?.layouts.find(option => option.id === layouts.value);
    function options(control: HTMLSelectElement, rows: readonly { label: string; id: string }[], selected?: string): void {
        control.replaceChildren(...rows.map(option => new Option(option.label, option.id)));
        if (selected && rows.some(option => option.id === selected)) control.value = selected;
    }

    function updateLayouts(): void {
        const choices = type()?.layouts ?? [];
        options(layouts, choices, selectedLayout.get(types.value));
        get("layout-field").hidden = choices.length <= 1;
        updateFields();
    }

    function updateFields(): void {
        const current = layout();
        if (!current) return;
        const previous = syntax.value;
        options(syntax, current.dialects.map(id => ({ id, label: id === "kotlin" ? "Kotlin" : "Java" })), previous);
        const profile = selectedProfiles.get(current.id);
        options(profiles, current.profiles, profile);
        get("profile-field").hidden = !current.profiles.length;
        updateFolders(current);
    }

    function updateFolders(current: ScaffoldFormLayout): void {
        const fields = current.folderFields.filter(field => !field.dialects.length || field.dialects.some(id => id === syntax.value));
        folders.replaceChildren(...fields.map(field => {
            const label = document.createElement("label");
            const text = document.createElement("span");
            text.textContent = field.label;
            const input = document.createElement("input");
            input.dataset.field = field.id;
            input.required = true;
            input.value = selectedFolders.get(field.id) ?? field.suggestedName;
            input.addEventListener("input", () => { selectedFolders.set(field.id, input.value); });
            label.append(text, input);
            return label;
        }));
    }

    function showReview(show: boolean): void {
        details.hidden = show;
        review.hidden = !show;
        get("details-tab").setAttribute("aria-selected", String(!show));
        reviewTab.setAttribute("aria-selected", String(show));
    }

    function invalidate(): void {
        sequence++;
        hasReview = false;
        reviewTab.disabled = true;
        button.disabled = false;
        create.disabled = true;
        status.hidden = true;
        problem.hidden = true;
        showReview(false);
        host.postMessage({ type: "invalidate" });
    }

    options(types, catalogue.projectTypes);
    location.value = root?.dataset.location ?? "";
    updateLayouts();
    types.addEventListener("change", updateLayouts);
    layouts.addEventListener("change", () => {
        selectedLayout.set(types.value, layouts.value);
        updateFields();
    });
    syntax.addEventListener("change", () => { const current = layout(); if (current) updateFolders(current); });
    profiles.addEventListener("change", () => { const current = layout(); if (current) selectedProfiles.set(current.id, profiles.value); });
    details.addEventListener("input", invalidate);
    details.addEventListener("change", invalidate);
    get("browse").addEventListener("click", () => host.postMessage({ type: "chooseLocation" }));
    get("details-tab").addEventListener("click", () => showReview(false));
    back.addEventListener("click", () => showReview(false));
    create.addEventListener("click", () => {
        if (!hasReview) return;
        create.disabled = true;
        back.disabled = true;
        detailsTab.disabled = true;
        host.postMessage({ type: "create", request: sequence });
    });
    reviewTab.addEventListener("click", () => { if (hasReview) showReview(true); });
    details.addEventListener("submit", event => {
        event.preventDefault();
        if (!details.reportValidity()) return;
        const folderNames = Object.fromEntries(Array.from(folders.querySelectorAll("input"), input => [input.dataset.field!, input.value]));
        const current = layout();
        const dialect = syntax.value;
        if (!current || (dialect !== "kotlin" && dialect !== "java")) return;
        problem.hidden = true;
        button.disabled = true;
        host.postMessage({ type: "review", request: ++sequence, selection: {
            catalogueRevision: catalogue.revision, typeId: types.value, layoutId: current.id,
            projectName: name.value, dialect, folderNames, profileId: profiles.value || undefined,
        } });
    });

    window.addEventListener("message", (event: MessageEvent<ScaffoldFormMessage>) => {
        const update = event.data;
        if (update.type === "location") {
            location.value = update.path;
            invalidate();
        } else if (update.request === sequence) {
            button.disabled = false;
            back.disabled = false;
            detailsTab.disabled = false;
            if (update.type === "created") {
                status.textContent = `Created ${update.path}.`;
                status.hidden = false;
                return;
            }
            if (update.type === "failure") {
                showReview(false);
                hasReview = false;
                reviewTab.disabled = true;
                problem.textContent = update.message;
                problem.hidden = false;
                return;
            }
            const { plan } = update;
            hasReview = true;
            reviewTab.disabled = false;
            create.disabled = false;
            status.hidden = true;
            get("destination").textContent = update.path;
            get("review-syntax").textContent = plan.selection.dialect === "kotlin" ? "Kotlin" : "Java";
            const rows = [
                ...plan.directories.map(path => ["Folder", path]),
                ...plan.files.map(path => ["Create", path]),
                ...plan.modules.map(module => ["Register", module.targetId ?? module.id]),
            ];
            get("changes").replaceChildren(...rows.map(cells => {
                const row = document.createElement("tr");
                for (const value of cells) {
                    const cell = document.createElement("td");
                    cell.textContent = value;
                    row.append(cell);
                }
                return row;
            }));
            showReview(true);
        }
    });
})();
