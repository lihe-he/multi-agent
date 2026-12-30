import type { WorkflowSnapshot } from './workflow-types';

export interface Project {
  id: string; name: string; path: string; branch?: string; head?: string;
  dirty?: boolean; fileCount?: number; modules?: string[]; files?: string[]; indexedAt?: string;
  repositoryBindingId?: string; executionNodeId?: string;
}
export interface Route {
  id: string; name: string; engine: 'CODEX' | 'CLAUDE' | 'API'; model?: string;
  provider?: string; baseUrl?: string; executable?: string; enabled?: boolean;
  requireOsSandbox?: boolean; osSandboxNetwork?: 'ALLOW' | 'DENY';
  hasKey?: boolean; hasApiKey?: boolean; available?: boolean; health?: string; version?: number;
}
export interface Memory {
  id: string; projectId: string; kind: string; content: string; source?: string;
  status?: string; version?: number; createdAt?: string;
}
export interface Profile {
  id: string; name: string; role: string; instructions: string; capabilities?: string[]; version?: number;
}
export interface Stage {
  id: string; title: string; role?: string; dependencies?: string[]; state?: string;
}
export interface RoundtableTarget {
  label: string; role: string; evidenceId: string; agentRunId: string;
  inputVersion: string; outputSha256: string; truncated: boolean;
}
export interface RoundtableOpinions {
  assessments?: { proposal: string; quote: string; test: string; source: string; evidenceId: string }[];
  decisions?: { critique: string; reason: string; evidenceId: string }[];
  verdicts?: {
    proposal: string; critique: string; stance: 'ACCEPT' | 'REJECT' | 'VERIFY'; evidenceId: string; opinionSha256: string;
  }[];
  recommendation?: string; counterexample?: string; unknowns?: string;
}
export interface RoundtableComparison {
  entries: {
    proposal: string; critique: string; state: 'FINAL' | 'DRAFT' | 'MISSING'; source?: string; opinionSha256?: string;
    basis?: 'BASELINE' | 'FILE_READ' | 'FILE_UNCONFIRMED'; readReceiptDigest?: string;
  }[];
  references?: number;
  citedSources?: string[];
  sourceSummary?: {
    baselineReferences: number; fileReferences: number; confirmedFileReferences: number; distinctFileContents: number;
  };
}
export interface RoundtableRecord extends RoundtableOpinions {
  schemaVersion: 1;
  phase: 'PROPOSAL' | 'CRITIQUE' | 'SYNTHESIS';
  coverage: 'RECORDED' | 'COMPLETE' | 'INCOMPLETE';
  independentSupportStatus: 'UNVERIFIED';
  comparison?: RoundtableComparison;
  sourceAccess?: boolean;
  fileReads?: Record<string, { fileOperationId: string; modelRequestId: string; sha256: string; receiptDigest: string }>;
  correction?: { requested: string[]; format?: 'FIELDS' | 'FULL' | 'INVALID'; textLimits?: Record<string, number> };
  retainedInitialAnswer?: boolean;
  paragraphCheck?: { limit: number; initialLongest?: number; finalLongest?: number };
  targets?: RoundtableTarget[];
  sources?: { label: string; kind: 'FILE' | 'BASELINE'; path?: string; sha256?: string; evidenceId?: string; proposals: string[] }[];
  gaps?: string[]; pending?: string[]; feedback?: string; unresolvedDraft?: RoundtableOpinions;
  initialGaps?: string[]; initialOutput?: string; finalOutput?: string;
  initialRequestId?: string; finalRequestId?: string; followupCalls?: number;
}
export interface EditStep { tool: 'read_file' | 'write_file'; path: string }
export interface EditStepReceipt extends EditStep {
  step: number; fileOperationId: string; modelRequestId: string; toolCallId: string; receiptDigest: string;
}
export interface ChangedCheck {
  path: string;
  beforeExists: boolean; afterExists: boolean;
  beforeExecutable: boolean; afterExecutable: boolean;
  beforeSha256: string; afterSha256: string;
  reasons: ('COMMAND' | 'TEST' | 'BUILD' | 'CONFIG' | 'ASSERTION')[];
  textCompared: boolean; removedAssertions?: number; addedAssertions?: number;
}
export interface Evidence {
  id: string; kind?: string; stage?: string; version?: string; command?: string;
  elapsedMs?: number;
  reproduction?: { rootTaskId?: string; version: string; attempt: number; limit: number; sourceEvidenceId: string; opposingEvidenceId: string };
  environment?: { os: string; osVersion?: string; arch?: string; java: string; workspace: string };
  independent?: boolean; handoffRestricted?: boolean;
  verificationChanges?: {
    schemaVersion: 1; baselineCheckpointId: string; reviewCheckpointId: string;
    baselineVersion: string; version: string; files: ChangedCheck[]; unscannedFiles: number;
  };
  agentRunId?: string; inputVersion?: string;
  resultVersion?: string; taskExecutionId?: string; dispatchActionId?: string;
  exitCode?: number; output?: string; createdAt?: string; status?: string;
  role?: string; roundtable?: RoundtableRecord;
  editStepReceipts?: EditStepReceipt[];
  workerId?: string; workerLeaseId?: string; workerEpoch?: number; executionNodeId?: string; repositoryBindingId?: string; bindingVersion?: number; observedStatus?: string;
  deployment?: string; executorPid?: number; corePid?: number; processStartedAt?: string;
  workspaceWriteLeaseId?: string;
}
export interface PlatformCheckTime {
  evidenceId: string; command: string; timing: 'BEFORE' | 'AFTER' | 'UNKNOWN' | 'INVALIDATED';
  checkedAt?: string; acknowledgedAt?: string; status?: 'PASSED' | 'FAILED';
}
export interface BaselineCheckComparison {
  evidenceId: string; command: string; version: string; baselineVersion: string;
  baselineEvidenceIds: string[]; environmentChanges: string[];
  result: 'BOTH_PASSED' | 'REPEATED_FAILURE' | 'DIFFERENT_FAILURE' | 'POSSIBLE_REGRESSION' | 'PASSED_AFTER_FAILURE'
    | 'SUSPECTED_FLAKY' | 'BASELINE_UNSTABLE' | 'ENVIRONMENT_CHANGED' | 'BASELINE_MISSING' | 'UNKNOWN';
}
export interface WriterReport {
  evidenceId: string; stage: string; version: string; reportedAt: string;
  state: 'BOUND' | 'UNKNOWN' | 'INVALIDATED'; checks: PlatformCheckTime[];
}
export interface PartialDelivery {
  id: string; actor: 'USER'; createdAt: string; taskExecutionId: string;
  sourceState: string; sourceUpdatedAt: string; version: string;
  confirmedFacts: string; failedAttempts: string; openIssues: string; artifacts: string; resumeConditions: string;
}

