import type { ArtefactSummary, Page, TargetRef } from "./SargaProtocol";
import type { SargaRequests } from "./SargaRequests";

export async function readSavedArtefacts(
    requests: Pick<SargaRequests, "read">, target: TargetRef, format?: string,
): Promise<ArtefactSummary[]> {
    const receipts: ArtefactSummary[] = [];
    const seen = new Set<string>();
    let revision: string | undefined;
    let cursor: string | undefined;
    do {
        const page: Page<ArtefactSummary> = await requests.read("sarga/artefacts/list", { target, format, cursor });
        revision ??= page.revision;
        if (page.revision !== revision) throw new Error("The Sarga receipt inventory changed. Open the selection again.");
        receipts.push(...page.items);
        cursor = page.next;
        if (cursor && seen.has(cursor)) throw new Error("The SDK returned the same artefact page twice.");
        if (cursor) seen.add(cursor);
    } while (cursor);
    return receipts;
}
