import type { ResourceLease, ResourceOwner } from './resource-diagnostics';
import { resourceDiagnosticLimit } from './resource-diagnostics';

const sourceStrings = ['rootTaskId', 'taskExecutionId', 'dispatchActionId', 'workspaceWriteLeaseId', 'agentRunId', 'modelRequestId', 'toolCallId', 'actorKind', 'teamId', 'subtaskId', 'parentRunId', 'definitionId', 'workflowRunId', 'workflowNodeId', 'workflowNodeAttemptId', 'sessionId', 'workerLeaseId', 'workerId', 'executionNodeId', 'repositoryBindingId', 'deployment', 'processStartedAt', 'operationId', 'serverId', 'serverIdentity', 'agentDefinitionTrialId', 'candidateId', 'candidateDigest'] as const;
const sourceIntegers = ['definitionVersion', 'bindingVersion', 'depth', 'workerEpoch', 'executorPid', 'corePid'] as const;
export type ExternalWaitSource = { taskId: string; projectId: string }
  & Partial<Record<typeof sourceStrings[number], string>> & Partial<Record<typeof sourceIntegers[number], number>>;
export type McpInvocation = {
  invocationId: string; invocationKind: 'PROBE' | 'INTERACTIVE' | 'FIXED_TASK'; serverId: string; serverIdentity: string;
  serverConfigVersion: number | null; owner: ResourceOwner; source: ExternalWaitSource; operationId: string;
};
export type McpServiceHolder = McpInvocation & { registeredAt: string; acquiredAt: string; resourceLease: ResourceLease | null };
export type McpServiceWaiter = McpInvocation & { registeredAt: string; waitingSince: string; holderInvocationId: string; resourceLease: null };
export type RetainedMcpTransport = McpInvocation & {
  resourceLease: ResourceLease; closeRequested: true; closeRequestedAt: string; stopConfirmed: boolean; stopObservedAt: string; capacityReleased: false;
};
export type PersistedMcpGate = {
  operationId: string; serverId: string; serverIdentity: string; serverConfigVersion: number | null;
  state: 'PREPARED' | 'DISPATCHED' | 'UNKNOWN'; dispatchState: string; stopState: string; canReconcile: boolean; createdAt: string; source: ExternalWaitSource;
};
export type RecordedExternalProcess = { id: string; sessionId: string; pid: number; processStartedAt: string; origin: string; role: string; observedFromPid: number; observedFromStartedAt: string; recordedAt: string };
export type PersistedProcessGate = {
  processSessionId: string; type: string; state: string; launchPhase: string; launchReceipt: string; coverage: string;
  ownerCoreSessionId: string; ownerCorePid: number; ownerCoreStartedAt: string; currentCoreSession: boolean;
  observedProcessesStopped: boolean | null; createdAt: string; source: ExternalWaitSource;
  recordedProcessCount: number; recordedProcesses: RecordedExternalProcess[]; processesTruncated: boolean;
};
export type WorkspaceProtection = {
  workspaceWriteLeaseId: string; state: string; protectionReleased: false; scopePath: string; scopeKey: string;
  ownerCoreSessionId: string; ownerCorePid: number; ownerCoreStartedAt: string; createdAt: string; grantedAt: string; lostAt: string;
  source: ExternalWaitSource; recordedGrant: { state: string; lockValid: boolean; lockPath: string; manifestPath: string; fileKey: string; executorPid: number; processStartedAt: string } | null;
};
export type ExternalWaitSegment<T> = { scope: string; capturedAt: string; coverage: string; total: number; returned: number; hasMore: boolean; items: T[] };
export type McpServiceSegment<T> = ExternalWaitSegment<T> & { transitionCount: number };
export type ExternalWaitSnapshot = {
  protocolVersion: 1; scope: 'LOCAL_MCP_WAITS_AND_PERSISTED_GATES'; capturedAt: string; coreSessionId: string; limit: number;
  coverage: { atomicAcrossSegments: false; atomicWithServerLock: false; volatileWaitsRestored: false; osProcessesProbed: false; workspaceLocksProbed: false; remoteInternalsObserved: false; cycleDetectionScope: 'RESOURCE_MANAGER_ONLY' };
  segments: {
    serviceHolders: McpServiceSegment<McpServiceHolder>; serviceWaiters: McpServiceSegment<McpServiceWaiter>;
    retainedTransports: ExternalWaitSegment<RetainedMcpTransport>; mcpGates: ExternalWaitSegment<PersistedMcpGate>;
    processGates: ExternalWaitSegment<PersistedProcessGate>; workspaceProtections: ExternalWaitSegment<WorkspaceProtection>;
  };
};

