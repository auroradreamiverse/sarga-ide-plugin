import { ActionGrant, ArtefactRef, CapabilitySet, Diagnostic, TargetRef } from "./SargaProtocol";

export interface ArtefactView {
    readonly ref: ArtefactRef;
    readonly metadata: Readonly<Record<string, string>>;
    readonly entries: readonly ArtefactRef[];
    readonly representation?: string;
    readonly reconstructed: boolean;
    readonly diagnostics: readonly Diagnostic[];
    readonly sources: readonly string[];
    readonly dependencyReceiptIds: readonly string[];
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

export interface PipelineRun {
    readonly states: Readonly<Record<string, string>>;
    readonly stageReceipts?: Readonly<Record<string, readonly ArtefactRef[]>>;
    readonly evidence: readonly ArtefactRef[];
    readonly diagnostics: readonly Diagnostic[];
}

interface AssetReceiptLink {
    readonly receiptId: string;
    readonly digest?: string;
    readonly availability: string;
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
    readonly start?: string;
    readonly length?: string;
    readonly annotations: readonly string[];
    readonly cues: readonly string[];
    readonly media: readonly ArtefactRef[];
    readonly directionDigests?: readonly string[];
    readonly cueTiming?: readonly string[];
}

export interface StoryboardView {
    readonly board: ArtefactRef;
    readonly title: string;
    readonly revision: string;
    readonly shots: readonly StoryboardShot[];
    readonly diagnostics: readonly Diagnostic[];
    readonly outputs: readonly ArtefactRef[];
    readonly groups: readonly { id: string; title: string; parent?: string; entries: readonly string[] }[];
    readonly sdkIdentity?: {
        readonly id: string;
        readonly kind: string;
        readonly subject: string;
        readonly library?: string;
        readonly source?: string;
        readonly timelineDigest?: string;
    };
}

export interface StoryboardAction {
    readonly id: string;
    readonly revision: string;
    readonly boardRevision: string;
    readonly shotId?: string;
    readonly profile: string;
    readonly producingTarget: string;
    readonly prerequisites: readonly Diagnostic[];
    readonly reviewPlan?: { readonly planId: string; readonly planRevision: string };
    readonly selection?: {
        readonly boardId: string;
        readonly boardRevision: string;
        readonly targetId: string;
        readonly workflowRef: string;
        readonly graphRevision: string;
        readonly profileId: string;
        readonly profileRevision: string;
        readonly inputRevision: string;
        readonly shotIds: readonly string[];
        readonly entryIds: readonly string[];
        readonly producerBindings: Readonly<Record<string, string>>;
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
    readonly profile?: string;
    readonly diagnostics: readonly Diagnostic[];
}

export interface MediaRenderOption {
    readonly optionId: string;
    readonly optionRevision: string;
    readonly sourceReceiptId: string;
    readonly sourceDigest: string;
    readonly graphRevision: string;
    readonly inputRevision: string;
    readonly passId: string;
    readonly productId?: string;
    readonly planes: readonly string[];
    readonly profileId: string;
    readonly profileRevision: string;
    readonly allowedRanges: readonly { readonly start: number; readonly endExclusive: number }[];
    readonly formats: readonly string[];
    readonly prerequisites: readonly Diagnostic[];
    readonly reviewPlan?: { readonly planId: string; readonly planRevision: string };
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
    readonly renderOption?: MediaRenderOption;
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
}

export interface DeliveryPlan {
    readonly request: { readonly target: TargetRef; readonly channelId: string; readonly outputs: readonly ArtefactRef[] };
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
    };
}

export interface DeliveryReceipt {
    readonly status: string;
    readonly receipt?: ArtefactRef;
    readonly evidence: readonly ArtefactRef[];
    readonly diagnostics: readonly Diagnostic[];
    readonly native?: { readonly id: string; readonly providerReceiptId?: string; readonly destination?: string };
}

export interface SavedMediaSelection {
    readonly source: ArtefactRef;
    readonly frame?: { readonly passId: string; readonly profileId: string; readonly ordinal: number; readonly productId?: string };
}

export interface SavedMediaFrame {
    readonly sourceFrame: number;
    readonly productId: string;
    readonly digest: string;
}

export interface NativeMediaPlan {
    readonly query: { readonly selection: SavedMediaSelection; readonly toolProfileId?: string };
    readonly format: string;
    readonly tools: readonly { readonly toolId: string; readonly profileId: string; readonly profileRevision: string }[];
    readonly prerequisites: readonly Diagnostic[];
    readonly reviewPlan?: { readonly planId: string; readonly planRevision: string };
}
