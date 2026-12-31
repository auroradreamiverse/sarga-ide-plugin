import { ActionGrant, ArtefactRef, CapabilitySet, Diagnostic, TargetRef, WorkspaceRef } from "./SargaProtocol";
import type { SourceSpan } from "./ActionContextProtocol";

export interface ArtefactView {
    readonly ref: ArtefactRef;
    readonly metadata: Readonly<Record<string, string>>;
    readonly entries: readonly ArtefactRef[];
    readonly representation?: string;
    readonly reconstructed: boolean;
    readonly diagnostics: readonly Diagnostic[];
    readonly sources: readonly string[];
    readonly dependencyReceiptIds: readonly string[];
    readonly projection?: ArtefactProjection;
}

export interface ArtefactProjection {
    readonly kind: string;
    readonly version: number;
    readonly revision: string;
    readonly items: readonly {
        readonly id: string;
        readonly kind: string;
        readonly provenance: string;
        readonly relatedReceiptId?: string;
        readonly digest?: string;
    }[];
    readonly nextCursor?: string;
}

export interface PipelineEntry {
    readonly id: string;
    readonly name: string;
    readonly runnable: boolean;
    readonly revision: string;
    readonly ref?: ArtefactRef;
}

interface PipelineProducer {
    readonly kind: string;
    readonly identity: string;
    readonly outputId?: string;
}

export interface PipelineSlot {
    readonly id: string;
    readonly type: string;
    readonly version?: number;
    readonly shape: string;
    readonly producer?: PipelineProducer;
}

export interface PipelineGraph {
    readonly pipeline?: ArtefactRef;
    readonly revision: string;
    readonly resolved: boolean;
    readonly inputRevision?: string;
    readonly profile?: string;
    readonly exports?: readonly { id: string; producer: PipelineProducer; destination?: string }[];
    readonly nodes: readonly {
        readonly id: string;
        readonly label: string;
        readonly inputTypes: Readonly<Record<string, string>>;
        readonly parameterTypes?: Readonly<Record<string, string>>;
        readonly outputTypes: Readonly<Record<string, string>>;
        readonly destination?: string;
        readonly authoredInputs?: readonly { id: string; path?: string }[];
        readonly authoredOutputs?: readonly { id: string; path?: string }[];
        readonly sdkStage?: {
            readonly operation: string;
            readonly operationVersion: number;
            readonly executor: string;
            readonly tool?: string;
            readonly profile?: string;
            readonly inputs: readonly PipelineSlot[];
            readonly outputs: readonly PipelineSlot[];
            readonly location?: { file: string; line?: number; column?: number };
        };
    }[];
    readonly handoffs: readonly {
        readonly fromNode: string;
        readonly fromSlot: string;
        readonly toNode: string;
        readonly toSlot: string;
        readonly contract?: string;
    }[];
    readonly dependencies: Readonly<Record<string, readonly string[]>>;
    readonly diagnostics: readonly Diagnostic[];
}

export interface SourcePipelineUsePage {
    readonly items: readonly {
        readonly pipelineId: string;
        readonly target: TargetRef;
        readonly relation: "DEFINITION" | "CONSUMER" | "PRODUCER";
        readonly graphRevision?: string;
        readonly stageId?: string;
        readonly receipt?: ArtefactRef;
    }[];
    readonly next?: string;
    readonly diagnostics: readonly Diagnostic[];
}

interface PipelineReceiptLineage {
    readonly stageId: string;
    readonly outputId: string;
    readonly receipt: ArtefactRef;
    readonly dependencyReceiptIds: readonly string[];
}

export interface PipelineRun {
    readonly graph?: PipelineGraph;
    readonly states: Readonly<Record<string, string>>;
    readonly stageReceipts?: Readonly<Record<string, readonly ArtefactRef[]>>;
    readonly receiptLineage?: readonly PipelineReceiptLineage[];
    readonly evidence: readonly ArtefactRef[];
    readonly diagnostics: readonly Diagnostic[];
    readonly launch?: { readonly workspaceRoot: string; readonly sdkHandle: string; readonly selector: string; readonly observation?: SharedRunIdentity };
    readonly outcome?: { readonly exitCode: number; readonly outputPaths: readonly string[]; readonly log: ArtefactRef };
}

