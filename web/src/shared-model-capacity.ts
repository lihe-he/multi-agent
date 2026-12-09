import type { ResourceLease } from './resource-diagnostics';
import { resourceDiagnosticLimit } from './resource-diagnostics';

export type SharedModelReservation = {
  leaseId: string; requestId: string; modelRequestId: string; capacityKey: string; dataIdentity: string; ownerCoreSessionId: string;
  state: 'PREPARED' | 'HELD' | 'UNKNOWN'; version: number; localVersion: number; routeId: string; routeVersion: number;
  remoteLease: ResourceLease; createdAt: string; updatedAt: string;
};
export type SharedModelCapacitySnapshot = {
  protocolVersion: 1; scope: 'SAME_HOST_SHARED_API_CAPACITY'; ledgerId: string; capturedAt: string;
  modelCapacity: 2; serviceCapacity: 1; usedModel: number; total: number; returned: number; hasMore: boolean;
  items: SharedModelReservation[]; localDataIdentity: string; coreSessionId: string; limit: number;
};

const object = (value: unknown): value is Record<string, unknown> => value !== null && typeof value === 'object' && !Array.isArray(value);
const integer = (value: unknown, minimum = 0): value is number => typeof value === 'number' && Number.isSafeInteger(value) && value >= minimum;
const identity = (value: unknown): value is string => typeof value === 'string' && value.length > 0 && value.length <= 4096 && !/\s/.test(value);
const keys = (value: Record<string, unknown>, expected: readonly string[]) => Object.keys(value).length === expected.length && expected.every(key => Object.hasOwn(value, key));
const digest = (value: unknown): value is string => typeof value === 'string' && /^[0-9a-f]{64}$/.test(value);

function timestamp(value: unknown): value is string {
  if (typeof value !== 'string' || !/^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(?:\.\d{1,9})?Z$/.test(value) || !Number.isFinite(Date.parse(value))) return false;
  return new Date(value).toISOString().slice(0, 19) === value.slice(0, 19);
}

function timeKey(value: string) {
  const [seconds, fraction = ''] = value.slice(0, -1).split('.');
  return `${seconds}.${fraction.padEnd(9, '0')}`;
}

function sameValues(left: object, right: object) {
  const first = left as Record<string, unknown>, second = right as Record<string, unknown>;
  return Object.keys(first).length === Object.keys(second).length && Object.keys(first).every(key => Object.hasOwn(second, key) && first[key] === second[key]);
}

function remoteLease(value: unknown, reservation: Record<string, unknown>): value is ResourceLease {
  if (!object(value) || !keys(value, ['leaseId', 'requestId', 'owner', 'resources', 'sequence', 'grantedAt'])
      || value.leaseId !== reservation.leaseId || value.requestId !== reservation.requestId || !integer(value.sequence, 1)
      || !timestamp(value.grantedAt) || timeKey(value.grantedAt) > timeKey(reservation.createdAt as string)
      || !object(value.owner) || !keys(value.owner, ['ownerId', 'taskId', 'taskExecutionId', 'agentRunId', 'operationId'])
      || !['ownerId', 'taskId', 'taskExecutionId', 'agentRunId'].every(key => identity((value.owner as Record<string, unknown>)[key]))
      || typeof value.owner.operationId !== 'string' || value.owner.operationId !== '' && !identity(value.owner.operationId)
      || value.owner.ownerId !== `agent:${value.owner.taskId}:${value.owner.agentRunId}` || !object(value.resources)) return false;
  return keys(value.resources, ['model', `route:${reservation.routeId}`]) && value.resources.model === 1 && value.resources[`route:${reservation.routeId}`] === 1;
}

const reservationKeys = ['leaseId', 'requestId', 'modelRequestId', 'capacityKey', 'dataIdentity', 'ownerCoreSessionId', 'state', 'version', 'localVersion', 'routeId', 'routeVersion', 'remoteLease', 'createdAt', 'updatedAt'] as const;
const originalKeys = ['leaseId', 'requestId', 'capacityKey', 'dataIdentity', 'ownerCoreSessionId', 'routeId', 'routeVersion', 'createdAt'] as const;
function reservation(value: unknown): value is SharedModelReservation {
  if (!object(value) || !keys(value, reservationKeys) || !['leaseId', 'requestId', 'ownerCoreSessionId', 'routeId'].every(key => identity(value[key]))
      || typeof value.routeId !== 'string' || value.routeId.includes(':') || !digest(value.dataIdentity)
      || typeof value.capacityKey !== 'string' || !/^service:[0-9a-f]{64}$/.test(value.capacityKey)
      || !['PREPARED', 'HELD', 'UNKNOWN'].includes(value.state as string) || !integer(value.version, 1) || !integer(value.localVersion) || !integer(value.routeVersion, 1)
      || !timestamp(value.createdAt) || !timestamp(value.updatedAt) || timeKey(value.updatedAt) < timeKey(value.createdAt)
      || !remoteLease(value.remoteLease, value)) return false;
  return value.state === 'PREPARED' ? value.modelRequestId === '' && value.localVersion === 0 && value.version === 1
    : identity(value.modelRequestId) && value.localVersion >= 1 && value.version >= 2;
}