const object = (value: unknown): value is Record<string, unknown> => value !== null && typeof value === 'object' && !Array.isArray(value);
const integer = (value: unknown, minimum = 0): value is number => typeof value === 'number' && Number.isSafeInteger(value) && value >= minimum;
const text = (value: unknown): value is string => typeof value === 'string' && !!value.trim();
const timestamp = (value: unknown): value is string => text(value) && Number.isFinite(Date.parse(value));
const keys = (value: Record<string, unknown>, required: readonly string[], optional: readonly string[] = []) => required.every(key => Object.hasOwn(value, key)) && Object.keys(value).every(key => required.includes(key) || optional.includes(key));
const stringFields = (value: Record<string, unknown>, fields: readonly string[]) => fields.every(key => typeof value[key] === 'string');
const configVersion = (value: unknown) => value === null || integer(value, 1);

function source(value: unknown): value is ExternalWaitSource {
  if (!object(value) || !keys(value, ['taskId', 'projectId'], [...sourceStrings, ...sourceIntegers]) || !stringFields(value, ['taskId', 'projectId'])
      || !sourceStrings.every(key => !Object.hasOwn(value, key) || typeof value[key] === 'string')
      || !sourceIntegers.every(key => !Object.hasOwn(value, key) || integer(value[key]))) return false;
  const trialFields = ['agentDefinitionTrialId', 'candidateId', 'candidateDigest'];
  if (!trialFields.some(key => Object.hasOwn(value, key))) return true;
  return trialFields.every(key => text(value[key])) && /^[0-9a-f]{64}$/.test(value.candidateDigest as string)
    && text(value.taskId) && text(value.projectId);
}

function owner(value: unknown): value is ResourceOwner {
  return object(value) && keys(value, ['ownerId', 'taskId', 'taskExecutionId', 'agentRunId', 'operationId']) && text(value.ownerId)
    && stringFields(value, ['taskId', 'taskExecutionId', 'agentRunId', 'operationId']);
}

function lease(value: unknown, invocation: McpInvocation): value is ResourceLease {
  if (!object(value) || !keys(value, ['leaseId', 'requestId', 'owner', 'resources', 'sequence', 'grantedAt'])
      || !text(value.leaseId) || !text(value.requestId) || !owner(value.owner) || !integer(value.sequence, 1) || !timestamp(value.grantedAt)
      || !object(value.resources) || !Object.keys(value.resources).length || !Object.entries(value.resources).every(([key, amount]) => text(key) && key === key.trim() && integer(amount, 1))) return false;
  const grantOwner = value.owner;
  return ['ownerId', 'taskId', 'taskExecutionId', 'agentRunId'].every(key => grantOwner[key as keyof ResourceOwner] === invocation.owner[key as keyof ResourceOwner])
    && (grantOwner.operationId === invocation.operationId || grantOwner.operationId === '' && invocation.invocationKind === 'INTERACTIVE');
}

const invocationKeys = ['invocationId', 'invocationKind', 'serverId', 'serverIdentity', 'serverConfigVersion', 'owner', 'source', 'operationId'];
function invocation(value: Record<string, unknown>): value is Record<string, unknown> & McpInvocation {
  if (!text(value.invocationId) || !['PROBE', 'INTERACTIVE', 'FIXED_TASK'].includes(value.invocationKind as string) || !text(value.serverId)
      || typeof value.serverIdentity !== 'string' || !configVersion(value.serverConfigVersion) || !owner(value.owner) || !source(value.source) || typeof value.operationId !== 'string') return false;
  return value.owner.ownerId === `mcp-invocation:${value.invocationId}` && value.owner.operationId === value.operationId
    && value.owner.taskId === value.source.taskId
    && value.owner.taskExecutionId === (value.source.taskExecutionId || '') && value.owner.agentRunId === (value.source.agentRunId || '');
}

function holder(value: unknown): boolean {
  return object(value) && keys(value, [...invocationKeys, 'registeredAt', 'acquiredAt', 'resourceLease']) && invocation(value)
    && timestamp(value.registeredAt) && timestamp(value.acquiredAt) && Date.parse(value.acquiredAt) >= Date.parse(value.registeredAt)
    && (value.resourceLease === null || lease(value.resourceLease, value));
}

function waiter(value: unknown): boolean {
  return object(value) && keys(value, [...invocationKeys, 'registeredAt', 'waitingSince', 'holderInvocationId', 'resourceLease']) && invocation(value)
    && timestamp(value.registeredAt) && timestamp(value.waitingSince) && Date.parse(value.waitingSince) >= Date.parse(value.registeredAt)
    && typeof value.holderInvocationId === 'string' && value.holderInvocationId !== value.invocationId && value.operationId === '' && value.resourceLease === null;
}

