import type { SourceSpan } from "./ActionContextProtocol";
import type { PresentationWorkspaceSnapshot } from "./CreativeProtocol";

export interface WorkspaceRef {
    readonly id: string;
    readonly root: string;
    readonly revision: number;
}

export type SourceDialect = "KOTLIN" | "JAVA";

export interface TargetRef {
    readonly workspace: WorkspaceRef;
    readonly module: string;
    readonly target: string;
    readonly sdk: string;
    readonly graphFingerprint: string;
    readonly dialect: SourceDialect;
    readonly moduleRoot?: string;
}

export interface Diagnostic {
    readonly code: string;
    readonly severity: string;
    readonly message: string;
    readonly sourceLocation?: { readonly file: string; readonly line?: number; readonly column?: number };
    readonly logReferences?: readonly string[];
}

export interface CapabilitySet {
    readonly available: readonly string[];
    readonly unavailable: Readonly<Record<string, Diagnostic>>;
    readonly revision: string;
}

export interface DependencyView {
    readonly coordinate: string;
    readonly kind: string;
    readonly sources?: string;
    readonly binary?: ArtefactRef;
    readonly scope?: string;
}

export interface TargetModel {
    readonly ref: TargetRef;
    readonly sources: readonly string[];
    readonly outputs: readonly string[];
    readonly dependencies: readonly DependencyView[];
    readonly profileIds: readonly string[];
    readonly capabilities: CapabilitySet;
    readonly kind?: string;
    readonly resourceOnly?: boolean;
    readonly buildActions: readonly BuildAction[];
    readonly buildActionDiagnostics: readonly Diagnostic[];
    readonly gameTarget?: { readonly engine: string; readonly engineBaseline: string; readonly target: GameTarget };
}

export interface ProjectSnapshot {
    readonly workspace: WorkspaceRef;
    readonly dialect: SourceDialect;
    readonly targets: readonly TargetModel[];
    readonly active?: TargetRef;
    readonly problems: readonly Diagnostic[];
    readonly declaredModules?: Readonly<Record<string, string>>;
    readonly presentation?: PresentationWorkspaceSnapshot;
}

export interface WorkspaceInventoryChange {
    readonly workspace: WorkspaceRef;
    readonly sections: readonly ("PIPELINES" | "STORYBOARDS" | "ASSETS" | "RESULTS" | "TESTS")[];
    readonly sequence: number;
}

export interface ProjectChange {
    readonly root: string;
    readonly project?: ProjectSnapshot;
    readonly diagnostics: readonly Diagnostic[];
    readonly needsImport: boolean;
    readonly presentation?: PresentationWorkspaceSnapshot;
}

export interface WorkflowReply<T> {
    readonly value?: T;
    readonly diagnostics: readonly Diagnostic[];
    readonly operationId?: string;
    readonly phase?: OperationPhase;
}

export interface ActionGrant {
    readonly workspace: WorkspaceRef;
    readonly action: string;
    readonly trusted: boolean;
    readonly selectionFingerprint: string;
    readonly confirmation: string;
}

/** Ordinals used by the language server's workflow protocol. */
export enum OperationPhase {
    Queued = 0,
    Running = 1,
    Reused = 2,
    Skipped = 3,
    Failed = 4,
    Cancelled = 5,
    Completed = 6,
}

export interface WorkflowProgress {
    readonly operationId: string;
    readonly sequence: number;
    readonly stage: string;
    readonly phase: OperationPhase;
    readonly progress?: number;
    readonly diagnostics: readonly Diagnostic[];
}

export interface OperationProgress<T> extends WorkflowProgress {
    readonly outputs: readonly ArtefactRef[];
    readonly snapshot?: T;
}

export interface Page<T> {
    readonly items: readonly T[];
    readonly next?: string;
    readonly revision: string;
}

