type ModuleFormHostRequest = import("../ScaffoldModuleFormProtocol").ModuleFormRequest;
type ModuleFormHostUpdate = import("../ScaffoldModuleFormProtocol").ModuleFormUpdate;

(() => {
    const parent = document.querySelector<HTMLSelectElement>("#module-parent");
    const name = document.querySelector<HTMLInputElement>("#module-name");
    const layout = document.querySelector<HTMLSelectElement>("#module-layout");
    const destination = document.querySelector<HTMLOutputElement>("#module-destination");
    const error = document.querySelector<HTMLParagraphElement>("#module-error");
    const details = document.querySelector<HTMLElement>("#module-details");
    const review = document.querySelector<HTMLElement>("#module-review");
    const reviewTab = document.querySelector<HTMLButtonElement>("#review-tab");
    const reviewFiles = document.querySelector<HTMLButtonElement>("#review-files");
    const create = document.querySelector<HTMLButtonElement>("#create-module");
    const back = document.querySelector<HTMLButtonElement>("#review-back");
    const detailsTab = document.querySelector<HTMLButtonElement>("#details-tab");
    if (!parent || !name || !layout || !destination || !error || !details || !review ||
        !reviewTab || !reviewFiles || !create || !back || !detailsTab) return;
    const host = acquireVsCodeApi<ModuleFormHostRequest>();
    let request = 0;

    function showReview(show: boolean): void {
        details!.hidden = show;
        review!.hidden = !show;
        reviewTab!.setAttribute("aria-selected", String(show));
        document.querySelector("#details-tab")?.setAttribute("aria-selected", String(!show));
        reviewFiles!.hidden = show;
        for (const id of ["cancel", "review-back", "create-module"]) {
            const button = document.getElementById(id);
            if (button) button.hidden = id === "cancel" ? show : !show;
        }
    }

    const showDestination = (): void => {
        const entry = parent.selectedOptions[0];
        const invalid = !!name.value && !/^[a-zA-Z0-9][a-zA-Z0-9_-]*$/u.test(name.value);
        error.textContent = invalid ? "Use letters, numbers, hyphens, or underscores in the module name." : "";
        error.hidden = !invalid;
        destination.value = entry && name.value && !invalid ? [entry.dataset.directory, name.value].filter(Boolean).join("/") : "";
        reviewFiles.disabled = !destination.value || !layout.value;
    };

    const invalidate = (): void => {
        request++;
        reviewTab.disabled = true;
        create.disabled = true;
        host.postMessage({ type: "invalidate" });
        showDestination();
    };
    parent.addEventListener("change", invalidate);
    layout.addEventListener("change", invalidate);
    name.addEventListener("input", invalidate);
    document.querySelector("#cancel")?.addEventListener("click", () => host.postMessage({ type: "cancel" }));
    detailsTab.addEventListener("click", () => showReview(false));
    back.addEventListener("click", () => showReview(false));
    create.addEventListener("click", () => {
        create.disabled = back.disabled = detailsTab.disabled = true;
        host.postMessage({ type: "create", request });
    });
    reviewTab.addEventListener("click", () => showReview(true));
    reviewFiles.addEventListener("click", () => {
        error.hidden = true;
        reviewFiles.disabled = true;
        host.postMessage({ type: "review", request: ++request, parentId: parent.value, layoutId: layout.value, name: name.value });
    });

    window.addEventListener("message", (event: MessageEvent<ModuleFormHostUpdate>) => {
        const reply = event.data;
        if (reply.request !== request) return;
        reviewFiles.disabled = false;
        back.disabled = detailsTab.disabled = false;
        if (reply.type === "problem") {
            reviewTab.disabled = true;
            error.textContent = reply.message;
            error.hidden = false;
            showReview(false);
            return;
        }
        const { plan } = reply;
        const set = (id: string, value: string) => {
            const entry = document.getElementById(id);
            if (entry) entry.textContent = value;
        };
        set("review-parent", plan.selection.parent.id === ":" ? "Project root" : plan.selection.parent.id);
        set("review-starter", layout.selectedOptions[0]?.textContent ?? plan.selection.layoutId);
        set("review-name", plan.selection.name);
        set("review-gradle-path", plan.module.id);
        const row = (kind: string, path: string, title?: string) => {
            const item = document.createElement("tr");
            if (title) item.title = title;
            for (const text of [kind, path]) {
                const cell = document.createElement("td");
                cell.textContent = text;
                item.append(cell);
            }
            return item;
        };
        const changeRows = plan.files.map(file => row(file.before ? "Update" : "Create", file.relativePath,
            file.before ? `Before ${file.before.algorithm} ${file.before.digest}\nAfter ${file.after.algorithm} ${file.after.digest}`
                : `After ${file.after.algorithm} ${file.after.digest}`));
        const directories = plan.directories.map(path => row("Folder", path));
        const targets = plan.module.targetId ? [row("Register", plan.module.targetId)] : [];
        document.querySelector("#module-changes")?.replaceChildren(...changeRows, ...directories, ...targets);
        reviewTab.disabled = create.disabled = false;
        showReview(true);
    });
    showDestination();
})();