export interface SharedRunScope { readonly root: string; readonly sdkRevision: string }
export interface SharedRunIdentity { readonly runId: string; readonly kind: string; readonly target: string; readonly startedAt: string }
export interface SharedRunCatalogue { readonly scope: SharedRunScope; readonly items: readonly SharedRunIdentity[] }
export interface SharedRunRecord {
    readonly scope: SharedRunScope;
    readonly runId: string;
    readonly graph?: SharedRunGraph;
}
export interface SharedRunGraph {
    readonly scope: SharedRunScope;
    readonly runId: string;
    readonly lastSequence: number;
    readonly stages: readonly SharedRunStage[];
    readonly exit?: { readonly exitCode: number; readonly elapsedMillis: number };
}
export interface SharedRunStage {
    readonly declaration: { readonly id: string; readonly label: string; readonly owner: string; readonly parentId?: string;
        readonly dependencies: readonly string[]; readonly aggregate: boolean };
    readonly update?: { readonly state: string; readonly detail?: string; readonly elapsedMillis: number;
        readonly progress?: { readonly completed?: number; readonly total?: number; readonly unit?: string } };
}

interface AssetReceiptLink {
    readonly receiptId: string;
    readonly digest?: string;
    readonly availability: string;
}

interface AssetInputReceipt {
    readonly receiptId: string;
    readonly digest: string;
}

interface NativeAssetRecipe {
    readonly source: AssetInputReceipt;
    readonly project: AssetInputReceipt;
    readonly prior?: AssetInputReceipt;
    readonly packagePath: string;
    readonly settingsSchema: string;
}

export interface AssetRecipe {
    readonly id: string;
    readonly revision: string;
    readonly action: string;
    readonly profile: string;
    readonly destination: string;
    readonly inputs: readonly PipelineSlot[];
    readonly outputs: readonly PipelineSlot[];
    readonly settings: Readonly<Record<string, string>>;
    readonly prerequisites: readonly Diagnostic[];
    readonly native?: NativeAssetRecipe;
}

export interface AssetView {
    readonly asset: ArtefactRef;
    readonly dependencies: readonly ArtefactRef[];
    readonly usedBy: readonly ArtefactRef[];
    readonly variants: readonly ArtefactRef[];
    readonly previews: readonly ArtefactRef[];
    readonly metadata: Readonly<Record<string, string>>;
    readonly settings: Readonly<Record<string, string>>;
    readonly diagnostics: readonly Diagnostic[];
    readonly provenance?: {
        readonly sources: readonly string[];
        readonly graphUsages: readonly string[];
        readonly dependencies: readonly AssetReceiptLink[];
        readonly derivedVariants: readonly AssetReceiptLink[];
        readonly dependencyCatalogueAvailable: boolean;
        readonly derivedVariantsComplete: boolean;
    };
    readonly recipes?: readonly AssetRecipe[];
}

export interface StoryboardShot {
    readonly id: string;
    readonly title: string;
    readonly position?: number;
    readonly source?: SourceSpan;
    readonly start?: string;
    readonly length?: string;
    readonly annotations: readonly string[];
    readonly cues: readonly string[];
    readonly media: readonly ArtefactRef[];
    readonly directionDigests?: readonly string[];
    readonly cueTiming?: readonly string[];
    readonly resolvedRange?: { readonly start: number; readonly endExclusive: number };
    readonly resolvedCues?: readonly { readonly cueId: string; readonly trackId: string; readonly tick: number }[];
    readonly savedPreviews?: readonly SavedStoryboardPreview[];
    readonly panelId?: string;
    readonly notes?: Readonly<Record<string, string>>;
    readonly dialogueLinkIds?: readonly string[];
}

export interface StoryboardView {
    readonly board: ArtefactRef;
    readonly title: string;
    readonly revision: string;
    readonly shots: readonly StoryboardShot[];
    readonly diagnostics: readonly Diagnostic[];
    readonly outputs: readonly ArtefactRef[];
    readonly groups: readonly { id: string; title: string; parent?: string; entries: readonly string[]; description?: string }[];
    readonly savedPreviews?: readonly SavedStoryboardPreview[];
    readonly thumbnail?: ArtefactRef;
    readonly description?: string;
    readonly presentationBoard?: PresentationBoardRef;
    readonly catalogueLocation?: {
        readonly modulePath: readonly { readonly id: string; readonly title?: string }[];
        readonly boardType: string;
        readonly version: string;
    };
    readonly presentationTiming?: PresentationTimingSelection;
    readonly presentationPreviews?: readonly { receipt: PresentationReceiptRef; board: PresentationBoardRef; entryId?: string }[];
    readonly timing?: { readonly clock?: { readonly ticksPerSecond: number; readonly originTick: number } };
    readonly sdkIdentity?: {
        readonly id: string;
        readonly kind: string;
        readonly subject: string;
        readonly library?: string;
        readonly sourceKind?: string;
        readonly source?: string;
        readonly sourceDigest?: string;
        readonly timelineDigest?: string;
    };
}

