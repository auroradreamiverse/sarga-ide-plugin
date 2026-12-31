import type { CancellationToken } from "vscode";
import type { SourceSpan } from "./ActionContextProtocol";
import type { ArtefactSummary, Diagnostic, Page, TargetRef, WorkspaceRef } from "./SargaProtocol";
import type { SargaRequests } from "./SargaRequests";

export interface ArtefactQuery {
    readonly target: TargetRef;
    readonly format?: string;
    readonly source?: SourceSpan;
    readonly cursor?: string;
    readonly producer?: string;
    readonly operationId?: string;
    readonly producerId?: string;
    readonly stageId?: string;
    readonly variantId?: string;
    readonly toolchainId?: string;
    readonly limit?: number;
    readonly selection?: {
        readonly pipelineRef?: string;
        readonly graphRevision?: string;
        readonly entryId?: string;
        readonly sourceSelector?: string;
    };
}

interface ProjectResultPage extends Page<ArtefactSummary> {
    readonly targetDiagnostics: readonly {
        readonly target: TargetRef;
        readonly diagnostics: readonly Diagnostic[];
    }[];
}

export async function readSavedArtefacts(
    requests: Pick<SargaRequests, "read">, target: TargetRef, format?: string,
): Promise<ArtefactSummary[]> {
    return readScopedArtefacts(requests, { target, format });
}

export function readScopedArtefacts(requests: Pick<SargaRequests, "read">, query: ArtefactQuery): Promise<ArtefactSummary[]> {
    return readPages(cursor => requests.read<Page<ArtefactSummary>>("sarga/artefacts/list", { ...query, cursor }), query.cursor);
}

export async function readProjectArtefacts(requests: Pick<SargaRequests, "read">,
    workspace: WorkspaceRef, token?: CancellationToken): Promise<{ receipts: ArtefactSummary[]; diagnostics: string[] }> {
    const diagnostics = new Set<string>();
    const receipts = await readPages(async cursor => {
        const page = await requests.read<ProjectResultPage>("sarga/artefacts/projectResults", { workspace, cursor }, token);
        for (const issue of page.targetDiagnostics) {
            for (const diagnostic of issue.diagnostics) {
                diagnostics.add(`${issue.target.module} · ${issue.target.target} · ${diagnostic.code}: ${diagnostic.message}`);
            }
        }
        return page;
    });
    return { receipts, diagnostics: [...diagnostics] };
}

async function readPages(read: (cursor: string | undefined) => Promise<Page<ArtefactSummary>>,
    cursor?: string): Promise<ArtefactSummary[]> {
    const receipts: ArtefactSummary[] = [];
    const seen = new Set<string>();
    let revision: string | undefined;
    if (cursor) seen.add(cursor);
    do {
        const page = await read(cursor);
        revision ??= page.revision;
        if (page.revision !== revision) throw new Error("The Sarga receipt inventory changed. Open the selection again.");
        receipts.push(...page.items);
        cursor = page.next;
        if (cursor && seen.has(cursor)) throw new Error("The SDK returned the same artefact page twice.");
        if (cursor) seen.add(cursor);
    } while (cursor);
    return receipts;
}