export type StopReason = 'GOAL_INVALID' | 'PREREQUISITE_CHANGED' | 'APPROACH_INVALID' | 'NO_NEW_EVIDENCE';

export interface Task {
  id: string; projectId: string; sessionId?: string; title: string; goal: string; mode: string; modeReason?: string;
  roundtableHandoffVersion?: number;
  roundtableParagraphLimit?: number;
  state: string; outcome?: string; createdAt?: string; updatedAt?: string; acceptedAt?: string; routeId?: string;
  partialDeliveryProtocolVersion?: number;
  partialDelivery?: PartialDelivery;
  blockedDeliveryProtocolVersion?: number;
  blockedDelivery?: PartialDelivery & { reason: StopReason };
  routeSnapshot?: Route;
  contract?: { scope?: string[]; acceptance?: string[]; commands?: string[]; reviewFiles?: string[]; editSteps?: EditStep[] };
  budget?: { maxCalls?: number; reserveCalls?: number; usedCalls?: number; committedCalls?: number; developmentAvailable?: number };
  repairRounds?: number;
  repairReplan?: {
    schemaVersion: 1; taskId: string; taskExecutionId: string; version: string; trigger: 'verify' | 'review';
    createdAt: string; failureEvidenceIds: string[]; steps: string[];
  };
  pendingRepair?: { stage: string; trigger: 'verify' | 'review'; inputVersion: string; repairEvidenceCount: number; inputDigest: string };
  evidenceCount?: number;
  mcpAuthorization?: { version?: number; bindings?: { serverId: string; serverName?: string; name: string; actionKey: string; fixedArguments: Record<string, unknown>; timeoutMs: number }[] };
  mcpBudget?: { maxCalls?: number; maxDurationMs?: number; usedCalls?: number; committedDurationMs?: number };
  locks?: Record<string, string>; baseline?: string; workspace?: string; version?: string;
  baselineVersion?: string; verificationBaselineCheckpointId?: string;
  diffViewProtocolVersion?: number;
  checkpointProtocolVersion?: number;
  integrationQueueProtocolVersion?: number;
  integrationValidation?: { candidateId: string; parentTaskId: string; selectionDigest: string; paths: string[] };
  terminalProtocolVersion?: number;
  terminalHistoryPresent?: boolean; pendingTerminalId?: string; lastTerminalId?: string; terminal?: TerminalSession;
  plan?: Stage[] | { stages?: Stage[] }; evidence?: Evidence[]; invalidatedEvidence?: string[];
  verificationTimeline?: { schemaVersion: number; taskId: string; reports: WriterReport[]; comparisons?: BaselineCheckComparison[] };
  review?: { status?: string; output?: string; version?: string };
  verification?: { status?: string; output?: string; version?: string };
  context?: { id?: string; kind?: string; content?: string; source?: string; version?: string | number }[];
  retrievalSelection?: RetrievalSelectionItem[];
  issues?: (string | { message?: string; title?: string; severity?: string; [key: string]: unknown })[];
  error?: string;
  teamId?: string; collaboration?: { enabled: boolean; maxActive: number; maxDepth: number; maxTotal: number; spawned: number; definitions?: AgentDefinition[] };
  execution?: ExecutionSnapshot;
  workspaceSelection?: WorkspaceSelection;
  workspaceOwnership?: WorkspaceOwnership;
  workspacePreparationPresent?: boolean;
  workspaceSelectionHistory?: { selection: WorkspaceSelection; actor: string; createdAt: string }[];
  taskExecutionId?: string; dispatchActionId?: string; workspaceWriteLeaseId?: string;
  workspaceWrite?: WorkspaceWriteLease; workspaceWriteHistoryPresent?: boolean;
  taskExecution?: { id: string; attempt: number; state: string; createdAt: string; endedAt?: string; reconciled?: boolean };
  dispatch?: { id: string; state: string; dispatchCount: number; createdAt: string; claimedAt?: string; waitReason?: string };
  workflowProtocolVersion?: number; workflow?: WorkflowSnapshot; workflowRunId?: string;
  workflowHistory?: { snapshot: WorkflowSnapshot; runId: string; actor: string; note: string; createdAt: string }[];
  pendingWorkflowGenerationId?: string; lastWorkflowGenerationId?: string; latestWorkflowProposalId?: string;
}
export interface WorkbenchState {
  projects: Project[]; tasks: Task[]; routes: Route[]; memories: Memory[]; profiles: Profile[];
  agentDefinitions?: AgentDefinition[];
  executionNodes?: ExecutionNode[]; repositoryBindings?: RepositoryBinding[]; workers?: Worker[];
  processRecovery?: ProcessRecovery;
  system: { version?: string; modelCapacity?: number; activeModels?: number; storageHealthy?: boolean; capabilities?: (string | { name?: string; available?: boolean; message?: string })[] };
}
export interface RunEvent { id: number; taskId?: string; type: string; message: string; createdAt?: string }
export interface TerminalSession {
  id: string; protocolVersion: number; taskId: string; projectId: string; sessionId?: string; startRequestId: string;
  workspace: string; recipe: string; epoch: string; state: string; columns: number; rows: number;
  createdAt: string; startedAt?: string; runningAt?: string; endedAt?: string; historyCursor?: number;
  controllerId?: string; controllerGeneration: number; lastActionSequence: number; inputFenced: boolean; inputUnconfirmed?: boolean;
  outputEnd: number; outputLimit: number; outputSegments: number; outputIntegrity: string; outputGap?: string; reason?: string;
  nativeProcess?: { pid: number; processStartedAt: string; backend?: string; [key: string]: unknown };
  source?: { workerId?: string; workerLeaseId?: string; workerEpoch?: number; executorPid?: number; processStartedAt?: string; operationId?: string; taskExecutionId?: string; dispatchActionId?: string; workspaceWriteLeaseId?: string; [key: string]: unknown };
  reconciliation?: { note?: string; createdAt?: string };
}
export interface TerminalOutputPage {
  terminalId: string; epoch: string; offset: number; length: number; next: number; sha256: string; dataBase64: string;
  publishedEnd: number; hasMore: boolean; terminalState: string; outputIntegrity: string;
}
export interface TerminalAction {
  id: string; terminalId: string; taskId: string; requestId: string; kind: 'INPUT' | 'RESIZE' | 'STOP'; sequence: number;
  controllerId: string; controllerGeneration: number; length: number; sha256: string; columns?: number; rows?: number;
  state: string; dispatchCount: number; nativeAuthorizationCount: number; createdAt: string; endedAt?: string; reason?: string; historyCursor?: number;
}
export interface TerminalControl {
  terminal: TerminalSession; controlSecret: string; generation: number; nextSequence: number;
}
export interface AgentRun {
  id: string; taskId: string; sessionId: string; stage: string; kind: string; title?: string; role: string;
  attempt: number; state: string; createdAt: string; startedAt?: string; endedAt?: string; elapsedMs?: number; queueMs?: number;
  routeName?: string; engine?: string; model?: string; readOnly: boolean; calls: number; callUnit: string;
  evidenceId?: string; reason?: string; inputVersion?: string; resultVersion?: string;
  parentRunId?: string; subtaskId?: string; teamId?: string; depth?: number; permissions?: AgentPermission;
  workerId?: string; workerLeaseId?: string; workerEpoch?: number; executionNodeId?: string; repositoryBindingId?: string; bindingVersion?: number;
  deployment?: string; executorPid?: number; corePid?: number; processStartedAt?: string;
  taskExecutionId?: string; dispatchActionId?: string; workspaceWriteLeaseId?: string;
}
export interface DispatchAction {
  id: string; taskId: string; taskExecutionId: string; attempt: number; state: string; version: number; dispatchCount: number;
  createdAt: string; claimedAt?: string; endedAt?: string; ownerCoreSessionId?: string; ownerCorePid?: number; ownerCoreStartedAt?: string;
  waitReason?: string; reason?: string; reconciliation?: { note: string; createdAt: string };
  workspaceWriteLeaseId?: string;
}
export interface TaskExecution {
  id: string; taskId: string; dispatchActionId: string; attempt: number; trigger: string; state: string;
  createdAt: string; startedAt?: string; endedAt?: string; elapsedMs?: number; reason?: string;
  taskStateAtEnd?: string; taskOutcomeAtEnd?: string; contractVersion: number; authorizationVersion: number;
  budgetAtEnqueue?: { usedCalls?: number }; budgetAtStart?: { usedCalls?: number }; budgetAtEnd?: { usedCalls?: number };
  reconciliation?: { note: string; createdAt: string }; dispatchAction: DispatchAction;
  workspaceWriteLeaseId?: string;
}
export interface WorkspaceWriteLease {
  id: string; sequence?: number; taskId: string; projectId: string; taskExecutionId: string; dispatchActionId: string; attempt: number;
  scopePath: string; workerId: string; executionNodeId: string; workerEpoch: number; executorPid: number; processStartedAt: string;
  ownerCoreSessionId: string; ownerCorePid: number; ownerCoreStartedAt: string; authorizationVersion: number; workspaceSelectionVersion: number;
  strategy: string; baseline: string; state: 'PREPARED' | 'HELD' | 'RELEASED' | 'UNKNOWN'; protectionReleased: boolean;
  createdAt: string; grantedAt?: string; releasedAt?: string; lostAt?: string; reason?: string;
  grant?: { lockPath: string; fileKey: string; grantedAt: string; lockValid: boolean };
  release?: { observedAt: string; receiptExecutorPid: number; receiptProcessStartedAt: string; nativeOwnerAbsent: boolean };
  reconciliation?: { actor: string; note: string; createdAt: string };
}
export interface ExecutionNode { id: string; name: string; version: number; protocolVersion: number; type: string; deployment: string; platform: string; architecture: string; enabled: boolean; epoch: number; state?: string; workerId?: string; lastSeenAt?: string }
export interface RepositoryBinding { id: string; projectId: string; executionNodeId: string; name: string; path: string; version: number; enabled: boolean; head?: string; branch?: string }
export interface Worker { id: string; executionNodeId: string; epoch: number; state: string; pid: number; corePid?: number; parentPid?: number; processStartedAt: string; startedAt: string; heartbeatAt: string; heartbeatSource?: string; lastHeartbeatSequence?: number; expiresAt: string; stopState?: string; deployment: string; platform: string; reason?: string }
export interface ExecutionSnapshot { version: number; protocolVersion: number; executionNodeId: string; nodeVersion: number; nodeName: string; repositoryBindingId: string; bindingVersion: number; bindingName: string; sourcePath: string; deployment: string }
export interface WorkspaceSource { head: string; branch: string; version: string; index: string; statusDigest: string; dirty: boolean }
export interface WorkspaceSelection { schemaVersion: number; version: number; strategy: 'CLONE' | 'WORKTREE'; ref: string; baseline: string; sourcePath: string; source: WorkspaceSource; includeChanges: boolean; createdAt: string }
export interface WorkspaceOwnership { schemaVersion: number; owner: string; taskId: string; strategy: string; sourcePath: string; gitDirectory: string; commonDirectory: string; lockReason?: string }
export interface WorkspaceOptions { schemaVersion: number; repositoryBindingId: string; bindingVersion: number; nodeVersion: number; sourcePath: string; source: WorkspaceSource; refs: { ref: string; head: string; name: string; kind: string }[]; worktrees: { path: string; head: string; detached?: boolean; locked?: string; branch?: string }[] }
export interface WorkspaceChoice { bindingId: string; bindingVersion: number; input: { strategy: 'CLONE' | 'WORKTREE'; ref: string; expectedHead: string; sourceVersion: string; sourceIndex: string }; includeChanges: boolean }
export interface ProcessObservation {
  id: string; pid: number; processStartedAt: string; origin: string; role?: string; observation: string;
  currentProcessStartedAt?: string; observedFromPid?: number; observedFromStartedAt?: string;
  identityBasis?: 'LINUX_BOOT_TICKS' | 'LINUX_LEGACY_UNVERIFIED' | 'LINUX_PROOF_UNVERIFIED';
}
export interface ProcessSession { id: string; type: string; state: string; pid?: number; processStartedAt?: string; ownerCorePid?: number; ownerCoreStartedAt?: string; workerId?: string; serverId?: string; taskId?: string; coverage: string; launchReceiptMissing: boolean; observedProcessesStopped: boolean; observedProcessCount: number; unconfirmedProcessCount: number; processes: ProcessObservation[]; recordedProcesses: ProcessObservation[]; processesTruncated: boolean }
export interface ProcessRecovery { dispatchAllowed: boolean; pendingCount: number; sessions: ProcessSession[]; hasMore: boolean; coverage?: string; corePid?: number; coreStartedAt?: string }
export interface WorkerLease { id: string; sequence: number; operationId: string; operationKind: string; kind: string; operationState: string; taskId: string; agentRunId?: string; taskExecutionId?: string; dispatchActionId?: string; workspaceWriteLeaseId?: string; workerId: string; executionNodeId: string; epoch: number; repositoryBindingId: string; bindingVersion: number; authorizationVersion: number; workingDirectory: string; deployment?: string; executorPid?: number; corePid?: number; processStartedAt?: string; state: string; stopState: string; createdAt: string; heartbeatAt: string; expiresAt: string; endedAt?: string; reason?: string; evidenceId?: string }
export interface AgentPermission { capabilities: string[]; readScopeLayers: string[][]; writeScopeLayers: string[][] }
export interface AgentDefinition {
  id: string; version: number; name: string; role: string; instructions: string; capabilities: string[];
  projectId?: string; routeId?: string; scope: string[]; maxCalls: number; enabled: boolean;
  routeSnapshot?: Route;
}
export interface Subtask {
  id: string; taskId: string; agentRunId: string; parentRunId: string; parentSubtaskId?: string; title: string; goal: string; role: string;
  definitionId: string; definitionVersion: number; depth: number; dependsOn: string[]; state: string; permissions: AgentPermission;
  createdAt: string; endedAt?: string; evidenceId?: string; reason?: string; resultVersion?: string; integrationState: string;
  routeId: string; model?: string; requestId: string; toolCallId: string;
  waitReceipts?: { requestId: string; toolCallId: string; agentState: string; resultVersion: string; evidenceId: string; createdAt: string }[];
  integrations?: { operationId: string; agentRunId: string; resultVersion: string; createdAt: string }[];
}
export interface TeamMessage { id: string; sequence: number; content: string; sender: string; recipient: string; requestId?: string; toolCallId?: string; createdAt: string }
export interface ModelRequest {
  id: string; taskId: string; agentRunId: string; stage: string; sequence: number; attempt: number;
  engine: string; model?: string; state: string; unit: string; createdAt: string; endedAt?: string; elapsedMs?: number;
  requestKind?: string; modelRequestLeaseId?: string;
  retrievalContext?: { schemaVersion: number; messageIndex: number; messageDigest: string; items: RetrievalSelectionItem[] };
  toolRetrievalContext?: { diagnosticId: string; producerModelRequestId: string; toolCallId: string; messageIndex: number; messageDigest: string; omitted: boolean }[];
  contextCompaction?: {
    status: 'PREPARED' | 'APPLIED' | 'FAILED' | 'UNKNOWN';
    trigger?: string; turnStart?: number; turnEnd?: number; turnsSincePrevious?: number;
    sourceDigest?: string; sourceMessageCount?: number; sourceRequestIds?: string[];
    summaryDigest?: string; summary?: string; reason?: string;
  };
  httpStatus?: number; providerRequestId?: string; responseId?: string; responseModel?: string; finishReason?: string;
  inputBytes?: number; inputDigest?: string; messageCount?: number; toolCount?: number;
  inputPreview?: string; inputTruncated?: boolean;
  usage?: { inputTokens?: number | string; outputTokens?: number | string; cachedInputTokens?: number | string; reasoningTokens?: number | string };
  outputPreview?: string; outputTruncated?: boolean; errorType?: string; errorChain?: string; reason?: string; remoteOutcome?: string;
  workerId?: string; workerLeaseId?: string; workerEpoch?: number; executionNodeId?: string; repositoryBindingId?: string; bindingVersion?: number;
  deployment?: string; executorPid?: number; corePid?: number; processStartedAt?: string;
  taskExecutionId?: string; dispatchActionId?: string; workspaceWriteLeaseId?: string;
}
export interface Connection { baseUrl: string; token: string }
export interface Session { id: string; projectId: string; title: string; version: number; isOpen: boolean; createdAt: string; updatedAt: string }
export interface SessionMessage { id: string; sessionId: string; projectId: string; sequence: number; role: string; kind: 'NOTE' | 'TASK_GOAL'; content: string; taskId?: string; createdAt: string }
export interface SessionSearchResult { sessionId: string; sessionTitle: string; messageId: string; sequence: number; taskId?: string; content: string; matchStart: number; matchEnd: number; createdAt: string }
export type RetrievalSourceKind = 'PROJECT_FILES' | 'PROJECT_MEMORY' | 'SESSION_MESSAGES';
export type PublicQuerySourceKind = RetrievalSourceKind | 'TASK_WORKSPACE';
export type PublicQueryKind = 'KEYWORD_V1' | 'TYPESCRIPT_SYMBOL_V1';
export type SymbolRelationKind = 'TYPESCRIPT_DEFINITION_V1' | 'TYPESCRIPT_REFERENCES_V1';
export interface SymbolLocation {
  sourceId: string; path: string; namespace: 'PROJECT' | 'LIB'; kind: string; sha256: string; start: number; length: number;
  range: { start: { line: number; character: number }; end: { line: number; character: number } };
}
export interface SymbolResultGroup {
  groupId: string; symbolId: string;
  definition: { name: string; kind: string; containerName: string; containerKind: string; location: SymbolLocation };
  references: { location: SymbolLocation; role: 'DEFINITION' | 'REFERENCE'; isWriteAccess: boolean; isInString: boolean; engineIsDefinition: boolean | null }[];
}
export interface RetrievalReference { queryId: string; candidateId: string }
export interface RetrievalSelectionItem extends RetrievalReference {
  sourceKind: RetrievalSourceKind; snapshotId: string; sourceView: string; contentVersion: string; contentDigest: string;
  excerptDigest: string; location: { relativePath?: string; line?: number; memoryId?: string; memoryVersion?: number; sessionId?: string; messageId?: string; sequence?: number };
  selectionReason: string; projectId?: string;
}
export interface PublicRetrievalCandidate<SourceKind extends PublicQuerySourceKind = PublicQuerySourceKind> {
  ordinal: number; id: string; contentDigest: string; excerpt: string; freshness: string; observedAt?: string;
  location: {
    relativePath?: string; line?: number; linePreviewTruncated?: boolean; memoryId?: string; memoryVersion?: number;
    kind?: string; source?: string; sourceTruncated?: boolean; sessionId?: string; sessionTitle?: string; sessionVersion?: number;
    messageId?: string; sequence?: number; taskId?: string;
    symbolId?: string; groupId?: string; sourceId?: string; start?: number; length?: number;
    hitId?: string; entryRole?: 'DEFINITION' | 'REFERENCE'; namespace?: 'PROJECT' | 'LIB';
    startCharacter?: number; endCharacter?: number; startByte?: number; endByte?: number;
    range?: { start: { line: number; character: number }; end: { line: number; character: number } };
  };
  attribution: { projectId: string; sourceKind: SourceKind; matchingPolicy?: string; queryKind?: PublicQueryKind | SymbolRelationKind;
    analysisViewId?: string; symbolName?: string; symbolKind?: string; semanticLevel?: string };
}
export type RetrievalCandidate = PublicRetrievalCandidate<RetrievalSourceKind>;
export interface RetrievalCounts {
  scanComplete?: boolean; sourceSetComplete?: boolean; candidateCount?: number; returnedCount?: number;
  resultLimitTruncated?: boolean; resultLimitReached?: boolean; totalCountKnown?: boolean; reasonCounts?: Record<string, number>;
}
export interface RetrievalSourceCoverage {
  snapshotId?: string; manifestDigest?: string; consistency?: string;
  capture?: { status?: string; enumerationComplete?: boolean; sourceSetComplete?: boolean; capturedCount?: number; omittedCount?: number; failedCount?: number; reasonCounts?: Record<string, number> };
  query?: RetrievalCounts;
}
export interface RetrievalCoverage<SourceKind extends PublicQuerySourceKind = RetrievalSourceKind> extends RetrievalCounts, RetrievalSourceCoverage {
  sources?: Partial<Record<SourceKind, RetrievalSourceCoverage>>;
}
export interface PublicQueryResponse<SourceKind extends PublicQuerySourceKind = PublicQuerySourceKind> {
  query: { id: string; projectId: string; status: string; coverage?: RetrievalCoverage<SourceKind>;
    result?: { kind?: string; errorCode?: string; errorType?: string; analysisViewId?: string; engine?: Record<string, unknown>;
      semanticLevel?: string; emptyMeaning?: string; queryStatus?: string;
      resultLimitReached?: boolean; totalCountKnown?: boolean;
      captureSnapshotId?: string; publicationSnapshotId?: string; rootQueryId?: string; parentQueryId?: string; operation?: string;
      navigation?: { proofVersion: number; available: boolean; operations: string[] };
      groups?: SymbolResultGroup[]; libraryLocations?: { groupId: string; symbolId: string; role: string; location: SymbolLocation; libraryManifestSha256: string }[];
      engineResultCount?: number; projectHitCount?: number; libraryLocationCount?: number; projectedCandidateCount?: number;
      groupCount?: number; libraryDefinitionCount?: number;
      captureCoverage?: Record<string, unknown>; analyzerCoverage?: Record<string, unknown>; coverage?: Record<string, unknown>;
      supervisor?: { outcome?: string; cleanup?: string; receipt?: Record<string, unknown> } };
    condition: { kind?: string; query?: string; parentQueryId?: string; candidateId?: string; rootQueryId?: string; includeDeclaration?: boolean; sourceKinds: SourceKind[]; limit: number };
    revision?: number; createdAt?: string; updatedAt?: string;
    capabilities?: { items: { name: string; state: string; reason: string }[] };
    timing?: { startedAt?: string; completedAt?: string; elapsedMillis?: number } };
  page: { queryId: string; candidates: PublicRetrievalCandidate<SourceKind>[]; cursor: number; hasMore: boolean };
}
export type ProjectQueryResponse = PublicQueryResponse<RetrievalSourceKind>;
export type RetrievalFeedbackKind = 'IRRELEVANT' | 'MISSING_REFERENCE' | 'WITHDRAWAL';
export type RetrievalFeedbackTarget = { queryId: string; candidateId?: string; diagnosticId?: never }
  | { diagnosticId: string; candidateId?: string; queryId?: never };