export interface PresentationWorkspaceSnapshot {
    readonly workspace: WorkspaceRef;
    readonly catalogue?: string;
    readonly installation?: { readonly version: string; readonly manifestDigest: string; readonly available: boolean };
    readonly problems: readonly Diagnostic[];
}

export interface PresentationBoardRef {
    readonly session: {
        readonly workspace: WorkspaceRef; readonly presentationRevision: string;
        readonly manifestDigest: string; readonly hostGeneration: string;
    };
    readonly boardId: string;
    readonly catalogueRevision: string;
    readonly boardRevision?: string;
    readonly sourceDigest?: string;
    readonly entryId?: string;
    readonly entryRevision?: string;
}

export interface PresentationTimingSelection {
    readonly board: PresentationBoardRef;
    readonly timingRevision: string;
}

export interface PresentationPlaybackSnapshot {
    readonly ref: { readonly board: PresentationBoardRef; readonly timelineDigest: string; readonly playbackId: string };
    readonly stateRevision: string;
    readonly state: string;
    readonly tick: number;
}

export interface PresentationViewRef {
    readonly viewUri: string;
    readonly board: PresentationBoardRef;
    readonly playback?: PresentationPlaybackSnapshot;
}

export interface PresentationReceiptRef {
    readonly ownerKind: "PRESENTATION" | "SDK";
    readonly workspace: string;
    readonly receiptId: string;
    readonly digest: string;
}

export interface PresentationReceiptOutput {
    readonly view?: { readonly receipt: PresentationReceiptRef; readonly viewUri?: string;
        readonly availability: "current" | "stale" | "missing" };
    readonly artefact?: ArtefactRef;
}

export interface SavedStoryboardPreview {
    readonly boardId: string;
    readonly boardRevision: string;
    readonly entryId: string;
    readonly shotId?: string;
    readonly sourceRefs: readonly string[];
    readonly content: { readonly uri: string; readonly digest: string; readonly receiptId?: string; readonly format?: string };
    readonly actionRevision: string;
    readonly profileId: string;
    readonly profileRevision: string;
    readonly operationId: string;
    readonly availability: string;
    readonly timebase?: MediaTimebase;
    readonly ranges?: readonly MediaRange[];
}

export interface StoryboardAction {
    readonly id: string;
    readonly revision: string;
    readonly boardRevision: string;
    readonly shotId?: string;
    readonly profile: string;
    readonly producingTarget: string;
    readonly prerequisites: readonly Diagnostic[];
    readonly review?: {
        readonly planId: string;
        readonly planRevision: string;
        readonly shotIds: readonly string[];
        readonly entryIds: readonly string[];
        readonly sequenceId?: string;
    };
}

export interface MediaView {
    readonly source: ArtefactRef;
    readonly resource?: string;
    readonly kind: string;
    readonly capabilities: CapabilitySet;
    readonly duration?: string;
    readonly frameRate?: string;
    readonly position?: string;
    readonly metadata: Readonly<Record<string, string>>;
    readonly settings: Readonly<Record<string, string>>;
    readonly variants: readonly ArtefactRef[];
    readonly preview?: ArtefactRef;
    readonly profile?: string;
    readonly timebase?: MediaTimebase;
    readonly availableRanges?: readonly MediaRange[];
    readonly diagnostics: readonly Diagnostic[];
}

export interface MediaTimebase {
    readonly timelineId: string;
    readonly unit: string;
    readonly numerator: number;
    readonly denominator: number;
}

export interface MediaRange {
    readonly unit: string;
    readonly start: number;
    readonly endExclusive: number;
}

