import { expect, test } from '@playwright/test';
import { requireModelRequestLeases } from '../src/model-request-leases';
import { emptyModelRequestLeases, originalModelRequestLeases } from './model-request-leases-fixture';

test('模型预约接受有效空段与原双授予，来源数值不强制转为文本', () => {
  const empty = emptyModelRequestLeases(); expect(requireModelRequestLeases(empty)).toEqual(empty);
  const original = originalModelRequestLeases(), snapshot = requireModelRequestLeases(original), item = snapshot.reservations.items[0];
  for (const key of ['workerEpoch', 'executorPid', 'corePid', 'bindingVersion', 'definitionVersion', 'depth', 'expectedBaseVersion'] as const) expect(typeof item.source[key]).toBe('number');
  expect(item.remoteLease.requestId).toBe(item.localProcessLease.requestId);
  expect(item.remoteLease.leaseId).not.toBe(item.localProcessLease.leaseId);
  expect(item.localProcessLease.sequence).toBeLessThan(item.remoteLease.sequence);
  expect(requireModelRequestLeases(originalModelRequestLeases('model-task', 200), { taskId: 'model-task', limit: 200 }).reservations.returned).toBe(200);
});

test('模型预约保留生产 UNKNOWN 时间，恢复原身份时不改写或丢失原时间', () => {
  const previous = originalModelRequestLeases(), reservation = previous.reservations.items[0];
  expect(requireModelRequestLeases(previous).reservations.items[0].unknownAt).toBe('2026-12-05T10:01:00.000000001Z');
  const restored = structuredClone(previous); restored.coreSessionId = 'restarted-core';
  expect(requireModelRequestLeases(restored, { previous }).reservations.items[0].unknownAt).toBe(reservation.unknownAt);
  restored.reservations.items[0].version++;
  restored.reservations.items[0].unknownAt = '2026-12-05T10:01:00.000000002Z';
  expect(() => requireModelRequestLeases(restored, { previous })).toThrow(/原身份或版本/);
  delete restored.reservations.items[0].unknownAt;
  expect(() => requireModelRequestLeases(restored, { previous })).toThrow(/原身份或版本/);
  const withoutTimestamp = structuredClone(previous); delete withoutTimestamp.reservations.items[0].unknownAt;
  expect(requireModelRequestLeases(withoutTimestamp).reservations.items[0].unknownAt).toBeUndefined();
  const held = structuredClone(withoutTimestamp); held.reservations.items[0].state = 'HELD'; held.reservations.items[0].version--;
  expect(requireModelRequestLeases(previous, { previous: held }).reservations.items[0].unknownAt).toBe(reservation.unknownAt);
});