function retained(value: unknown): boolean {
  return object(value) && keys(value, [...invocationKeys, 'resourceLease', 'closeRequested', 'closeRequestedAt', 'stopConfirmed', 'stopObservedAt', 'capacityReleased']) && invocation(value)
    && lease(value.resourceLease, value) && value.closeRequested === true && value.capacityReleased === false && typeof value.stopConfirmed === 'boolean'
    && timestamp(value.closeRequestedAt) && timestamp(value.stopObservedAt) && Date.parse(value.stopObservedAt) >= Date.parse(value.closeRequestedAt);
}

function mcpGate(value: unknown): boolean {
  return object(value) && keys(value, ['operationId', 'serverId', 'serverIdentity', 'serverConfigVersion', 'state', 'dispatchState', 'stopState', 'canReconcile', 'createdAt', 'source'])
    && text(value.operationId) && text(value.serverId) && stringFields(value, ['serverIdentity', 'dispatchState', 'stopState', 'createdAt']) && configVersion(value.serverConfigVersion)
    && ['PREPARED', 'DISPATCHED', 'UNKNOWN'].includes(value.state as string) && typeof value.canReconcile === 'boolean' && source(value.source);
}

function recordedProcess(value: unknown): value is RecordedExternalProcess {
  return object(value) && keys(value, ['id', 'sessionId', 'pid', 'processStartedAt', 'origin', 'role', 'observedFromPid', 'observedFromStartedAt', 'recordedAt'])
    && stringFields(value, ['id', 'sessionId', 'processStartedAt', 'origin', 'role', 'observedFromStartedAt', 'recordedAt']) && integer(value.pid) && integer(value.observedFromPid);
}

function processGate(value: unknown): boolean {
  if (!object(value) || !keys(value, ['processSessionId', 'type', 'state', 'launchPhase', 'launchReceipt', 'coverage', 'ownerCoreSessionId', 'ownerCorePid', 'ownerCoreStartedAt', 'currentCoreSession', 'observedProcessesStopped', 'createdAt', 'source', 'recordedProcessCount', 'recordedProcesses', 'processesTruncated'])
      || !text(value.processSessionId) || !stringFields(value, ['type', 'state', 'launchPhase', 'launchReceipt', 'coverage', 'ownerCoreSessionId', 'ownerCoreStartedAt', 'createdAt'])
      || !integer(value.ownerCorePid) || typeof value.currentCoreSession !== 'boolean' || !(value.observedProcessesStopped === null || typeof value.observedProcessesStopped === 'boolean')
      || !source(value.source) || !integer(value.recordedProcessCount) || !Array.isArray(value.recordedProcesses)
      || value.recordedProcesses.length !== Math.min(value.recordedProcessCount, 50) || !value.recordedProcesses.every(recordedProcess)
      || value.processesTruncated !== (value.recordedProcessCount > value.recordedProcesses.length)) return false;
  return value.recordedProcesses.every(process => process.sessionId === value.processSessionId)
    && new Set(value.recordedProcesses.map(process => process.id)).size === value.recordedProcesses.length;
}

function workspaceProtection(value: unknown): boolean {
  if (!object(value) || !keys(value, ['workspaceWriteLeaseId', 'state', 'protectionReleased', 'scopePath', 'scopeKey', 'ownerCoreSessionId', 'ownerCorePid', 'ownerCoreStartedAt', 'createdAt', 'grantedAt', 'lostAt', 'source', 'recordedGrant'])
      || !text(value.workspaceWriteLeaseId) || !stringFields(value, ['state', 'scopePath', 'scopeKey', 'ownerCoreSessionId', 'ownerCoreStartedAt', 'createdAt', 'grantedAt', 'lostAt'])
      || value.protectionReleased !== false || !integer(value.ownerCorePid) || !source(value.source)) return false;
  const grant = value.recordedGrant;
  return grant === null || object(grant) && keys(grant, ['state', 'lockValid', 'lockPath', 'manifestPath', 'fileKey', 'executorPid', 'processStartedAt'])
    && stringFields(grant, ['state', 'lockPath', 'manifestPath', 'fileKey', 'processStartedAt']) && typeof grant.lockValid === 'boolean' && integer(grant.executorPid);
}