export interface RetrievalFeedbackRecord {
  id: string; requestId: string; projectId: string; taskId?: string;
  target: RetrievalFeedbackTarget;
  targetVersion?: { snapshotId?: string; sourceView?: string; contentVersion?: string; excerptDigest?: string; sourceCallId?: string; analysisViewId?: string; [key: string]: unknown };
  kind: RetrievalFeedbackKind; comment: string; authorSource: string; createdAt: string;
  supersedesId?: string; chainId?: string; historyState?: 'CURRENT' | 'SUPERSEDED' | 'WITHDRAWN';
}
export interface RetrievalConsumption {
  modelRequestId: string; state: string; requestKind?: string; remoteOutcome?: string;
  inputDigest?: string; inputBytes?: number; messageIndex?: number; messageDigest?: string;
  omitted?: boolean; createdAt?: string;
  retrievalContext?: ModelRequest['retrievalContext'];
}
export interface KeywordSelectionDiagnostic {
  id: string; kind: 'KEYWORD_SELECTION'; queryId: string; status: string;
  query?: ProjectQueryResponse['query']; selections: (RetrievalSelectionItem & { selectionOrdinal: number })[];
  consumptions?: RetrievalConsumption[];
}
export interface SourceRetrievalCandidate {
  candidateId: string; ordinal: number; namespace?: string; path?: string; kind?: string; role?: string;
  version?: string; sha256?: string; sourceId?: string; groupId?: string; symbolId?: string;
  range?: { start: { line: number; character: number }; end: { line: number; character: number } };
}
export interface SourceRetrievalDiagnostic {
  id: string; kind: 'SOURCE_QUERY'; projectId: string; taskId: string;
  agentRunId?: string; modelRequestId?: string; toolCallId?: string; operationId?: string; workerLeaseId?: string;
  status: string; queryStatus?: string; toolState?: string; createdAt?: string; endedAt?: string; elapsedMs?: number;
  freshness?: string; visibility?: 'VISIBLE' | 'SOURCE_UNAVAILABLE';
  query: { operation?: string; name?: string; path?: string; position?: { line: number; character: number }; limit?: number; includeDeclaration?: boolean };
  capabilities?: { items: { name: string; state: string; reason: string }[] };
  snapshotId?: string; manifestDigest?: string; analysisViewId?: string; generationId?: string;
  engine?: Record<string, unknown>; captureCoverage?: Record<string, unknown>; analyzerCoverage?: Record<string, unknown>; coverage?: Record<string, unknown>;
  supervisor?: { outcome?: string; cleanup?: string; receipt?: Record<string, unknown> };
  semanticLevel?: string; emptyMeaning?: string; resultCount?: number; reasons?: string[];
  presentation?: string; messageDigest?: string; resultDigest?: string;
  candidates: SourceRetrievalCandidate[]; consumptions?: RetrievalConsumption[];
}
export interface RetrievalDiagnosticPage {
  selections: KeywordSelectionDiagnostic[]; diagnostics: SourceRetrievalDiagnostic[]; cursor: number; hasMore: boolean;
}
export interface PreviewTab { id: string; url: string; title: string }
export interface PreviewSession { id: string; projectId: string; sessionId: string; executionNodeId: string; serverId: string; version: number; authorizationVersion: number; storageGeneration: number; allowedLoopbackPorts: number[]; tabs: PreviewTab[]; activeTabId: string; protocolVersion: number }
export interface PreviewEvent { projectId?: string; sessionId?: string; tabId?: string; title?: string; url?: string; loading?: boolean; error?: string; closed?: boolean; configuration?: PreviewSession }
declare global {
  interface Window {
    workbench?: {
      getConnection: () => Promise<Connection>;
      selectDirectory?: () => Promise<string | null>;
      openPath?: (path: string) => Promise<void>;
      desktopPreview?: {
        attach: (projectId: string, sessionId: string) => Promise<{ attached: boolean; tabs: PreviewTab[]; activeTabId: string }>;
        action: (input: { type: string; [key: string]: unknown }) => Promise<unknown>;
        onEvent: (callback: (event: PreviewEvent) => void) => () => void;
      };
    };
  }
}