for (const [name, change] of [
  ['非对象', () => []],
  ['协议版本', (value: any) => { value.protocolVersion = 2; }],
  ['范围', (value: any) => { value.scope = 'ALL_PROVIDER_REQUESTS'; }],
  ['空核心会话', (value: any) => { value.coreSessionId = ''; }],
  ['混入任务范围', (value: any) => { value.taskId = 'another-task'; }],
  ['扩展顶层字段', (value: any) => { value.authorization = 'must-not-appear'; }],
  ['声称探测供应商', (value: any) => { value.coverage.providerStateProbed = true; }],
  ['源数值字符串', (value: any) => { value.reservations.items[0].source.workerEpoch = '17'; }],
  ['来源负数', (value: any) => { value.reservations.items[0].source.depth = -1; }],
  ['来源越界数值', (value: any) => { value.reservations.items[0].source.corePid = Number.MAX_SAFE_INTEGER + 1; }],
  ['混入凭据字段', (value: any) => { value.reservations.items[0].source.claimToken = 'not-allowed'; }],
  ['零记录版本', (value: any) => { value.reservations.items[0].version = 0; }],
  ['非整型路由版本', (value: any) => { value.reservations.items[0].routeVersion = 1.5; }],
  ['错误实体版', (value: any) => { value.reservations.items[0].schemaVersion = 2; }],
  ['已释放历史混入未决', (value: any) => { value.reservations.items[0].state = 'RELEASED'; }],
  ['非API单位', (value: any) => { value.reservations.items[0].unit = 'CLI_SESSION'; }],
  ['无时区时间', (value: any) => { value.capturedAt = '2026-12-05T12:00:00'; }],
  ['不存在的日期', (value: any) => { value.reservations.items[0].createdAt = '2026-02-31T10:00:00Z'; }],
  ['更新时间回退', (value: any) => { value.reservations.items[0].updatedAt = '2026-12-04T10:00:00Z'; }],
  ['非文本未知时间', (value: any) => { value.reservations.items[0].unknownAt = 123; }],
  ['空未知时间', (value: any) => { value.reservations.items[0].unknownAt = ''; }],
  ['无时区未知时间', (value: any) => { value.reservations.items[0].unknownAt = '2026-12-05T10:01:00'; }],
  ['未知时间早于创建', (value: any) => { value.reservations.items[0].unknownAt = '2026-12-04T10:00:00Z'; }],
  ['HELD混入未知时间', (value: any) => { value.reservations.items[0].state = 'HELD'; }],
  ['子段采样超过组装时间', (value: any) => { value.issues.capturedAt = '2026-12-06T10:00:00Z'; }],
  ['错误子段范围', (value: any) => { value.reservations.scope = 'ALL_RESERVATIONS'; }],
  ['返回数不符', (value: any) => { value.reservations.returned = 0; }],
  ['错误截断标记', (value: any) => { value.reservations.total = 2; }],
  ['返回条目超过请求边界', (value: any) => Object.assign(value, originalModelRequestLeases('', 51))],
  ['负总量', (value: any) => { value.issues.total = -1; }],
  ['伪造空远端资源', (value: any) => { value.reservations.items[0].remoteLease.resources = {}; }],
  ['远端附带process', (value: any) => { value.reservations.items[0].remoteLease.resources.process = 1; }],
  ['本地附带model', (value: any) => { value.reservations.items[0].localProcessLease.resources.model = 1; }],
  ['错误原路由', (value: any) => { value.reservations.items[0].routeId = 'another-route'; }],
  ['包含冒号的路由', (value: any) => { value.reservations.items[0].routeId = 'route:original'; }],
  ['错误远端编号', (value: any) => { value.reservations.items[0].id = 'another-lease'; }],
  ['两租约同编号', (value: any) => { value.reservations.items[0].localProcessLease.leaseId = value.reservations.items[0].id; }],
  ['两租约不同原申请', (value: any) => { value.reservations.items[0].localProcessLease.requestId = 'another-request'; }],
  ['两租约不同主体', (value: any) => { value.reservations.items[0].localProcessLease.owner.operationId = 'another-operation'; }],
  ['两租约不同授予时间', (value: any) => { value.reservations.items[0].localProcessLease.grantedAt = '2026-12-05T10:00:01Z'; }],
  ['原运行不匹配', (value: any) => { value.reservations.items[0].agentRunId = 'another-run'; }],
  ['本地序号未先于远端', (value: any) => { value.reservations.items[0].localProcessLease.sequence = 3; }],
  ['重复原请求', (value: any) => { const other = originalModelRequestLeases('', 2).reservations.items[1]; other.modelRequestId = value.reservations.items[0].modelRequestId; value.reservations.items.push(other); value.reservations.total = 2; value.reservations.returned = 2; }],
  ['重复原RM申请', (value: any) => { const other = originalModelRequestLeases('', 2).reservations.items[1]; other.remoteLease.requestId = other.localProcessLease.requestId = value.reservations.items[0].remoteLease.requestId; value.reservations.items.push(other); value.reservations.total = 2; value.reservations.returned = 2; }],
  ['跨预约同租约', (value: any) => { const other = originalModelRequestLeases('', 2).reservations.items[1]; other.localProcessLease.leaseId = value.reservations.items[0].remoteLease.leaseId; value.reservations.items.push(other); value.reservations.total = 2; value.reservations.returned = 2; }],
  ['跨预约同原序号', (value: any) => { const other = originalModelRequestLeases('', 2).reservations.items[1]; other.localProcessLease.sequence = value.reservations.items[0].localProcessLease.sequence; value.reservations.items.push(other); value.reservations.total = 2; value.reservations.returned = 2; }],
] as const) {
  test(`模型预约严格拒绝${name}`, () => {
    const value = originalModelRequestLeases(), replacement = change(value);
    expect(() => requireModelRequestLeases(Array.isArray(replacement) ? replacement : value)).toThrow(/无效|不一致|重复/);
  });
}