export interface MediaRequest {
    readonly target: TargetRef;
    readonly source: ArtefactRef;
    readonly variant?: string;
    readonly firstFrame?: number;
    readonly lastFrame?: number;
    readonly time?: string;
    readonly grant?: ActionGrant;
    readonly profile?: string;
    readonly renderChoice?: MediaRenderChoice;
    readonly savedFrame?: SavedMediaFrame;
}

export interface SavedMediaFrame {
    readonly pass: string;
    readonly profile: string;
    readonly ordinal: number;
    readonly product?: string;
}

export interface MediaRenderChoice {
    readonly id: string;
    readonly revision: string;
    readonly graphRevision: string;
    readonly inputRevision: string;
    readonly pass: string;
    readonly product?: string;
    readonly planes: readonly string[];
    readonly profile: string;
    readonly profileRevision: string;
    readonly clock: { readonly timelineId: string; readonly unit: string; readonly numerator: number; readonly denominator: number };
    readonly ranges: readonly { readonly unit: string; readonly start: number; readonly endExclusive: number }[];
    readonly formats: readonly string[];
    readonly prerequisites: readonly Diagnostic[];
    readonly review?: { readonly planId: string; readonly planRevision: string };
}

export interface RenderResult {
    readonly outputs: readonly ArtefactRef[];
    readonly missingFrames: readonly number[];
    readonly frameOutcomes: readonly {
        range: { unit: string; start: number; endExclusive: number };
        state: string;
        receipt?: ArtefactRef;
    }[];
    readonly diagnostics: readonly Diagnostic[];
}

export interface MediaHandoffPlan {
    readonly selection: {
        readonly source: ArtefactRef;
        readonly frame?: SavedMediaFrame;
    };
    readonly format: string;
    readonly tools: readonly { readonly id: string; readonly profile: string; readonly revision: string }[];
    readonly prerequisites: readonly Diagnostic[];
    readonly review?: { readonly planId: string; readonly planRevision: string };
}

export interface DeliveryChannel {
    readonly id: string;
    readonly kind: string;
    readonly label: string;
    readonly destination?: string;
    readonly formats: readonly string[];
    readonly capabilities: CapabilitySet;
    readonly actions: readonly string[];
    readonly prerequisites: readonly Diagnostic[];
    readonly variantId?: string;
    readonly requirementsRevision?: string;
}

export interface DeliveryPlan {
    readonly request: {
        readonly target: TargetRef;
        readonly channelId: string;
        readonly outputs: readonly ArtefactRef[];
        readonly actionId?: string;
    };
    readonly channel: DeliveryChannel;
    readonly fingerprint: string;
    readonly approvalFingerprint: string;
    readonly diagnostics: readonly Diagnostic[];
    readonly native?: {
        readonly id: string;
        readonly actionId: string;
        readonly variantId: string;
        readonly packages: readonly {
            readonly receiptId: string;
            readonly digest: string;
            readonly format: string;
            readonly artifactName: string;
        }[];
        readonly packageManifests?: readonly DeliveryPackageManifest[];
    };
}

interface DeliveryBuildIdentity {
    readonly clientId: string;
    readonly buildId: string;
    readonly version: string;
}

export interface DeliveryPackageManifest {
    readonly schemaVersion: number;
    readonly receiptId: string;
    readonly digest: string;
    readonly kind: string;
    readonly targetId: string;
    readonly identity: DeliveryBuildIdentity;
    readonly base?: { readonly receiptId: string; readonly identity: DeliveryBuildIdentity };
    readonly baseDigest?: string;
    readonly content: readonly {
        readonly chunkId: string;
        readonly receiptId: string;
        readonly digest: string;
        readonly byteSize: number;
        readonly dependencies: readonly string[];
    }[];
}

export interface DeliveryReceipt {
    readonly plan: DeliveryPlan;
    readonly status: string;
    readonly receipt?: ArtefactRef;
    readonly evidence: readonly ArtefactRef[];
    readonly diagnostics: readonly Diagnostic[];
    readonly native?: {
        readonly id: string;
        readonly idempotencyKey: string;
        readonly providerReceiptId?: string;
        readonly destination?: string;
    };
}

export function presentationResource(raw: string): URL {
    const url = new URL(raw);
    if (!/^http:\/\/(127\.0\.0\.1|\[::1\]):[1-9][0-9]{0,4}\//u.test(raw) ||
        !url.port || url.username || url.password || url.hash) {
        throw new Error("Presentation did not issue a scoped loopback view.");
    }
    return url;
}
