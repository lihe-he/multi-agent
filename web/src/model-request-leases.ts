import type { ResourceLease } from './resource-diagnostics';
import { resourceDiagnosticLimit } from './resource-diagnostics';

const sourceStrings = ['operationKind', 'operationId', 'workspaceWriteLeaseId', 'ownerCoreSessionId', 'workerLeaseId', 'workerId', 'processStartedAt', 'processSessionId', 'executionNodeId', 'repositoryBindingId', 'teamId', 'subtaskId', 'parentRunId', 'definitionId', 'workflowRunId', 'workflowNodeId', 'workflowNodeAttemptId', 'agentDefinitionTrialId', 'candidateId', 'candidateDigest'] as const;
const sourceIntegers = ['workerEpoch', 'executorPid', 'corePid', 'bindingVersion', 'definitionVersion', 'depth', 'expectedBaseVersion'] as const;
export type ModelRequestLeaseSource = Partial<Record<typeof sourceStrings[number], string>> & Partial<Record<typeof sourceIntegers[number], number>>;
export type ModelRequestReservation = {
  id: string; schemaVersion: 1; version: number; modelRequestId: string; taskId: string; rootTaskId: string; projectId: string;
  taskExecutionId: string; dispatchActionId: string; agentRunId: string; routeId: string; routeVersion: number;
  engine: 'API'; unit: 'API_REQUEST'; state: 'HELD' | 'UNKNOWN'; createdAt: string; updatedAt: string; unknownAt?: string;
  source: ModelRequestLeaseSource; remoteLease: ResourceLease; localProcessLease: ResourceLease;
};
export type ModelRequestLeaseIssue = {
  code: string; modelRequestId: string; modelRequestLeaseId: string; taskId: string; agentRunId: string; routeId: string; reason: string;
};
export type ModelRequestLeaseSegment<T> = { scope: string; capturedAt: string; total: number; returned: number; hasMore: boolean; items: T[] };
export type ModelRequestLeaseSnapshot = {
  protocolVersion: 1; scope: 'PERSISTED_API_MODEL_RESERVATIONS'; capturedAt: string; coreSessionId: string; taskId: string;
  admission: { blocked: boolean; reason: string }; recovery: { state: 'READY' | 'BLOCKED'; reason: string };
  coverage: { atomicWithResourceManager: false; atomicWithExternalWaits: false; osProcessesProbed: false; providerStateProbed: false; billingProbed: false; localProcessRestored: false; scope: 'SINGLE_DATA_DIR' };
  reservations: ModelRequestLeaseSegment<ModelRequestReservation>; issues: ModelRequestLeaseSegment<ModelRequestLeaseIssue>;
};
export type ModelRequestReconciliation = { modelRequestId: string; modelRequestLeaseId: string; expectedVersion: number; remoteExecutionChecked: true; note: string };
export const taskModelRequestLeaseLimit = 200;

const object = (value: unknown): value is Record<string, unknown> => value !== null && typeof value === 'object' && !Array.isArray(value);
const integer = (value: unknown, minimum = 0): value is number => typeof value === 'number' && Number.isSafeInteger(value) && value >= minimum;
const text = (value: unknown): value is string => typeof value === 'string' && !!value.trim();
const keys = (value: Record<string, unknown>, required: readonly string[], optional: readonly string[] = []) => required.every(key => Object.hasOwn(value, key)) && Object.keys(value).every(key => required.includes(key) || optional.includes(key));
const stringFields = (value: Record<string, unknown>, fields: readonly string[]) => fields.every(key => typeof value[key] === 'string');

function timestamp(value: unknown): value is string {
  if (!text(value) || !/^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(?:\.\d{1,9})?Z$/.test(value) || !Number.isFinite(Date.parse(value))) return false;
  return new Date(value).toISOString().slice(0, 19) === value.slice(0, 19);
}

function source(value: unknown): value is ModelRequestLeaseSource {
  return object(value) && keys(value, [], [...sourceStrings, ...sourceIntegers])
    && sourceStrings.every(key => !Object.hasOwn(value, key) || typeof value[key] === 'string')
    && sourceIntegers.every(key => !Object.hasOwn(value, key) || integer(value[key]));
}

const ownerKeys = ['ownerId', 'taskId', 'taskExecutionId', 'agentRunId', 'operationId'] as const;
function lease(value: unknown): value is ResourceLease {
  return object(value) && keys(value, ['leaseId', 'requestId', 'owner', 'resources', 'sequence', 'grantedAt'])
    && text(value.leaseId) && text(value.requestId) && object(value.owner) && keys(value.owner, ownerKeys)
    && ownerKeys.every(key => typeof (value.owner as Record<string, unknown>)[key] === 'string')
    && object(value.resources) && Object.entries(value.resources).every(([name, amount]) => text(name) && integer(amount, 1))
    && integer(value.sequence, 1) && timestamp(value.grantedAt);
}