test('恢复问题必须保留阻塞门禁，重复问题和跨任务来源不能通过', () => {
  const value = emptyModelRequestLeases('model-task');
  const issue = { code: 'LEGACY_GRANT_MISSING', modelRequestId: 'legacy-request', modelRequestLeaseId: '', taskId: 'model-task', agentRunId: 'legacy-run', routeId: 'legacy-route', reason: '旧未决请求缺少原授予。' };
  value.issues = { ...value.issues, total: 1, returned: 1, items: [issue] };
  expect(() => requireModelRequestLeases(value, { taskId: 'model-task', limit: 200 })).toThrow(/不一致/);
  value.admission = { blocked: true, reason: '缺少原授予' }; value.recovery = { state: 'BLOCKED', reason: '需要检查历史记录' };
  expect(requireModelRequestLeases(value, { taskId: 'model-task', limit: 200 }).issues.total).toBe(1);
  value.issues.items.push({ ...issue }); value.issues.total = value.issues.returned = 2;
  expect(() => requireModelRequestLeases(value, { taskId: 'model-task', limit: 200 })).toThrow(/重复/);
  const crossed = originalModelRequestLeases('model-task'); crossed.reservations.items[0] = originalModelRequestLeases('another-task').reservations.items[0];
  expect(() => requireModelRequestLeases(crossed, { taskId: 'model-task', limit: 200 })).toThrow(/不一致/);
});

test('原租约身份、版本和未决状态不能随刷新回退，跨核心会话仅重建时间基线', () => {
  const previous = originalModelRequestLeases(), value = structuredClone(previous);
  value.reservations.items[0].version = 3;
  expect(() => requireModelRequestLeases(value, { previous })).toThrow(/原身份或版本/);
  value.reservations.items[0].version = 5; value.reservations.items[0].routeVersion = 4;
  expect(() => requireModelRequestLeases(value, { previous })).toThrow(/原身份或版本/);
  value.reservations.items[0].routeVersion = 3; value.reservations.items[0].state = 'HELD'; delete value.reservations.items[0].unknownAt;
  expect(() => requireModelRequestLeases(value, { previous })).toThrow(/原身份或版本/);
  value.reservations.items[0].state = 'UNKNOWN'; value.reservations.items[0].unknownAt = previous.reservations.items[0].unknownAt;
  expect(requireModelRequestLeases(value, { previous }).reservations.items[0].version).toBe(5);
  value.capturedAt = value.reservations.capturedAt = value.issues.capturedAt = '2026-12-04T12:00:00Z';
  expect(() => requireModelRequestLeases(value, { previous })).toThrow(/早于上次读取/);
  value.coreSessionId = 'restarted-core'; expect(requireModelRequestLeases(value, { previous }).coreSessionId).toBe('restarted-core');
  value.reservations.items[0].remoteLease.leaseId = value.reservations.items[0].id = 'fabricated-restart-lease';
  expect(() => requireModelRequestLeases(value, { previous })).toThrow(/原身份或版本/);
});

test('有界分页保留真实总量，非法请求边界和记录超过边界均被拒绝', () => {
  const value = originalModelRequestLeases('', 50); value.reservations.total = 70; value.reservations.hasMore = true;
  expect(requireModelRequestLeases(value).reservations).toMatchObject({ total: 70, returned: 50, hasMore: true });
  for (const limit of [0, 201, 1.5, Number.NaN]) expect(() => requireModelRequestLeases(emptyModelRequestLeases(), { limit })).toThrow(/无效/);
  expect(() => requireModelRequestLeases(originalModelRequestLeases('model-task', 201), { taskId: 'model-task', limit: 200 })).toThrow(/无效/);
  const omitted = originalModelRequestLeases(); omitted.reservations.items[0].source = {};
  expect(requireModelRequestLeases(omitted).reservations.items[0].source).toEqual({});
});