export interface ArtefactRef {
    readonly uri: string;
    readonly format: string;
    readonly identity: string;
    readonly target?: TargetRef;
    readonly producer?: string;
    readonly source?: SourceSpan;
    readonly receiptId?: string;
    readonly nativeOperationId?: string;
    readonly launch?: {
        readonly entries: readonly string[];
        readonly roles: readonly string[];
        readonly variant: string;
        readonly profile: string;
        readonly buildFingerprint?: string;
        readonly platform?: string;
        readonly architecture?: string;
        readonly destinationKinds?: readonly string[];
    };
}

export interface ArtefactSummary {
    readonly ref: ArtefactRef;
    readonly metadata: Readonly<Record<string, string>>;
}

export interface ComparisonView {
    readonly before: ArtefactRef;
    readonly after: ArtefactRef;
    readonly differences: Readonly<Record<string, string>>;
    readonly diagnostics: readonly Diagnostic[];
}

export interface BuildAction {
    readonly id: string;
    readonly variant: string;
    readonly roles: readonly string[];
    readonly platform: string;
    readonly architecture: string;
    readonly profile: string;
    readonly toolchain: string;
    readonly inputRevision: string;
    readonly stages: readonly string[];
    readonly prerequisites: readonly Diagnostic[];
    readonly selectionFingerprint: string;
    readonly native?: {
        readonly engine: string;
        readonly engineBaseline: string;
        readonly role: string;
        readonly toolchainRevision: string;
        readonly entryIds: readonly string[];
        readonly inputIds: readonly string[];
    };
}

export interface BuildRequest {
    readonly target: TargetRef;
    readonly variant: string;
    readonly role: string;
    readonly platform: string;
    readonly architecture: string;
    readonly profile?: string;
    readonly action: string;
    readonly grant: ActionGrant;
    readonly declaredAction?: BuildAction;
    readonly inputReceipts?: Readonly<Record<string, ArtefactRef>>;
    readonly destinationId?: string;
}

export interface BuildOutput {
    readonly request: BuildRequest;
    readonly primary?: ArtefactRef;
    readonly produced: readonly ArtefactRef[];
    readonly reused: boolean;
}

export interface RunDestination {
    readonly id: string;
    readonly platform: string;
    readonly kind: string;
    readonly version: string;
    readonly architecture: string;
    readonly capabilities: CapabilitySet;
    readonly launchFormats: readonly string[];
    readonly readiness: readonly string[];
    readonly acceptsArguments: boolean;
    readonly prerequisites: readonly Diagnostic[];
}

export interface LaunchRequest {
    readonly target: TargetRef;
    readonly build?: ArtefactRef;
    readonly destinationId: string;
    readonly variant: string;
    readonly entry?: string;
    readonly arguments: readonly string[];
    readonly roles: readonly string[];
    readonly debug: boolean;
    readonly grant: ActionGrant;
    readonly restartOf?: RunRef;
}

export interface BuildRunRequest {
    readonly build: BuildRequest;
    readonly launch: LaunchRequest;
    readonly debugGrant?: ActionGrant;
}

export interface RunRef {
    readonly id: string;
    readonly build: ArtefactRef;
    readonly destinationId: string;
    readonly role: string;
    readonly processId: string;
    readonly nativeRunId?: string;
    readonly nativeOperationId?: string;
    readonly entryId?: string;
    readonly sdkReview?: SdkRunReview;
    readonly nativeBinding?: SdkRuntimeBinding;
}

export interface SdkRuntimeBinding {
    readonly buildFingerprint: string;
    readonly destinationId: string;
    readonly roleId: string;
    readonly worldId?: string;
}

export interface SdkRunReview {
    readonly hostSession: string;
    readonly hostGeneration: string;
    readonly sdkRevision: string;
    readonly graphRevision: string;
    readonly planId: string;
    readonly planRevision: string;
    readonly buildFingerprint: string;
}

