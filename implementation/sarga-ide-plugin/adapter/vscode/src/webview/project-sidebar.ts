type ProjectSidebarRow = import("../ProjectSidebarProtocol").SidebarRow;
type ProjectSidebarUpdate = import("../ProjectSidebarProtocol").SidebarUpdate;
type ProjectSidebarEvent = import("../ProjectSidebarProtocol").SidebarEvent;
type ProjectSidebarContext = import("../ProjectSidebarProtocol").SidebarContext;

declare function acquireVsCodeApi<T>(): { postMessage(message: T): void };

(() => {
    const projects = document.querySelector<HTMLSelectElement>("#projects");
    const newModule = document.querySelector<HTMLButtonElement>("#new-module");
    const tree = document.querySelector<HTMLUListElement>("#items");
    const empty = document.querySelector<HTMLParagraphElement>("#empty");
    if (!projects || !newModule || !tree || !empty) return;
    const host = acquireVsCodeApi<ProjectSidebarEvent>();
    const branches = new Map<string, { row: HTMLDivElement; group: HTMLUListElement; depth: number }>();
    const expanded = new Map<string, boolean>();
    let revision = 0;
    let root: string | undefined;
    let focused: string | undefined;
    let restoreFocus: string | undefined;

    function select(row: HTMLDivElement, moveFocus: boolean): void {
        const previous = tree!.querySelector<HTMLDivElement>('[role="treeitem"][tabindex="0"]');
        if (previous) {
            previous.tabIndex = -1;
            previous.setAttribute("aria-selected", "false");
        }
        row.tabIndex = 0;
        row.setAttribute("aria-selected", "true");
        focused = row.dataset.id;
        if (moveFocus) row.focus();
    }

    function expand(id: string, value: boolean): void {
        const branch = branches.get(id);
        if (!branch) return;
        expanded.set(id, value);
        branch.row.setAttribute("aria-expanded", String(value));
        const icon = branch.row.querySelector(".disclosure");
        if (icon) icon.className = `codicon disclosure codicon-chevron-${value ? "down" : "right"}`;
        branch.group.hidden = !value;
        if (!value) return;
        for (const [child, nested] of branches) {
            if (child === id || branch.group.contains(nested.row)) load(child, nested);
        }
    }

    function load(id: string, branch: { row: HTMLDivElement; group: HTMLUListElement }): void {
        if (branch.row.getAttribute("aria-expanded") === "true" && !branch.row.closest("[hidden]") &&
            !branch.group.childElementCount) host.postMessage({ type: "expand", revision, id });
    }

    function clearRows(group: HTMLUListElement): void {
        if (group.contains(document.activeElement)) restoreFocus = focused;
        for (const [id, branch] of branches) {
            if (!group.contains(branch.row)) continue;
            if (branch.row.dataset.paged === "true") expanded.delete(id);
            branches.delete(id);
        }
        group.replaceChildren();
    }

    function updateChoices(choices: Extract<ProjectSidebarUpdate, { type: "choices" }>["choices"]): void {
        const labels = new Map<string, number>();
        for (const choice of choices) labels.set(choice.label, (labels.get(choice.label) ?? 0) + 1);
        projects!.replaceChildren(...choices.map(({ label, path, root: value }) => {
            const option = new Option((labels.get(label) ?? 0) > 1 ? `${label} · ${path}` : label, value);
            option.title = path;
            return option;
        }));
        projects!.value = root ?? "";
        projects!.disabled = choices.length === 0;

    }

    function icon(name?: string): HTMLSpanElement {
        const element = document.createElement("span");
        element.setAttribute("aria-hidden", "true");
        element.className = name ? `codicon codicon-${name}` : "codicon";
        return element;
    }

    function context(element: HTMLElement, id: string | undefined, actionable: boolean,
        actions: readonly string[] = [], blocked: readonly string[] = []): void {
        const value: ProjectSidebarContext = { sargaRow: id, sargaRevision: revision, sargaActionable: actionable && !actions.length };
        const items = Object.fromEntries(actions.map(action => [`sargaItem.${action}`, true]));
        const unavailable = Object.fromEntries(blocked.map(action => [`sargaBlocked.${action}`, true]));
        element.dataset.vscodeContext = JSON.stringify({ ...value, ...items, ...unavailable, preventDefaultContextMenuItems: true });
    }

    function populate(parent: HTMLUListElement, rows: readonly ProjectSidebarRow[], depth: number): void {
        for (const model of rows) {
            const item = document.createElement("li");
            item.setAttribute("role", "none");
            const row = document.createElement("div");
            row.className = "tree-row";
            row.dataset.id = model.id;
            row.dataset.openable = String(model.openable);
            if (model.paged) row.dataset.paged = "true";
            row.style.setProperty("--depth", String(depth));
            row.title = model.tooltip ?? model.label;
            row.setAttribute("role", "treeitem");
            row.setAttribute("aria-level", String(depth + 1));
            row.setAttribute("aria-selected", "false");
            row.tabIndex = -1;
            context(row, model.id, model.actionable, model.actions, model.blockedActions);
            const disclosure = icon();
            disclosure.classList.add("disclosure");
            const label = document.createElement("span");
            label.className = "summary";
            label.textContent = model.label;
            row.append(disclosure);
            if (model.icon) row.append(icon(model.icon));
            row.append(label);
            if (model.description) {
                const description = document.createElement("small");
                description.textContent = model.description;
                row.append(description);
            }
            item.append(row);
            parent.append(item);
            if (model.expandable) {
                const group = document.createElement("ul");
                group.setAttribute("role", "group");
                item.append(group);
                branches.set(model.id, { row, group, depth: depth + 1 });
                expand(model.id, expanded.get(model.id) ?? model.expanded);
            }
        }
        const desired = Array.from(parent.children).map(item => item.firstElementChild as HTMLDivElement)
            .find(row => row?.dataset.id === (restoreFocus ?? focused));
        if (desired) {
            select(desired, desired.dataset.id === restoreFocus);
            restoreFocus = undefined;
        }
        else if (!tree!.querySelector('[role="treeitem"][tabindex="0"]') && parent === tree) {
            const first = tree.firstElementChild?.firstElementChild as HTMLDivElement | undefined;
            if (first) select(first, false);
        }
    }

    function activate(row: HTMLDivElement, disclosure = false): void {
        const id = row.dataset.id;
        if (!id) return;
        if (!disclosure && row.dataset.openable === "true") host.postMessage({ type: "open", revision, id });
        else if (branches.has(id)) expand(id, row.getAttribute("aria-expanded") !== "true");
    }

    projects.addEventListener("change", () => {
        newModule.disabled = true;
        host.postMessage({ type: "select", revision, root: projects.value });
    });
    newModule.addEventListener("click", () => {
        if (root) host.postMessage({ type: "newModule", revision, root });
    });
    tree.addEventListener("click", event => {
        const target = event.target as HTMLElement;
        const row = target.closest<HTMLDivElement>('[role="treeitem"]');
        if (!row) return;
        select(row, true);
        activate(row, target.classList.contains("disclosure"));
    });
    tree.addEventListener("contextmenu", event => {
        const row = (event.target as HTMLElement).closest<HTMLDivElement>('[role="treeitem"]');
        if (row) select(row, true);
    });
    tree.addEventListener("keydown", event => {
        const row = (event.target as HTMLElement).closest<HTMLDivElement>('[role="treeitem"]');
        if (!row?.dataset.id) return;
        const visible = Array.from(tree.querySelectorAll<HTMLDivElement>('[role="treeitem"]')).filter(item => !item.closest("[hidden]"));
        let next: HTMLDivElement | undefined;
        switch (event.key) {
            case "ArrowUp": next = visible[visible.indexOf(row) - 1]; break;
            case "ArrowDown": next = visible[visible.indexOf(row) + 1]; break;
            case "Home": next = visible[0]; break;
            case "End": next = visible.at(-1); break;
            case "ArrowRight":
                if (row.getAttribute("aria-expanded") === "false") expand(row.dataset.id, true);
                else if (row.getAttribute("aria-expanded") === "true") {
                    next = branches.get(row.dataset.id)?.group.querySelector<HTMLDivElement>('[role="treeitem"]') ?? undefined;
                }
                break;
            case "ArrowLeft":
                if (row.getAttribute("aria-expanded") === "true") expand(row.dataset.id, false);
                else next = row.closest("ul")?.previousElementSibling as HTMLDivElement | undefined;
                break;
            case "Enter":
            case " ": activate(row); break;
            default: return;
        }
        if (next) select(next, true);
        event.preventDefault();
    });

    let reveal: { path: readonly string[]; select: boolean } | undefined;

    function advanceReveal(): void {
        if (!reveal) return;
        const { path, select: choose } = reveal;
        const next = path.findIndex(id => !branches.has(id));
        if (next > 0) expand(path[next - 1]!, true);
        else if (next === -1) {
            reveal = undefined;
            const id = path.at(-1);
            if (!id) return;
            if (choose) {
                const row = branches.get(id)?.row;
                if (row) {
                    select(row, false);
                    row.scrollIntoView?.({ block: "nearest" });
                }
            } else {
                expand(id, true);
            }
        }
    }

    window.addEventListener("message", (event: MessageEvent<ProjectSidebarUpdate>) => {
        const update = event.data;
        if (update.type === "project") {
            if (update.revision < revision) return;
            if (root !== update.root) {
                focused = undefined;
                restoreFocus = undefined;
                expanded.clear();
                reveal = undefined;
            }
            revision = update.revision;
            root = update.root;
            updateChoices(update.choices);
            newModule.disabled = !update.canAddModule;
            context(projects, update.project, !!update.project, update.projectActions);
            empty.hidden = !!root;
            clearRows(tree);
            populate(tree, update.rows, 0);
            advanceReveal();
        } else if (update.revision === revision) {
            if (update.type === "reveal") {
                reveal = update;
                advanceReveal();
            }
            else if (update.type === "choices") updateChoices(update.choices);
            else if (update.type === "collapse") {
                for (const id of branches.keys()) expand(id, false);
            } else {
                const branch = branches.get(update.id);
                if (branch) {
                    clearRows(branch.group);
                    if (update.type === "invalidate") load(update.id, branch);
                    else populate(branch.group, update.rows, branch.depth);
                    advanceReveal();
                }
            }
        }
    });
    host.postMessage({ type: "ready" });
})();