function sameValues(left: object, right: object) {
  const first = left as Record<string, unknown>, second = right as Record<string, unknown>;
  return Object.keys(first).length === Object.keys(second).length && Object.keys(first).every(key => Object.hasOwn(second, key) && first[key] === second[key]);
}

const reservationIdentity = ['id', 'schemaVersion', 'modelRequestId', 'taskId', 'rootTaskId', 'projectId', 'taskExecutionId', 'dispatchActionId', 'agentRunId', 'routeId', 'routeVersion', 'engine', 'unit', 'createdAt'] as const;
function reservation(value: unknown): value is ModelRequestReservation {
  if (!object(value) || !keys(value, [...reservationIdentity, 'version', 'state', 'updatedAt', 'source', 'remoteLease', 'localProcessLease'], ['unknownAt'])
      || !['id', 'modelRequestId', 'taskId', 'rootTaskId', 'projectId', 'taskExecutionId', 'dispatchActionId', 'agentRunId', 'routeId'].every(key => text(value[key]))
      || value.schemaVersion !== 1 || !integer(value.version, 1) || !integer(value.routeVersion, 1)
      || !/^[^\s:]+$/.test(value.routeId as string) || value.engine !== 'API' || value.unit !== 'API_REQUEST'
      || !['HELD', 'UNKNOWN'].includes(value.state as string) || !timestamp(value.createdAt) || !timestamp(value.updatedAt)
      || Date.parse(value.updatedAt) < Date.parse(value.createdAt)
      || Object.hasOwn(value, 'unknownAt') && (value.state !== 'UNKNOWN' || !timestamp(value.unknownAt) || Date.parse(value.unknownAt) < Date.parse(value.createdAt))
      || !source(value.source) || !lease(value.remoteLease) || !lease(value.localProcessLease)) return false;
  const remote = value.remoteLease, local = value.localProcessLease, owner = remote.owner;
  return value.id === remote.leaseId && local.leaseId !== remote.leaseId && remote.requestId === local.requestId
    && sameValues(owner, local.owner) && owner.ownerId === `agent:${value.taskId}:${value.agentRunId}`
    && owner.taskId === value.taskId && owner.agentRunId === value.agentRunId && owner.taskExecutionId === value.taskExecutionId
    && remote.grantedAt === local.grantedAt && local.sequence < remote.sequence
    && Object.keys(remote.resources).length === 2 && remote.resources.model === 1 && remote.resources[`route:${value.routeId}`] === 1
    && Object.keys(local.resources).length === 1 && local.resources.process === 1;
}

const issueKeys = ['code', 'modelRequestId', 'modelRequestLeaseId', 'taskId', 'agentRunId', 'routeId', 'reason'] as const;
function issue(value: unknown): value is ModelRequestLeaseIssue {
  return object(value) && keys(value, issueKeys) && stringFields(value, issueKeys) && text(value.code) && text(value.reason);
}

function segment(value: unknown, scope: string, limit: number, validate: (item: unknown) => boolean): boolean {
  return object(value) && keys(value, ['scope', 'capturedAt', 'total', 'returned', 'hasMore', 'items']) && value.scope === scope
    && timestamp(value.capturedAt) && integer(value.total) && integer(value.returned) && value.returned <= limit
    && value.returned <= value.total && Array.isArray(value.items) && value.returned === value.items.length
    && value.hasMore === (value.total > value.returned) && value.items.every(validate);
}

function sameLease(left: ResourceLease, right: ResourceLease) {
  return left.leaseId === right.leaseId && left.requestId === right.requestId && left.sequence === right.sequence && left.grantedAt === right.grantedAt
    && sameValues(left.owner, right.owner) && sameValues(left.resources, right.resources);
}

function sameOriginalReservation(left: ModelRequestReservation, right: ModelRequestReservation) {
  return reservationIdentity.every(key => left[key] === right[key]) && sameValues(left.source, right.source)
    && sameLease(left.remoteLease, right.remoteLease) && sameLease(left.localProcessLease, right.localProcessLease);
}