function sameOriginal(left: SharedModelReservation, right: SharedModelReservation) {
  return originalKeys.every(key => left[key] === right[key]) && left.remoteLease.sequence === right.remoteLease.sequence
    && left.remoteLease.grantedAt === right.remoteLease.grantedAt && sameValues(left.remoteLease.owner, right.remoteLease.owner)
    && sameValues(left.remoteLease.resources, right.remoteLease.resources);
}

export function requireSharedModelCapacity(value: unknown, previous: SharedModelCapacitySnapshot | null = null): SharedModelCapacitySnapshot {
  if (!object(value) || !keys(value, ['protocolVersion', 'scope', 'ledgerId', 'capturedAt', 'modelCapacity', 'serviceCapacity', 'usedModel', 'total', 'returned', 'hasMore', 'items', 'localDataIdentity', 'coreSessionId', 'limit'])
      || value.protocolVersion !== 1 || value.scope !== 'SAME_HOST_SHARED_API_CAPACITY'
      || typeof value.ledgerId !== 'string' || !/^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/.test(value.ledgerId)
      || !timestamp(value.capturedAt) || !digest(value.localDataIdentity) || !identity(value.coreSessionId) || value.limit !== resourceDiagnosticLimit
      || value.modelCapacity !== 2 || value.serviceCapacity !== 1 || !integer(value.usedModel) || value.usedModel > value.modelCapacity
      || value.total !== value.usedModel || !integer(value.returned) || !Array.isArray(value.items) || value.returned !== value.items.length
      || value.returned !== Math.min(value.total as number, value.limit) || value.hasMore !== ((value.total as number) > value.returned)
      || !value.items.every(reservation)) {
    throw new Error('同机共享模型容量回执无效，未展示为有效诊断。请重新读取。');
  }
  const snapshot = value as SharedModelCapacitySnapshot, records = snapshot.items;
  const bound = records.filter(item => item.state !== 'PREPARED');
  if (records.some(item => timeKey(item.updatedAt) > timeKey(snapshot.capturedAt))
      || new Set(records.map(item => item.leaseId)).size !== records.length || new Set(records.map(item => item.requestId)).size !== records.length
      || new Set(records.map(item => item.capacityKey)).size !== records.length || new Set(bound.map(item => item.modelRequestId)).size !== bound.length) {
    throw new Error('同机共享模型容量的原身份、服务占用或采样时间不一致，未展示为有效诊断。');
  }
  if (previous) {
    if (snapshot.ledgerId !== previous.ledgerId || snapshot.localDataIdentity !== previous.localDataIdentity) throw new Error('同机共享模型账本或本目录身份已变化，请核对核心连接与原账本。');
    if (snapshot.coreSessionId === previous.coreSessionId && timeKey(snapshot.capturedAt) < timeKey(previous.capturedAt)) throw new Error('同机共享模型容量回执早于上次读取，未展示为有效诊断。');
    const originals = new Map(previous.items.map(item => [item.leaseId, item])), requests = new Map(previous.items.map(item => [item.requestId, item]));
    if (records.some(item => {
      const original = originals.get(item.leaseId) || requests.get(item.requestId);
      return original && (!sameOriginal(original, item) || item.version < original.version || item.localVersion < original.localVersion
        || timeKey(item.updatedAt) < timeKey(original.updatedAt) || original.state !== 'PREPARED' && original.modelRequestId !== item.modelRequestId
        || original.state === 'UNKNOWN' && item.state !== 'UNKNOWN' || original.state === 'HELD' && item.state === 'PREPARED'
        || original.version === item.version && (original.state !== item.state || original.localVersion !== item.localVersion || original.modelRequestId !== item.modelRequestId || original.updatedAt !== item.updatedAt));
    })) throw new Error('同机共享模型容量的原预约或版本已经变化，未展示为有效诊断。');
  }
  return snapshot;
}
