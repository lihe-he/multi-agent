import assert from 'node:assert/strict';

function text(value, field) {
  assert.equal(typeof value, 'string', `${field} must be a string`);
  assert.ok(value.trim(), `${field} must identify an original value`);
}

function positiveInteger(value, field) {
  assert.ok(Number.isSafeInteger(value) && value > 0, `${field} must be a positive integer`);
}

function instant(value, field) {
  text(value, field);
  assert.ok(Number.isFinite(Date.parse(value)), `${field} must be an instant`);
}

function completeSegment(segment, scope, field) {
  assert.ok(segment && typeof segment === 'object', `${field} must be present`);
  assert.equal(segment.scope, scope);
  instant(segment.capturedAt, `${field}.capturedAt`);
  assert.ok(Number.isSafeInteger(segment.total) && segment.total >= 0, `${field}.total must be nonnegative`);
  assert.ok(Array.isArray(segment.items), `${field}.items must be an array`);
  assert.equal(segment.returned, segment.items.length);
  assert.equal(segment.hasMore, segment.total > segment.returned);
  assert.equal(segment.hasMore, false, `${field} must not be truncated before task reconciliation`);
  assert.equal(segment.total, segment.returned);
  assert.ok(segment.returned <= 200, `${field} exceeds the requested limit`);
}

function pairedGrant(reservation) {
  const remote = reservation.remoteLease, local = reservation.localProcessLease;
  assert.ok(remote && local, 'Both original grant snapshots must be retained');
  text(remote.leaseId, 'remoteLease.leaseId');
  text(local.leaseId, 'localProcessLease.leaseId');
  assert.equal(remote.leaseId, reservation.id);
  assert.notEqual(remote.leaseId, local.leaseId);
  text(remote.requestId, 'remoteLease.requestId');
  assert.equal(local.requestId, remote.requestId);
  assert.deepEqual(remote.resources, { model: 1, [`route:${reservation.routeId}`]: 1 });
  assert.deepEqual(local.resources, { process: 1 });
  assert.deepEqual(local.owner, remote.owner);
  const owner = remote.owner;
  assert.ok(owner && typeof owner === 'object');
  assert.equal(owner.taskId, reservation.taskId);
  assert.equal(owner.taskExecutionId, reservation.taskExecutionId);
  assert.equal(owner.agentRunId, reservation.agentRunId);
  assert.equal(owner.ownerId, `agent:${reservation.taskId}:${reservation.agentRunId}`);
  assert.equal(typeof owner.operationId, 'string');
  positiveInteger(remote.sequence, 'remoteLease.sequence');
  positiveInteger(local.sequence, 'localProcessLease.sequence');
  assert.ok(local.sequence < remote.sequence, 'The original local grant precedes the remote sequence watermark');
  instant(remote.grantedAt, 'remoteLease.grantedAt');
  assert.equal(local.grantedAt, remote.grantedAt);
}

export async function readModelRequestLeaseSnapshot(api, taskId) {
  text(taskId, 'taskId');
  const snapshot = await api(`/tasks/${encodeURIComponent(taskId)}/model-request-leases?limit=200`);
  assert.equal(snapshot.protocolVersion, 1);
  assert.equal(snapshot.scope, 'PERSISTED_API_MODEL_RESERVATIONS');
  assert.equal(snapshot.taskId, taskId);
  instant(snapshot.capturedAt, 'capturedAt');
  text(snapshot.coreSessionId, 'coreSessionId');
  completeSegment(snapshot.reservations, 'PERSISTED_UNRELEASED_API_MODEL_RESERVATIONS', 'reservations');
  completeSegment(snapshot.issues, 'API_MODEL_RESERVATION_RECOVERY_ISSUES', 'issues');
  assert.equal(snapshot.issues.total, 0, 'Recovery issues require their own explicit resolution');
  const leaseIds = new Set(), requestIds = new Set(), aggregateRequestIds = new Set();
  for (const reservation of snapshot.reservations.items) {
    assert.equal(reservation.schemaVersion, 1);
    assert.equal(reservation.taskId, taskId);
    assert.equal(reservation.engine, 'API');
    assert.equal(reservation.unit, 'API_REQUEST');
    assert.ok(['HELD', 'UNKNOWN'].includes(reservation.state));
    for (const field of ['id', 'modelRequestId', 'taskExecutionId', 'dispatchActionId', 'agentRunId', 'routeId']) text(reservation[field], field);
    assert.ok(!/[\s:]/u.test(reservation.routeId), 'routeId must be the original stable route ID');
    positiveInteger(reservation.version, 'version');
    positiveInteger(reservation.routeVersion, 'routeVersion');
    pairedGrant(reservation);
    assert.equal(leaseIds.has(reservation.id), false, 'Duplicate remote lease');
    assert.equal(requestIds.has(reservation.modelRequestId), false, 'Duplicate model request');
    assert.equal(aggregateRequestIds.has(reservation.remoteLease.requestId), false, 'Duplicate aggregate resource request');
    leaseIds.add(reservation.id);
    requestIds.add(reservation.modelRequestId);
    aggregateRequestIds.add(reservation.remoteLease.requestId);
  }
  return snapshot;
}

export async function modelRequestReconciliations(api, taskId, note) {
  text(note, 'note');
  const snapshot = await readModelRequestLeaseSnapshot(api, taskId);
  return snapshot.reservations.items.map(reservation => ({
    modelRequestId: reservation.modelRequestId,
    modelRequestLeaseId: reservation.id,
    expectedVersion: reservation.version,
    remoteExecutionChecked: true,
    note
  }));
}

export async function modelRequestReconciliationBody(api, taskId, body) {
  assert.ok(body && typeof body === 'object', 'Original process and effect confirmations are required');
  assert.equal(body.processesStopped, true);
  assert.equal(body.sideEffectsChecked, true);
  return { ...body, modelRequestReconciliations: await modelRequestReconciliations(api, taskId, body.note) };
}
