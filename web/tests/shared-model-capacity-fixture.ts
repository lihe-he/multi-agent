import type { SharedModelCapacitySnapshot, SharedModelReservation } from '../src/shared-model-capacity';

export function emptySharedModelCapacity(): SharedModelCapacitySnapshot {
  return { protocolVersion: 1, scope: 'SAME_HOST_SHARED_API_CAPACITY', ledgerId: '01a23a11-2cb3-7941-a350-b84c820babfd', capturedAt: '2026-12-09T06:00:00Z',
    modelCapacity: 2, serviceCapacity: 1, usedModel: 0, total: 0, returned: 0, hasMore: false, items: [], localDataIdentity: 'a'.repeat(64), coreSessionId: 'current-shared-core', limit: 50 };
}

export function originalSharedModelCapacity(): SharedModelCapacitySnapshot {
  const snapshot = emptySharedModelCapacity();
  const items = [0, 1].map(index => {
    const taskId = `shared-task-${index}`, agentRunId = `shared-run-${index}`, routeId = `shared-route-${index}`;
    const item: SharedModelReservation = { leaseId: `shared-remote-lease-${index}`, requestId: `shared-original-request-${index}`, modelRequestId: `shared-model-request-${index}`,
      capacityKey: `service:${String(index + 1).repeat(64)}`, dataIdentity: (index ? 'b' : 'a').repeat(64), ownerCoreSessionId: `original-core-${index}`,
      state: index ? 'UNKNOWN' : 'HELD', version: index ? 3 : 2, localVersion: index ? 2 : 1, routeId, routeVersion: 7,
      createdAt: '2026-12-09T05:00:01Z', updatedAt: '2026-12-09T05:00:03Z', remoteLease: { leaseId: `shared-remote-lease-${index}`, requestId: `shared-original-request-${index}`,
        owner: { ownerId: `agent:${taskId}:${agentRunId}`, taskId, taskExecutionId: `shared-task-execution-${index}`, agentRunId, operationId: `shared-operation-${index}` },
        resources: { model: 1, [`route:${routeId}`]: 1 }, sequence: 2, grantedAt: '2026-12-09T05:00:00Z' } };
    return item;
  });
  return { ...snapshot, items, usedModel: 2, total: 2, returned: 2 };
}
