export type ResourceCounts = Record<string, number>;
export type ResourceOwner = { ownerId: string; taskId: string; taskExecutionId: string; agentRunId: string; operationId: string };
export type ResourceLease = { leaseId: string; requestId: string; owner: ResourceOwner; resources: ResourceCounts; sequence: number; grantedAt: string };
export type ResourceRequest = { requestId: string; owner: ResourceOwner; resources: ResourceCounts; sequence: number; queuedAt: string };
export type ResourceDependencyWait = { waitId: string; owner: ResourceOwner; target: ResourceOwner; reason: string; sequence: number; since: string };
export type BlockedResourceRequest = { requestId: string; owner: ResourceOwner; missing: ResourceCounts; holders: ResourceLease[]; holderCount: number };
export type ResourceCycleEdge = { owner: ResourceOwner; target: ResourceOwner; kind: 'RESOURCE' | 'DEPENDENCY'; waitId: string; resources: string[]; leaseIds: string[] };
export type RejectedResourceCycle = { rejectedId: string; rejectedKind: 'RESOURCE' | 'DEPENDENCY'; owner: ResourceOwner; edges: ResourceCycleEdge[]; edgeCount: number; detectedAt: string };
export type ResourceDiagnosticList<T> = { total: number; items: T[] };
export type ResourceDiagnosticSnapshot = {
  protocolVersion: 1; scope: 'LOCAL_LEASES_AND_TEAM_DEPENDENCIES'; capturedAt: string; capacities: ResourceCounts; used: ResourceCounts;
  holders: ResourceDiagnosticList<ResourceLease>; waiters: ResourceDiagnosticList<ResourceRequest>;
  dependencyWaits: ResourceDiagnosticList<ResourceDependencyWait>; blocked: ResourceDiagnosticList<BlockedResourceRequest>;
  rejectedCycles: ResourceDiagnosticList<RejectedResourceCycle>;
  admission?: { blocked: boolean; reason: string };
};

export const resourceDiagnosticLimit = 50;
const object = (value: unknown): value is Record<string, unknown> => value !== null && typeof value === 'object' && !Array.isArray(value);
const integer = (value: unknown, minimum = 0): value is number => typeof value === 'number' && Number.isSafeInteger(value) && value >= minimum;
const text = (value: unknown): value is string => typeof value === 'string' && !!value.trim();
const timestamp = (value: unknown): value is string => text(value) && Number.isFinite(Date.parse(value));
const strings = (value: unknown): value is string[] => Array.isArray(value) && value.every(text);
const owner = (value: unknown): value is ResourceOwner => object(value) && text(value.ownerId)
  && ['taskId', 'taskExecutionId', 'agentRunId', 'operationId'].every(key => typeof value[key] === 'string');
const counts = (value: unknown, minimum = 1): value is ResourceCounts => object(value)
  && Object.entries(value).every(([key, count]) => !!key.trim() && key === key.trim() && integer(count, minimum));
const lease = (value: unknown): value is ResourceLease => object(value) && text(value.leaseId) && text(value.requestId)
  && owner(value.owner) && counts(value.resources) && integer(value.sequence, 1) && timestamp(value.grantedAt);
const request = (value: unknown): value is ResourceRequest => object(value) && text(value.requestId)
  && owner(value.owner) && counts(value.resources) && integer(value.sequence, 1) && timestamp(value.queuedAt);
const dependency = (value: unknown): value is ResourceDependencyWait => object(value) && text(value.waitId)
  && owner(value.owner) && owner(value.target) && typeof value.reason === 'string' && integer(value.sequence, 1) && timestamp(value.since);

function boundedItems(value: unknown, total: unknown, validate: (entry: unknown) => boolean, limit: number) {
  return integer(total) && Array.isArray(value) && value.length === Math.min(total, limit) && value.every(validate);
}

function blocked(value: unknown, limit: number): value is BlockedResourceRequest {
  return object(value) && text(value.requestId) && owner(value.owner) && counts(value.missing) && Object.keys(value.missing).length > 0
    && boundedItems(value.holders, value.holderCount, lease, limit);
}

function edge(value: unknown): value is ResourceCycleEdge {
  return object(value) && owner(value.owner) && owner(value.target) && text(value.waitId) && strings(value.resources) && strings(value.leaseIds)
    && value.resources.length <= resourceDiagnosticLimit && value.leaseIds.length <= resourceDiagnosticLimit
    && (value.kind === 'RESOURCE' && value.resources.length > 0 && value.leaseIds.length > 0
      || value.kind === 'DEPENDENCY' && value.resources.length === 0 && value.leaseIds.length === 0);
}

function cycle(value: unknown, limit: number): value is RejectedResourceCycle {
  return object(value) && text(value.rejectedId) && (value.rejectedKind === 'RESOURCE' || value.rejectedKind === 'DEPENDENCY') && owner(value.owner)
    && integer(value.edgeCount, 1) && boundedItems(value.edges, value.edgeCount, edge, limit) && timestamp(value.detectedAt);
}

function list(value: unknown, validate: (entry: unknown) => boolean, id: string, limit: number) {
  if (!object(value) || !boundedItems(value.items, value.total, validate, limit)) return false;
  const identifiers = (value.items as Record<string, unknown>[]).map(item => item[id]);
  return new Set(identifiers).size === identifiers.length;
}

export function requireResourceDiagnostics(value: unknown, previousCapturedAt = ''): ResourceDiagnosticSnapshot {
  const limit = resourceDiagnosticLimit;
  if (!object(value) || value.protocolVersion !== 1 || value.scope !== 'LOCAL_LEASES_AND_TEAM_DEPENDENCIES' || !timestamp(value.capturedAt)
      || !counts(value.capacities) || !counts(value.used, 0)
      || !list(value.holders, lease, 'leaseId', limit) || !list(value.waiters, request, 'requestId', limit)
      || !list(value.dependencyWaits, dependency, 'waitId', limit) || !list(value.blocked, entry => blocked(entry, limit), 'requestId', limit)
      || !list(value.rejectedCycles, entry => cycle(entry, limit), 'rejectedId', limit)
      || (value.admission !== undefined && (!object(value.admission) || typeof value.admission.blocked !== 'boolean'
        || typeof value.admission.reason !== 'string' || (value.admission.blocked && !text(value.admission.reason))))) {
    throw new Error('资源诊断回执无效，未展示为有效快照。请重新读取。');
  }
  const capacities = value.capacities;
  if (Object.entries(value.used).some(([resource, count]) => !Object.hasOwn(capacities, resource) || count > capacities[resource])) {
    throw new Error('资源占用与容量不一致，未展示为有效快照。');
  }
  if (previousCapturedAt && Date.parse(value.capturedAt) < Date.parse(previousCapturedAt)) {
    throw new Error('资源诊断回执早于上次读取，未展示为有效快照。请重新读取。');
  }
  const snapshot = value as ResourceDiagnosticSnapshot;
  const displayed = new Map<string, number>();
  for (const holder of snapshot.holders.items) {
    for (const [resource, count] of Object.entries(holder.resources)) displayed.set(resource, (displayed.get(resource) || 0) + count);
  }
  if (Array.from(displayed).some(([resource, count]) => !Object.hasOwn(snapshot.used, resource) || count > snapshot.used[resource])
      || snapshot.holders.total === snapshot.holders.items.length && Object.entries(snapshot.used).some(([resource, count]) => count !== (displayed.get(resource) || 0))) {
    throw new Error('持有租约与登记占用不一致，未展示为有效快照。');
  }
  return snapshot;
}
