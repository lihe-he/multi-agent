import type { ExternalWaitSegment, ExternalWaitSnapshot, McpServiceHolder, McpServiceWaiter, PersistedMcpGate, PersistedProcessGate, RetainedMcpTransport, WorkspaceProtection } from '../src/external-waits';

const capturedAt = '2026-12-05T12:00:00Z';
function segment<T>(scope: string, coverage: string, items: T[] = []): ExternalWaitSegment<T> {
  return { scope, coverage, capturedAt, total: items.length, returned: items.length, hasMore: false, items };
}

export function emptyExternalWaits(): ExternalWaitSnapshot {
  return {
    protocolVersion: 1, scope: 'LOCAL_MCP_WAITS_AND_PERSISTED_GATES', capturedAt, coreSessionId: 'original-core', limit: 50,
    coverage: { atomicAcrossSegments: false, atomicWithServerLock: false, volatileWaitsRestored: false, osProcessesProbed: false, workspaceLocksProbed: false, remoteInternalsObserved: false, cycleDetectionScope: 'RESOURCE_MANAGER_ONLY' },
    segments: {
      serviceHolders: { ...segment<McpServiceHolder>('LOCAL_MCP_SERVICE_HOLDERS', 'REGISTERED_LIFECYCLE_OBSERVATIONS'), transitionCount: 0 },
      serviceWaiters: { ...segment<McpServiceWaiter>('LOCAL_MCP_SERVICE_WAITERS', 'REGISTERED_LIFECYCLE_OBSERVATIONS'), transitionCount: 0 },
      retainedTransports: segment<RetainedMcpTransport>('LOCAL_MCP_RETAINED_TRANSPORTS', 'LAST_RECORDED_LOCAL_STOP_FACTS'),
      mcpGates: segment<PersistedMcpGate>('PERSISTED_MCP_OPERATION_GATES', 'ORIGINAL_PERSISTED_OPERATION_STATE'),
      processGates: segment<PersistedProcessGate>('PERSISTED_PROCESS_RECOVERY_CANDIDATES', 'PERSISTED_RECORDS_ONLY_OS_NOT_PROBED'),
      workspaceProtections: segment<WorkspaceProtection>('PERSISTED_WORKSPACE_WRITE_PROTECTIONS', 'PERSISTED_PROTECTION_AND_HISTORICAL_GRANT_ONLY'),
    },
  };
}

export function originalExternalWaits(): ExternalWaitSnapshot {
  const value = emptyExternalWaits();
  const source = { taskId: 'original-task', projectId: 'original-project', taskExecutionId: 'original-execution', agentRunId: 'original-agent', modelRequestId: 'original-model-request', toolCallId: 'original-tool-call', workspaceWriteLeaseId: 'original-write-protection', definitionVersion: 2, bindingVersion: 3, operationId: 'original-worker-operation' };
  const owner = { ownerId: 'mcp-invocation:original-holder', taskId: source.taskId, taskExecutionId: source.taskExecutionId, agentRunId: source.agentRunId, operationId: 'original-mcp-operation' };
  const holder: McpServiceHolder = {
    invocationId: 'original-holder', invocationKind: 'FIXED_TASK', serverId: 'original-server', serverIdentity: 'original-server-identity', serverConfigVersion: 4,
    owner, source, operationId: owner.operationId, registeredAt: '2026-12-05T11:59:00Z', acquiredAt: '2026-12-05T11:59:01Z',
    resourceLease: { leaseId: 'original-rm-lease', requestId: 'original-rm-request', owner, resources: { tool: 1, 'mcp:original-server': 1 }, sequence: 8, grantedAt: '2026-12-05T11:59:02Z' },
  };
  value.segments.serviceHolders = { ...value.segments.serviceHolders, total: 1, returned: 1, items: [holder] };
  value.segments.serviceWaiters = { ...value.segments.serviceWaiters, total: 1, returned: 1, items: [{
    ...holder, invocationId: 'original-waiter', operationId: '', owner: { ...owner, ownerId: 'mcp-invocation:original-waiter', taskId: 'waiting-task', operationId: '' },
    source: { ...source, taskId: 'waiting-task' }, registeredAt: '2026-12-05T11:59:10Z', waitingSince: '2026-12-05T11:59:11Z', holderInvocationId: holder.invocationId, resourceLease: null,
  }].map(({ acquiredAt: _acquiredAt, ...item }) => item) };
  value.segments.retainedTransports = { ...value.segments.retainedTransports, total: 1, returned: 1, items: [{
    invocationId: holder.invocationId, invocationKind: holder.invocationKind, serverId: holder.serverId, serverIdentity: holder.serverIdentity, serverConfigVersion: holder.serverConfigVersion,
    owner, source, operationId: holder.operationId, resourceLease: holder.resourceLease!, closeRequested: true, closeRequestedAt: '2026-12-05T11:59:20Z', stopConfirmed: true, stopObservedAt: '2026-12-05T11:59:21Z', capacityReleased: false,
  }] };
  value.segments.mcpGates = { ...value.segments.mcpGates, total: 1, returned: 1, items: [{
    operationId: holder.operationId, serverId: holder.serverId, serverIdentity: holder.serverIdentity, serverConfigVersion: null, state: 'UNKNOWN', dispatchState: 'UNKNOWN', stopState: 'CONFIRMED', canReconcile: true, createdAt: '', source,
  }] };
  value.segments.processGates = { ...value.segments.processGates, total: 1, returned: 1, items: [{
    processSessionId: 'original-process-session', type: 'MCP_STDIO', state: 'UNKNOWN', launchPhase: 'STARTED', launchReceipt: 'RECEIVED', coverage: 'OBSERVED_ONLY',
    ownerCoreSessionId: 'old-core', ownerCorePid: 120, ownerCoreStartedAt: '2026-12-05T11:00:00Z', currentCoreSession: false, observedProcessesStopped: null, createdAt: '', source,
    recordedProcessCount: 1, recordedProcesses: [{ id: 'original-process-observation', sessionId: 'original-process-session', pid: 456, processStartedAt: '2026-12-05T11:10:00Z', origin: 'OS_OBSERVATION', role: 'ROOT', observedFromPid: 120, observedFromStartedAt: '', recordedAt: '' }], processesTruncated: false,
  }] };
  value.segments.workspaceProtections = { ...value.segments.workspaceProtections, total: 1, returned: 1, items: [{
    workspaceWriteLeaseId: source.workspaceWriteLeaseId, state: 'UNKNOWN', protectionReleased: false, scopePath: 'D:/original-task/work', scopeKey: 'original-scope', ownerCoreSessionId: 'old-core', ownerCorePid: 120, ownerCoreStartedAt: '', createdAt: '', grantedAt: '', lostAt: '', source,
    recordedGrant: { state: 'GRANTED', lockValid: true, lockPath: 'D:/original-task/writer.lock', manifestPath: 'D:/original-task/writer.json', fileKey: 'original-file', executorPid: 456, processStartedAt: '2026-12-05T11:10:00Z' },
  }] };
  return value;
}
