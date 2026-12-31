import type { BuildItemReview } from "./BuildHierarchyProtocol";
import type {
    ActionGrant, ArtefactRef, BuildAction, Diagnostic, OperationPhase, RunDestination, RunRef, TargetRef,
    ProjectSnapshot, RuntimeCaptureOption, RuntimeObservation, TargetModel, TestCaseRef, TestCaseResult, WorkspaceRef,
} from "./SargaProtocol";
import type {
    AssetRecipe, DeliveryChannel, DeliveryPlan, MediaHandoffPlan, MediaRequest, MediaView, PipelineEntry,
    PipelineGraph, SavedMediaFrame, StoryboardAction,
    PresentationBoardRef,
} from "./CreativeProtocol";
import type { ArtefactQuery } from "./SavedArtefacts";

export interface ActionSource {
    readonly uri: string;
    readonly version: number;
    readonly range: { readonly start: number; readonly end: number };
}

export interface SourceSpan {
    readonly uri: string;
    readonly revision?: number;
    readonly range: ActionSource["range"];
    readonly contentDigest?: string;
}

export interface SourceEditContext {
    readonly symbol?: { readonly symbolId?: string };
    readonly candidates: readonly { readonly kind: string; readonly id: string; readonly label: string; readonly symbolId: string }[];
}

export interface SourceEditSelection {
    readonly declarationKind?: "variable" | "function";
    readonly name?: string;
    readonly symbolId?: string;
    readonly usage?: "selected" | "allInScope";
    readonly destination?: SourceSpan;
    readonly typeSymbolId?: string;
    readonly memberIds?: readonly string[];
    readonly reviewedPreviewRevision?: string;
}

export type ActionContextSubject =
    | { readonly resource: string }
    | { readonly source: ActionSource }
    | { readonly target: TargetRef }
    | { readonly evidence: EvidenceSelection }
    | { readonly workflow: WorkflowSelection };

export type EvidenceSelection =
    | { readonly storyboard: { readonly board: ArtefactRef; readonly shotId?: string } }
    | { readonly asset: ArtefactRef }
    | { readonly result: ArtefactRef; readonly frame?: SavedMediaFrame };

export type WorkflowSelection =
    | { readonly pipeline: { readonly request: PipelineSelection; readonly graph?: PipelineGraph } }
    | { readonly pipelineSource: PipelineSourceSelection }
    | { readonly test: TestSelection }
    | { readonly testResult: TestCaseResult }
    | { readonly run: RunRef }
    | { readonly operationId: string };

export interface ActionContextSelection {
    readonly subject: ActionContextSubject;
    readonly workspace?: WorkspaceRef;
}

export interface ActionContextScope {
    readonly workspace?: WorkspaceRef;
    readonly resource?: string;
    readonly source?: SourceSpan;
    readonly module?: string;
    readonly preferredTarget?: TargetRef;
    readonly evidence?: EvidenceSelection;
    readonly workflow?: WorkflowSelection;
}

export interface ActionContextResult {
    readonly scope: ActionContextScope;
    readonly actions: readonly ContextualAction[];
}

export interface ActionPreparationSelection {
    readonly context: ActionContextSelection;
    readonly actionId: string;
    readonly candidate: ContextualActionCandidate;
    readonly source?: SourceSpan;
}

export interface PreparedActionContext {
    readonly project: ProjectSnapshot;
    readonly target?: TargetModel;
    readonly context?: ActionContextResult;
    readonly diagnostics: readonly Diagnostic[];
    readonly reviewRequired: boolean;
}

export interface ContextualAction {
    readonly id: string;
    readonly label: string;
    readonly candidates: readonly ContextualActionCandidate[];
    readonly diagnostic?: Diagnostic;
}

export interface ContextualActionCandidate {
    readonly label: string;
    readonly target?: TargetRef;
    readonly buildAction?: BuildAction;
    readonly destination?: RunDestination;
    readonly entryId?: string;
    readonly sourceEntry?: {
        readonly selector: string;
        readonly className: string;
        readonly declaration: SourceSpan;
        readonly planEntry: boolean;
        readonly operationSource: boolean;
        readonly launchable: boolean;
        readonly instanceId?: string;
    };
    readonly role?: string;
    readonly requiresGradlePreparation: boolean;
    readonly preparationFingerprint?: string;
    readonly diagnostic?: Diagnostic;
    readonly evidence?: ContextualEvidenceChoice;
    readonly workflow?: ContextualWorkflowChoice;
    readonly nativeEntryLocation?: SourceSpan;
}

interface ContextualEvidenceChoice {
    readonly ref: ArtefactRef;
    readonly shotId?: string;
    readonly storyboardAction?: StoryboardAction;
    readonly assetRecipe?: AssetRecipe;
    readonly media?: MediaRequest;
    readonly mediaView?: MediaView;
    readonly nativeMedia?: MediaHandoffPlan["selection"];
    readonly nativeTool?: MediaHandoffPlan["tools"][number];
    readonly delivery?: DeliveryPlan["request"];
    readonly deliveryChannel?: DeliveryChannel;
}

interface ContextualWorkflowChoice {
    readonly pipeline?: PipelineSelection;
    readonly pipelineSource?: PipelineSourceSelection;
    readonly pipelineFormat?: PipelineSourceFormat;
    readonly pipelineWorkspace?: WorkspaceRef;
    readonly test?: TestSelection;
    readonly testResult?: TestCaseResult;
    readonly run?: RunRef;
    readonly runResults?: ContextualRunResults;
    readonly debugger?: { readonly run: RunRef; readonly sessionId: string };
    readonly active?: {
        readonly id: string;
        readonly workspace?: WorkspaceRef;
        readonly progress?: {
            readonly sequence: number;
            readonly stage: string;
            readonly phase: OperationPhase;
            readonly percent?: number;
            readonly outputs: readonly ArtefactRef[];
            readonly diagnostics: readonly Diagnostic[];
        };
    };
    readonly artefacts: readonly ArtefactRef[];
    readonly logUris: readonly string[];
    readonly runtime?: RuntimeObservation;
    readonly capture?: RuntimeCaptureOption;
    readonly sourceReceipts?: ArtefactQuery & { readonly source: SourceSpan };
    readonly sourcePipelines?: { readonly target: TargetRef; readonly source: SourceSpan; readonly cursor?: string };
    readonly presentationWorkspace?: WorkspaceRef;
    readonly presentationBoard?: PresentationBoardRef;
}

export interface ContextualRunResults {
    readonly operationId?: string;
    readonly phase?: OperationPhase;
    readonly outputs: readonly ArtefactRef[];
    readonly logs: readonly ArtefactRef[];
    readonly liveLogs: readonly string[];
    readonly sharedLogs: boolean;
}

export interface PipelineSelection {
    readonly target: TargetRef;
    readonly pipeline: ArtefactRef;
    readonly registration?: PipelineEntry;
    readonly stageId?: string;
    readonly inputs: readonly ArtefactRef[];
    readonly profile?: string;
    readonly grant?: ActionGrant;
    readonly graphRevision?: string;
    readonly inputBindings?: Readonly<Record<string, ArtefactRef>>;
    readonly authoredPreview?: boolean;
    readonly itemReview?: BuildItemReview;
}

export interface PipelineSourceSelection {
    readonly uri: string;
    readonly contentDigest: string;
}

export type PipelineSourceFormat = "YAML" | "SARGA";

export interface TestSelection {
    readonly test: TestCaseRef;
    readonly build?: { readonly target: TargetRef; readonly build: ArtefactRef };
    readonly suite?: boolean;
}
