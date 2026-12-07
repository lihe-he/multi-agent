import type { ModelRequestLeaseSnapshot, ModelRequestReservation } from '../src/model-request-leases';

export function emptyModelRequestLeases(taskId = ''): ModelRequestLeaseSnapshot {
  const capturedAt = '2026-12-05T12:00:00Z';
  return {
    protocolVersion: 1, scope: 'PERSISTED_API_MODEL_RESERVATIONS', capturedAt, coreSessionId: 'current-model-core', taskId,
    admission: { blocked: false, reason: '' }, recovery: { state: 'READY', reason: '' },
    coverage: { atomicWithResourceManager: false, atomicWithExternalWaits: false, osProcessesProbed: false, providerStateProbed: false, billingProbed: false, localProcessRestored: false, scope: 'SINGLE_DATA_DIR' },
    reservations: { scope: 'PERSISTED_UNRELEASED_API_MODEL_RESERVATIONS', capturedAt, total: 0, returned: 0, hasMore: false, items: [] },
    issues: { scope: 'API_MODEL_RESERVATION_RECOVERY_ISSUES', capturedAt, total: 0, returned: 0, hasMore: false, items: [] },
  };
}

export function originalModelRequestReservation(index = 0, taskId = 'model-task'): ModelRequestReservation {
  const owner = { ownerId: `agent:${taskId}:original-run-${index}`, taskId, taskExecutionId: 'original-root-attempt', agentRunId: `original-run-${index}`, operationId: `original-operation-${index}` };
  const grantedAt = '2026-12-05T10:00:00Z', routeId = `original-route-${index}`;
  return {
    id: `original-remote-lease-${index}`, schemaVersion: 1, version: 4, modelRequestId: `original-model-request-${index}`, taskId, rootTaskId: taskId,
    projectId: 'model-project', taskExecutionId: owner.taskExecutionId, dispatchActionId: 'original-dispatch-action', agentRunId: owner.agentRunId, routeId, routeVersion: 3,
    engine: 'API', unit: 'API_REQUEST', state: 'UNKNOWN', createdAt: grantedAt, updatedAt: '2026-12-05T10:01:00Z', unknownAt: '2026-12-05T10:01:00.000000001Z',
    source: { operationKind: 'MODEL_REQUEST', operationId: owner.operationId, ownerCoreSessionId: 'original-core-session', workerLeaseId: 'original-worker-lease', workerId: 'original-worker', workerEpoch: 17,
      executorPid: 43001, corePid: 43000, bindingVersion: 7, definitionVersion: 6, depth: 2, expectedBaseVersion: 5, processStartedAt: '2026-12-05T09:00:00Z', processSessionId: 'original-process-session',
      repositoryBindingId: 'original-binding', executionNodeId: 'original-node', teamId: 'original-team', workflowRunId: 'original-workflow', workflowNodeId: 'original-node-id', workflowNodeAttemptId: 'original-node-attempt' },
    remoteLease: { leaseId: `original-remote-lease-${index}`, requestId: `original-aggregate-request-${index}`, owner: { ...owner }, resources: { model: 1, [`route:${routeId}`]: 1 }, sequence: index * 2 + 2, grantedAt },
    localProcessLease: { leaseId: `original-local-lease-${index}`, requestId: `original-aggregate-request-${index}`, owner: { ...owner }, resources: { process: 1 }, sequence: index * 2 + 1, grantedAt },
  };
}

export function originalModelRequestLeases(taskId = '', count = 1): ModelRequestLeaseSnapshot {
  const snapshot = emptyModelRequestLeases(taskId);
  snapshot.reservations.items = Array.from({ length: count }, (_, index) => originalModelRequestReservation(index, taskId || 'model-task'));
  snapshot.reservations.returned = count; snapshot.reservations.total = count;
  return snapshot;
}
