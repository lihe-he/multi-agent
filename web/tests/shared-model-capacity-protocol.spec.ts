import { expect, test } from '@playwright/test';
import { requireSharedModelCapacity } from '../src/shared-model-capacity';
import { emptySharedModelCapacity, originalSharedModelCapacity } from './shared-model-capacity-fixture';

test('共享回执接受真实双目录来源及不同核心重复的授予序号', () => {
  const snapshot = originalSharedModelCapacity();
  expect(requireSharedModelCapacity(snapshot)).toEqual(snapshot);
  expect(requireSharedModelCapacity(emptySharedModelCapacity()).usedModel).toBe(0);
  const prepared = originalSharedModelCapacity();
  Object.assign(prepared.items[0], { state: 'PREPARED', version: 1, localVersion: 0, modelRequestId: '' });
  expect(requireSharedModelCapacity(prepared).items[0].state).toBe('PREPARED');
  const recovered = originalSharedModelCapacity();
  Object.assign(recovered.items[0], { state: 'UNKNOWN', version: 3, localVersion: 1 });
  expect(requireSharedModelCapacity(recovered).items[0].localVersion).toBe(1);
});

for (const [name, change] of [
  ['协议', (value: any) => { value.protocolVersion = 2; }],
  ['范围', (value: any) => { value.scope = 'SINGLE_DATA_DIR'; }],
  ['额外字段', (value: any) => { value.apiKey = 'not-a-diagnostic-field'; }],
  ['账本身份', (value: any) => { value.ledgerId = 'unknown'; }],
  ['目录摘要', (value: any) => { value.localDataIdentity = 'relative/path'; }],
  ['模型超量', (value: any) => { value.usedModel = value.total = 3; }],
  ['容量定义', (value: any) => { value.serviceCapacity = 2; }],
  ['总量不一致', (value: any) => { value.usedModel = 1; }],
  ['遗漏记录', (value: any) => { value.items.pop(); value.returned = 1; value.hasMore = true; }],
  ['错误截断', (value: any) => { value.hasMore = true; }],
  ['错误limit', (value: any) => { value.limit = 200; }],
  ['重复租约', (value: any) => { value.items[1] = structuredClone(value.items[0]); }],
  ['重复服务桶', (value: any) => { value.items[1].capacityKey = value.items[0].capacityKey; }],
  ['重复模型请求', (value: any) => { value.items[1].modelRequestId = value.items[0].modelRequestId; }],
  ['原申请不一致', (value: any) => { value.items[0].remoteLease.requestId = 'another-request'; }],
  ['原主体不一致', (value: any) => { value.items[0].remoteLease.owner.agentRunId = 'another-run'; }],
  ['原资源不一致', (value: any) => { value.items[0].remoteLease.resources.process = 1; }],
  ['未知来源字段', (value: any) => { value.items[0].remoteLease.owner.secret = 'not-a-source-field'; }],
  ['非法路由', (value: any) => { value.items[0].routeId = 'route:other'; }],
  ['已释放状态', (value: any) => { value.items[0].state = 'RELEASED'; }],
  ['未绑定状态', (value: any) => { value.items[0].state = 'PREPARED'; }],
  ['缺少模型请求', (value: any) => { value.items[0].modelRequestId = ''; }],
  ['非整数版本', (value: any) => { value.items[0].localVersion = '1'; }],
  ['采样前后矛盾', (value: any) => { value.items[0].updatedAt = '2026-12-09T06:00:00.000000001Z'; }],
] as const) {
  test(`共享容量拒绝${name}，不将无效结果解释为空闲`, () => {
    const value = originalSharedModelCapacity(); change(value);
    expect(() => requireSharedModelCapacity(value)).toThrow(/无效|不一致/);
  });
}

test('原预约只能单向推进，同版本事实不能变化且纳秒时间不回退', () => {
  const previous = originalSharedModelCapacity();
  const next = originalSharedModelCapacity();
  Object.assign(next.items[0], { state: 'UNKNOWN', version: 3, localVersion: 2, updatedAt: '2026-12-09T05:00:04Z' });
  expect(requireSharedModelCapacity(next, previous)).toEqual(next);
  const prepared = originalSharedModelCapacity();
  Object.assign(prepared.items[0], { state: 'PREPARED', version: 1, localVersion: 0, modelRequestId: '' });
  expect(requireSharedModelCapacity(previous, prepared)).toEqual(previous);
  for (const change of [
    (value: any) => { value.items[1].state = 'HELD'; value.items[1].version++; },
    (value: any) => { value.items[1].localVersion--; },
    (value: any) => { value.items[1].modelRequestId = 'another-model-request'; },
    (value: any) => { value.items[1].remoteLease.owner.operationId = 'changed-original-operation'; },
    (value: any) => { value.items[1].updatedAt = '2026-12-09T05:00:04Z'; },
    (value: any) => { value.ledgerId = '01a23a11-2cb3-7941-a350-b84c820babfe'; },
    (value: any) => { value.localDataIdentity = 'c'.repeat(64); },
  ]) {
    const invalid = originalSharedModelCapacity(); change(invalid);
    expect(() => requireSharedModelCapacity(invalid, previous)).toThrow(/变化|版本|身份/);
  }
  const precise = originalSharedModelCapacity(); precise.capturedAt = '2026-12-09T06:00:00.000000002Z';
  const older = originalSharedModelCapacity(); older.capturedAt = '2026-12-09T06:00:00.000000001Z';
  expect(() => requireSharedModelCapacity(older, precise)).toThrow(/早于上次读取/);
  older.coreSessionId = 'restarted-core';
  expect(requireSharedModelCapacity(older, precise).coreSessionId).toBe('restarted-core');
});
