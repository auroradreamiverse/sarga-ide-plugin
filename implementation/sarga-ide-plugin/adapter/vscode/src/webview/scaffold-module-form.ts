(() => {
    const parent = document.querySelector<HTMLSelectElement>("#module-parent");
    const name = document.querySelector<HTMLInputElement>("#module-name");
    const destination = document.querySelector<HTMLOutputElement>("#module-destination");
    const error = document.querySelector<HTMLParagraphElement>("#module-error");
    if (!parent || !name || !destination || !error) return;
    const host = acquireVsCodeApi<{ readonly type: "cancel" }>();

    const showDestination = (): void => {
        const entry = parent.selectedOptions[0];
        const invalid = !!name.value && !/^[a-zA-Z0-9][a-zA-Z0-9_-]*$/u.test(name.value);
        error.textContent = invalid ? "Use letters, numbers, hyphens, or underscores in the module name." : "";
        error.hidden = !invalid;
        destination.value = entry && name.value && !invalid ? [entry.dataset.directory, name.value].filter(Boolean).join("/") : "";
    };
    parent.addEventListener("change", showDestination);
    name.addEventListener("input", showDestination);
    document.querySelector("#cancel")?.addEventListener("click", () => host.postMessage({ type: "cancel" }));
    showDestination();
})();