const segmentDefinitions = {
  serviceHolders: ['LOCAL_MCP_SERVICE_HOLDERS', 'REGISTERED_LIFECYCLE_OBSERVATIONS', 'invocationId', holder],
  serviceWaiters: ['LOCAL_MCP_SERVICE_WAITERS', 'REGISTERED_LIFECYCLE_OBSERVATIONS', 'invocationId', waiter],
  retainedTransports: ['LOCAL_MCP_RETAINED_TRANSPORTS', 'LAST_RECORDED_LOCAL_STOP_FACTS', 'invocationId', retained],
  mcpGates: ['PERSISTED_MCP_OPERATION_GATES', 'ORIGINAL_PERSISTED_OPERATION_STATE', 'operationId', mcpGate],
  processGates: ['PERSISTED_PROCESS_RECOVERY_CANDIDATES', 'PERSISTED_RECORDS_ONLY_OS_NOT_PROBED', 'processSessionId', processGate],
  workspaceProtections: ['PERSISTED_WORKSPACE_WRITE_PROTECTIONS', 'PERSISTED_PROTECTION_AND_HISTORICAL_GRANT_ONLY', 'workspaceWriteLeaseId', workspaceProtection],
} as const;

function segment(value: unknown, name: keyof typeof segmentDefinitions): boolean {
  const [scope, coverage, identity, validate] = segmentDefinitions[name];
  const service = name === 'serviceHolders' || name === 'serviceWaiters';
  if (!object(value) || !keys(value, ['scope', 'capturedAt', 'coverage', 'total', 'returned', 'hasMore', 'items', ...(service ? ['transitionCount'] : [])])
      || value.scope !== scope || value.coverage !== coverage || !timestamp(value.capturedAt) || !integer(value.total) || !integer(value.returned)
      || !Array.isArray(value.items) || value.items.length !== Math.min(value.total, resourceDiagnosticLimit) || value.returned !== value.items.length
      || value.hasMore !== (value.total > value.returned) || !value.items.every(validate) || service && !integer(value.transitionCount)) return false;
  return new Set(value.items.map(item => (item as Record<string, unknown>)[identity])).size === value.items.length;
}

export function requireExternalWaits(value: unknown, previous: ExternalWaitSnapshot | null = null): ExternalWaitSnapshot {
  const coverageKeys = ['atomicAcrossSegments', 'atomicWithServerLock', 'volatileWaitsRestored', 'osProcessesProbed', 'workspaceLocksProbed', 'remoteInternalsObserved'];
  if (!object(value) || !keys(value, ['protocolVersion', 'scope', 'capturedAt', 'coreSessionId', 'limit', 'coverage', 'segments'])
      || value.protocolVersion !== 1 || value.scope !== 'LOCAL_MCP_WAITS_AND_PERSISTED_GATES' || !timestamp(value.capturedAt) || !text(value.coreSessionId)
      || value.limit !== resourceDiagnosticLimit || !object(value.coverage) || !keys(value.coverage, [...coverageKeys, 'cycleDetectionScope'])
      || !coverageKeys.every(key => (value.coverage as Record<string, unknown>)[key] === false) || value.coverage.cycleDetectionScope !== 'RESOURCE_MANAGER_ONLY'
      || !object(value.segments) || !keys(value.segments, Object.keys(segmentDefinitions))
      || !Object.keys(segmentDefinitions).every(name => segment((value.segments as Record<string, unknown>)[name], name as keyof typeof segmentDefinitions))) {
    throw new Error('外部等待回执无效，未展示为有效诊断。请重新读取。');
  }
  const snapshot = value as ExternalWaitSnapshot, parts = snapshot.segments;
  if (Object.values(parts).some(part => Date.parse(part.capturedAt) > Date.parse(snapshot.capturedAt))) throw new Error('外部等待采样时间不一致，未展示为有效诊断。');
  if (previous?.coreSessionId === snapshot.coreSessionId && (Date.parse(snapshot.capturedAt) < Date.parse(previous.capturedAt)
      || Object.keys(segmentDefinitions).some(name => Date.parse(parts[name as keyof typeof parts].capturedAt) < Date.parse(previous.segments[name as keyof typeof parts].capturedAt)))) {
    throw new Error('外部等待回执早于上次读取，未展示为有效诊断。请重新读取。');
  }
  if (new Set(parts.serviceHolders.items.map(item => item.serverId)).size !== parts.serviceHolders.items.length) throw new Error('同一服务存在重复持有记录，未展示为有效诊断。');
  if (parts.serviceHolders.capturedAt === parts.serviceWaiters.capturedAt) {
    const holders = new Map(parts.serviceHolders.items.map(item => [item.invocationId, item]));
    if (parts.serviceHolders.transitionCount !== parts.serviceWaiters.transitionCount || parts.serviceWaiters.items.some(item => holders.has(item.invocationId)
        || item.holderInvocationId && holders.has(item.holderInvocationId) && holders.get(item.holderInvocationId)?.serverId !== item.serverId)) {
      throw new Error('同次服务等待与原持有来源不一致，未展示为有效诊断。');
    }
  }
  return snapshot;
}
