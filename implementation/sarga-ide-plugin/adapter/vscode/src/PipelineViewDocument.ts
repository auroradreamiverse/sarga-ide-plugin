export function pipelineDocument(nonce: string): string {
    return `<!doctype html><html lang="en"><head><meta charset="utf-8">
<meta http-equiv="Content-Security-Policy" content="default-src 'none'; script-src 'nonce-${nonce}'; style-src 'nonce-${nonce}'">
<meta name="viewport" content="width=device-width, initial-scale=1"><title>Sarga Pipelines</title>
<style nonce="${nonce}">
body{color:var(--vscode-editor-foreground);background:var(--vscode-editor-background);font-family:var(--vscode-font-family);padding:16px}
button{color:var(--vscode-button-foreground);background:var(--vscode-button-background);border:1px solid transparent;padding:4px 8px}
a{color:var(--vscode-textLink-foreground)}:focus-visible{outline:2px solid var(--vscode-focusBorder);outline-offset:2px}
article,td,th{padding:5px;border:1px solid var(--vscode-panel-border);text-align:left}table{border-collapse:collapse;width:100%}
#controls{display:flex;flex-wrap:wrap;gap:8px}article+article{margin-top:8px}button:disabled{opacity:.55}
#legend{display:flex;gap:10px;flex-wrap:wrap;padding:0;list-style:none}th[scope=row] button{color:inherit;background:transparent;text-align:left}
.state-icon{margin-right:5px}.waiting{color:var(--vscode-descriptionForeground)}.running{color:var(--vscode-charts-blue,var(--vscode-progressBar-background))}
.succeeded{color:var(--vscode-charts-green,var(--vscode-testing-iconPassed))}.reused{color:var(--vscode-charts-purple,var(--vscode-symbolIcon-methodForeground))}
.failed{color:var(--vscode-editorError-foreground)}.blocked{color:var(--vscode-editorWarning-foreground)}.cancelled{color:var(--vscode-descriptionForeground)}
tr[aria-current=true]{outline:1px solid var(--vscode-focusBorder);outline-offset:-1px}
@media (forced-colors:active){.state-icon{color:CanvasText}tr[aria-current=true],:focus-visible{outline-color:Highlight}}
</style></head><body><main><h1 id="name"></h1><p id="selector"></p><nav id="controls" aria-label="Pipeline actions"><button data-action="run">Run</button>
<button data-action="cancel" hidden>Cancel</button><button data-action="attach">Attach to Run</button>
<button data-action="detach" hidden>Detach</button><button data-action="source">Open YAML</button></nav>
<p id="status" role="status" aria-live="polite"></p><section id="authored" aria-label="Authored preview"></section>
<section id="runtime" hidden><h2>Run stages</h2><ul id="legend" aria-label="Stage status legend"></ul>
<table><thead><tr><th>Stage</th><th>Status</th><th>Elapsed</th><th>Progress</th></tr></thead><tbody id="steps"></tbody></table>
<div id="step-details" aria-label="Selected stage details"></div></section><section id="outputs" hidden><h2>Run results</h2><ul id="paths"></ul>
<button data-action="log">Open log</button></section></main><script nonce="${nonce}">
const vscode = acquireVsCodeApi(), nonce = ${JSON.stringify(nonce)};
const el = id => document.getElementById(id);
const button = name => document.querySelector('[data-action="'+name+'"]');
const legend = {
    waiting:['○','Waiting','Waiting for the stage to start'], running:['▶','Running','Running'],
    succeeded:['✓','Succeeded','Succeeded'], reused:['↶','Reused','Reused cached output'],
    failed:['×','Failed','Failed'], blocked:['🔒︎','Blocked','Blocked by a dependency'],
    cancelled:['■','Cancelled','Cancelled']
};
for (const [state,[glyph,label]] of Object.entries(legend)) {
    const item = document.createElement('li'), icon = document.createElement('span');
    icon.className = 'state-icon '+state; icon.textContent = glyph; icon.setAttribute('aria-hidden','true');
    item.append(icon,label); el('legend').append(item);
}
let key, outputKey, runKey, graph, selectedStage;
const rows = new Map();
function showStage(id) {
    selectedStage = id;
    for (const [key,t] of rows) t.row.setAttribute('aria-current',key===id ? 'true' : 'false');
    const stage = graph?.stages.find(item=>item.declaration.id===id);
    if (!stage) { el('step-details').textContent=''; return; }
    const {declaration: step,update} = stage;
    const entries = [step.label, step.owner, step.aggregate ? 'Aggregate' : '', step.parentId && 'Parent: '+step.parentId,
        ...(step.dependencies ?? []).map(parent=>parent+' → '+step.id), update?.detail].filter(Boolean);
    el('step-details').textContent = entries.join(' · ');
}
document.addEventListener('click', event => {
    const stage = event.target.closest('button[data-stage]');
    if (stage) { showStage(stage.dataset.stage); return; }
    const control = event.target.closest('button[data-action]');
    if (control) vscode.postMessage({nonce, action:control.dataset.action, index:Number(control.dataset.index)});
});
window.addEventListener('message', event => {
    const data = event.data;
    if (data?.nonce !== nonce) return;
    if (key !== data.key) { key = data.key; el('authored').innerHTML = data.authored; }
    el('name').textContent = data.name ?? '';
    el('selector').textContent = data.selector ?? '';
    button('run').disabled = data.running;
    button('cancel').hidden = !data.running;
    button('attach').disabled = data.observing;
    button('detach').hidden = !data.observing;
    el('status').textContent = [data.runStatus, data.observerStatus].filter(Boolean).join(' · ');
    graph = data.graph;
    if (runKey !== graph?.runId) { runKey = graph?.runId; selectedStage = undefined; el('steps').replaceChildren(); rows.clear(); }
    el('runtime').hidden = !graph;
    const active = new Set((graph?.stages ?? []).map(stage => stage.declaration.id));
    for (const [id,item] of rows) if (!active.has(id)) { item.row.remove(); rows.delete(id); }
    for (const stage of graph?.stages ?? []) {
        const id = stage.declaration.id;
        let item = rows.get(id);
        if (!item) {
            const row = el('steps').insertRow(), nameCell = document.createElement('th');
            nameCell.scope = 'row'; row.append(nameCell);
            const name = document.createElement('button'); name.dataset.stage = id; nameCell.append(name);
            const status = row.insertCell(), icon = document.createElement('span'), statusText = document.createElement('span');
            icon.setAttribute('aria-hidden','true'); status.append(icon,statusText); row.insertCell(); row.insertCell();
            item = {row,name,icon,statusText}; rows.set(id,item);
        }
        const label = stage.declaration.label, state = stage.update?.state.toLowerCase() ?? 'waiting';
        const [glyph,text,description] = legend[state] ?? legend.waiting;
        item.name.textContent = label; item.name.setAttribute('aria-label',label+' · '+description);
        item.icon.className = 'state-icon '+state; item.icon.textContent = glyph; item.statusText.textContent = text;
        const value = stage.update?.elapsedMillis;
        item.row.cells[2].textContent = value === undefined ? '' : (value/1000).toFixed(2)+' s';
        const counts = stage.update?.progress;
        item.row.cells[3].textContent = counts?.completed === undefined ? ''
            : counts.completed+(counts.total === undefined ? '' : ' / '+counts.total)+(counts.unit ? ' '+counts.unit : '');
    }
    showStage(active.has(selectedStage) ? selectedStage : graph?.stages[0]?.declaration.id);
    const next = JSON.stringify(data.outcome ?? null);
    if (outputKey !== next) {
        outputKey = next;
        el('outputs').hidden = !data.outcome;
        el('paths').replaceChildren();
        (data.outcome?.outputPaths ?? []).forEach((path,index) => {
            const item = document.createElement('li'), open = document.createElement('button');
            open.textContent = path; open.dataset.action = 'result'; open.dataset.index = String(index);
            item.append(open); el('paths').append(item);
        });
    }
});
vscode.postMessage({nonce, action:'ready'});
</script></body></html>`;
}