export interface RunSession {
    readonly id: string;
    readonly phase: OperationPhase;
    readonly roles: readonly RunRef[];
    readonly logs: readonly ArtefactRef[];
    readonly liveLogs: readonly string[];
    readonly readiness?: string;
    readonly outputs: readonly ArtefactRef[];
    readonly installReceiptId?: string;
    readonly installation?: {
        readonly receiptId: string;
        readonly buildReceiptId: string;
        readonly inputDigest: string;
        readonly entryId: string;
        readonly roleId: string;
        readonly destinationId: string;
        readonly applicationId?: string;
        readonly nativeDeviceId?: string;
    };
    readonly nativeState?: string;
}

export interface RuntimeObservation {
    readonly mode: string;
    readonly sequence: number;
    readonly revision?: string;
    readonly profile?: string;
    readonly world?: string;
    readonly captureKinds?: readonly string[];
    readonly availability?: string;
    readonly captureReviewRevisions?: Readonly<Record<string, string>>;
    readonly availableTopics?: readonly string[];
    readonly gameRecords?: readonly RuntimeGameRecord[];
    readonly captureOptions?: readonly RuntimeCaptureOption[];
}

export interface RuntimeGameRecord {
    readonly topic: string;
    readonly ordinal: number;
    readonly entity?: string;
    readonly values: Readonly<Record<string, string>>;
}

export interface RuntimeCaptureOption {
    readonly id: string;
    readonly state: string;
    readonly frame?: number;
    readonly prerequisites: readonly Diagnostic[];
}

export interface RuntimeCapture {
    readonly run: RunRef;
    readonly kind: string;
    readonly artefact: ArtefactRef;
    readonly observationSequence?: number;
}

export interface TestCaseRef {
    readonly id: string;
    readonly suite: string;
    readonly target: TargetRef;
    readonly roles: readonly string[];
    readonly gradleTask?: string;
    readonly native?: {
        readonly catalogueRevision?: string;
        readonly modes: readonly string[];
        readonly destinationIds: readonly string[];
        readonly cellChoices: readonly NativeTestChoice[];
        readonly destinations: readonly RunDestination[];
        readonly source?: string;
    };
}

export interface NativeTestChoice {
    readonly choiceId: string;
    readonly toolchainId: string;
    readonly toolchainRevision: string;
    readonly roleIds: readonly string[];
    readonly destinationId: string;
    readonly destinationKind: string;
    readonly evidenceMode: string;
    readonly platform: string;
    readonly abi: string;
    readonly availability: string;
    readonly prerequisites: readonly Diagnostic[];
}

export interface TestCaseResult {
    readonly test: TestCaseRef;
    readonly destination: RunDestination;
    readonly status: string;
    readonly duration?: string;
    readonly diagnostics: readonly Diagnostic[];
    readonly evidence: readonly ArtefactRef[];
    readonly taskPhase?: OperationPhase;
    readonly build?: ArtefactRef;
    readonly native?: {
        readonly matrixId: string;
        readonly matrixReceipt?: ArtefactRef;
        readonly cellId: string;
        readonly roleId: string;
        readonly mode: string;
        readonly retryOf?: string;
        readonly choice?: NativeTestChoice;
        readonly assertions: readonly { readonly id: string; readonly passed: boolean; readonly message?: string }[];
        readonly logs: readonly string[];
    };
}

export interface TestRunResult {
    readonly id: string;
    readonly cases: readonly TestCaseResult[];
    readonly diagnostics: readonly Diagnostic[];
}

export interface ScaffoldRequest {
    readonly workspace: WorkspaceRef;
    readonly parent: string;
    readonly name: string;
    readonly kind: "project" | "module" | "submodule";
    readonly sdk: string;
    readonly dialect: SourceDialect;
    readonly starter?: "default" | "empty";
    readonly modules: readonly string[];
    readonly capabilities: readonly string[];
    readonly targets: readonly string[];
    readonly wrapper: boolean;
    readonly parentModule?: string;
    readonly selectedStarter?: ScaffoldStarter;
    readonly gameSelection?: GameStarterSelection;
}

export type ScaffoldStarterQuery = Pick<ScaffoldRequest, "workspace" | "parent" | "kind" | "sdk" | "dialect"> & {
    readonly targetIds?: readonly string[];
};