export function requireModelRequestLeases(value: unknown, options: { taskId?: string; limit?: number; previous?: ModelRequestLeaseSnapshot | null } = {}): ModelRequestLeaseSnapshot {
  const taskId = options.taskId ?? '', limit = options.limit ?? resourceDiagnosticLimit, previous = options.previous;
  const coverageKeys = ['atomicWithResourceManager', 'atomicWithExternalWaits', 'osProcessesProbed', 'providerStateProbed', 'billingProbed', 'localProcessRestored'];
  if (!integer(limit, 1) || limit > taskModelRequestLeaseLimit || !object(value)
      || !keys(value, ['protocolVersion', 'scope', 'capturedAt', 'coreSessionId', 'taskId', 'admission', 'recovery', 'coverage', 'reservations', 'issues'])
      || value.protocolVersion !== 1 || value.scope !== 'PERSISTED_API_MODEL_RESERVATIONS' || !timestamp(value.capturedAt) || !text(value.coreSessionId) || value.taskId !== taskId
      || !object(value.admission) || !keys(value.admission, ['blocked', 'reason']) || typeof value.admission.blocked !== 'boolean' || typeof value.admission.reason !== 'string'
      || value.admission.blocked && !text(value.admission.reason)
      || !object(value.recovery) || !keys(value.recovery, ['state', 'reason']) || !['READY', 'BLOCKED'].includes(value.recovery.state as string) || typeof value.recovery.reason !== 'string'
      || value.recovery.state === 'BLOCKED' && (!text(value.recovery.reason) || value.admission.blocked !== true)
      || !object(value.coverage) || !keys(value.coverage, [...coverageKeys, 'scope']) || value.coverage.scope !== 'SINGLE_DATA_DIR'
      || !coverageKeys.every(key => (value.coverage as Record<string, unknown>)[key] === false)
      || !segment(value.reservations, 'PERSISTED_UNRELEASED_API_MODEL_RESERVATIONS', limit, reservation)
      || !segment(value.issues, 'API_MODEL_RESERVATION_RECOVERY_ISSUES', limit, issue)) {
    throw new Error('未决模型调用回执无效，未展示为有效诊断。请重新读取。');
  }
  const snapshot = value as ModelRequestLeaseSnapshot, records = snapshot.reservations.items;
  if (Date.parse(snapshot.reservations.capturedAt) > Date.parse(snapshot.capturedAt) || Date.parse(snapshot.issues.capturedAt) > Date.parse(snapshot.capturedAt)
      || snapshot.issues.total > 0 && (!snapshot.admission.blocked || snapshot.recovery.state !== 'BLOCKED')
      || taskId && (records.some(item => item.taskId !== taskId) || snapshot.issues.items.some(item => item.taskId && item.taskId !== taskId))) {
    throw new Error('未决模型调用范围、恢复门禁或采样时间不一致，未展示为有效诊断。');
  }
  const leases = records.flatMap(item => [item.remoteLease, item.localProcessLease]);
  const issueIdentities = snapshot.issues.items.map(item => JSON.stringify([item.code, item.modelRequestId, item.modelRequestLeaseId, item.taskId, item.agentRunId, item.routeId]));
  if (new Set(records.map(item => item.id)).size !== records.length || new Set(records.map(item => item.modelRequestId)).size !== records.length
      || new Set(records.map(item => item.remoteLease.requestId)).size !== records.length
      || new Set(leases.map(item => item.leaseId)).size !== leases.length || new Set(leases.map(item => item.sequence)).size !== leases.length
      || new Set(issueIdentities).size !== issueIdentities.length) {
    throw new Error('未决模型调用含重复原请求或租约，未展示为有效诊断。');
  }
  if (previous?.taskId === taskId) {
    if (previous.coreSessionId === snapshot.coreSessionId && (Date.parse(snapshot.capturedAt) < Date.parse(previous.capturedAt) || Date.parse(snapshot.reservations.capturedAt) < Date.parse(previous.reservations.capturedAt)
        || Date.parse(snapshot.issues.capturedAt) < Date.parse(previous.issues.capturedAt))) throw new Error('未决模型调用回执早于上次读取，未展示为有效诊断。');
    const originals = new Map(previous.reservations.items.map(item => [item.id, item]));
    const originalRequests = new Map(previous.reservations.items.map(item => [item.modelRequestId, item]));
    const originalGrants = new Map(previous.reservations.items.map(item => [item.remoteLease.requestId, item]));
    if (records.some(item => {
      const original = originals.get(item.id) || originalRequests.get(item.modelRequestId) || originalGrants.get(item.remoteLease.requestId);
      return original && (!sameOriginalReservation(original, item) || item.version < original.version || Date.parse(item.updatedAt) < Date.parse(original.updatedAt)
        || original.state === 'UNKNOWN' && (item.state === 'HELD' || original.unknownAt !== item.unknownAt)
        || original.version === item.version && (original.state !== item.state || original.updatedAt !== item.updatedAt));
    })) throw new Error('未决模型调用的原身份或版本不一致，未展示为有效诊断。请重新核对。');
  }
  return snapshot;
}