export interface ScaffoldStarter {
    readonly id: string;
    readonly revision: number;
    readonly toolchainId: string;
    readonly wrapperMode: string;
    readonly parentModuleIds: readonly string[];
    readonly targetIds: readonly string[];
    readonly prerequisites: readonly Diagnostic[];
    readonly catalogueRevision?: string;
    readonly toolchain?: ScaffoldToolchain;
    readonly targetFilter?: readonly string[];
    readonly gameCombinations?: readonly StarterGameCombination[];
}

export interface GameTarget {
    readonly targetId: string;
    readonly role: string;
    readonly platform: string;
    readonly abi: string;
    readonly toolProfileId: string;
    readonly toolProfileRevision: string;
}

export interface GameStarterSelection {
    readonly combinationId: string;
    readonly engine: string;
    readonly engineBaseline: string;
    readonly moduleIds: readonly string[];
    readonly targets: readonly GameTarget[];
}

export interface StarterGameCombination {
    readonly selection: GameStarterSelection;
    readonly dialects: readonly SourceDialect[];
    readonly prerequisites: readonly Diagnostic[];
}

export interface ScaffoldToolchain {
    readonly sdkRevision: string;
    readonly releaseDigest: string;
    readonly gradleVersion: string;
    readonly compilerVersion: string;
    readonly jvmTarget: number;
}

export interface ScaffoldProjectCatalogue {
    readonly revision: string;
    readonly projectTypes: readonly ScaffoldProjectType[];
    readonly sharedModuleLayouts: readonly ScaffoldLayoutOption[];
}

export interface ScaffoldProjectType {
    readonly id: string;
    readonly label: string;
    readonly layouts: readonly ScaffoldLayoutOption[];
}

export interface ScaffoldLayoutOption {
    readonly id: string;
    readonly label: string;
    readonly revision: number;
    readonly dialects: readonly ("kotlin" | "java")[];
    readonly folderFields: readonly { readonly id: string; readonly label: string; readonly suggestedName: string;
        readonly dialects: readonly ("kotlin" | "java")[] }[];
    readonly profiles: readonly { readonly id: string; readonly label: string; readonly revision: number }[];
}

export interface ScaffoldProjectSelection {
    readonly catalogueRevision: string;
    readonly typeId: string;
    readonly layoutId: string;
    readonly projectName: string;
    readonly location: string;
    readonly dialect: "kotlin" | "java";
    readonly folderNames: Readonly<Record<string, string>>;
    readonly profileId?: string;
}

export interface ScaffoldProjectReview {
    readonly selection: ScaffoldProjectSelection;
    readonly destination: string;
    readonly directories: readonly string[];
    readonly files: readonly string[];
    readonly modules: readonly {
        readonly id: string;
        readonly directory: string;
        readonly targetId?: string;
        readonly targetKind?: string;
        readonly dependencies: readonly string[];
    }[];
    readonly revision: string;
}

export interface ScaffoldPlan {
    readonly workspace: WorkspaceRef;
    readonly destination: string;
    readonly fingerprint: string;
    readonly changes: readonly {
        readonly path: string;
        readonly before?: { readonly algorithm: string; readonly digest: string };
        readonly after: { readonly content: readonly number[] };
        readonly executable: boolean;
    }[];
    readonly diagnostics: readonly Diagnostic[];
    readonly review?: {
        readonly selection?: {
            readonly kind: string;
            readonly dialect: SourceDialect;
            readonly starter: ScaffoldStarter;
            readonly parentModuleId?: string;
            readonly gameSelection?: GameStarterSelection;
        };
        readonly files: readonly {
            readonly path: string;
            readonly before?: { readonly algorithm: string; readonly digest: string };
            readonly after: { readonly algorithm: string; readonly digest: string };
        }[];
        readonly registrations: readonly {
            readonly moduleId: string;
            readonly targetIds: readonly string[];
            readonly gameTargets?: readonly {
                readonly engine: string;
                readonly engineBaseline: string;
                readonly target: GameTarget;
            }[];
        }[];
    };
}
