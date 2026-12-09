import { expect, test } from '@playwright/test';
import type { Page } from '@playwright/test';
import type { ResourceDiagnosticSnapshot, ResourceOwner } from '../src/resource-diagnostics';
import { emptyExternalWaits } from './external-waits-fixture';
import { emptyModelRequestLeases } from './model-request-leases-fixture';
import { emptySharedModelCapacity } from './shared-model-capacity-fixture';

const emptyState = { projects: [], tasks: [], routes: [], profiles: [], memories: [], system: { storageHealthy: true, version: 'resource-protocol-fixture' } };
const source = (run: string): ResourceOwner => ({ ownerId: `agent:task-original:${run}`, taskId: 'task-original', taskExecutionId: 'attempt-original', agentRunId: run, operationId: `operation-${run}` });

function diagnosticSnapshot(): ResourceDiagnosticSnapshot {
  const parent = source('parent-run'), child = source('child-run');
  const holder = { leaseId: 'lease-original', requestId: 'request-holder', owner: parent, resources: { model: 1, process: 1, 'database:fixture': 1 }, sequence: 1, grantedAt: '2026-12-05T10:00:00Z' };
  return {
    protocolVersion: 1, scope: 'LOCAL_LEASES_AND_TEAM_DEPENDENCIES', capturedAt: '2026-12-05T10:01:00Z',
    capacities: { model: 2, tool: 2, process: 4, 'database:fixture': 1 }, used: { model: 1, process: 1, 'database:fixture': 1 },
    holders: { total: 1, items: [holder] },
    waiters: { total: 1, items: [{ requestId: 'request-waiting', owner: child, resources: { model: 1, 'database:fixture': 1 }, sequence: 2, queuedAt: '2026-12-05T10:00:30Z' }] },
    dependencyWaits: { total: 1, items: [{ waitId: 'wait-child-original', owner: parent, target: child, reason: 'wait_agent', sequence: 3, since: '2026-12-05T10:00:40Z' }] },
    blocked: { total: 1, items: [{ requestId: 'request-waiting', owner: child, missing: { 'database:fixture': 1 }, holders: [holder], holderCount: 1 }] },
    rejectedCycles: { total: 1, items: [{ rejectedId: 'rejected-original', rejectedKind: 'DEPENDENCY', owner: parent, detectedAt: '2026-12-05T10:00:50Z', edgeCount: 2,
      edges: [{ owner: parent, target: child, kind: 'DEPENDENCY', waitId: 'wait-child-rejected', resources: [], leaseIds: [] },
        { owner: child, target: parent, kind: 'RESOURCE', waitId: 'request-waiting', resources: ['database:fixture'], leaseIds: ['lease-original'] }] }] },
  };
}

async function fixture(page: Page) {
  const control = { value: diagnosticSnapshot() as unknown, status: 200, stateFailure: false, holdNext: false, release: () => {}, returned: 0 };
  const requests: { path: string; method: string; authorization?: string }[] = [], errors: string[] = [];
  await page.addInitScript(() => sessionStorage.setItem('workbench-token', 'resource-fixture-token'));
  page.on('pageerror', error => errors.push(error.message));
  await page.route('**/workbench-config.json', route => route.fulfill({ json: { apiBaseUrl: '' } }));
  await page.route('**/api/**', async route => {
    const request = route.request(), url = new URL(request.url());
    if (url.pathname.endsWith('/api/state')) return route.fulfill({ status: control.stateFailure ? 503 : 200, json: control.stateFailure ? { message: '核心当前不可达' } : emptyState });
    if (url.pathname.endsWith('/api/resources/external-waits')) return route.fulfill({ json: emptyExternalWaits() });
    if (url.pathname.endsWith('/api/resources/model-request-leases')) return route.fulfill({ json: emptyModelRequestLeases() });
    if (url.pathname.endsWith('/api/resources/shared-model-capacity')) return route.fulfill({ json: emptySharedModelCapacity() });
    if (url.pathname.endsWith('/api/resources')) {
      requests.push({ path: url.pathname + url.search, method: request.method(), authorization: request.headers().authorization });
      const value = structuredClone(control.value), status = control.status;
      if (control.holdNext) { control.holdNext = false; await new Promise<void>(resolve => { control.release = resolve; }); }
      await route.fulfill({ status, json: value }).catch(() => {}); control.returned++;
      return;
    }
    return route.fulfill({ json: {} });
  });
  return { control, requests, errors };
}

async function openDiagnostics(page: Page) {
  await page.goto('/');
  await expect(page.getByRole('button', { name: '本地核心已连接', exact: true })).toBeVisible();
  await page.getByRole('button', { name: '资源与设置', exact: true }).click();
  await page.getByRole('button', { name: '资源与运行状态', exact: true }).click();
  return page.getByRole('region', { name: '资源持有与等待', exact: true });
}

for (const width of [1440, 430]) {
  test(`资源快照分开显示持有、申请、依赖与循环原来源 ${width}px`, async ({ page }) => {
    await page.setViewportSize({ width, height: 1000 });
    const state = await fixture(page), panel = await openDiagnostics(page);
    await expect(panel.getByText(/读取时快照/)).toBeVisible();
    await expect(panel.getByRole('region', { name: '已持有租约', exact: true }).getByText('parent-run', { exact: true })).toBeVisible();
    await expect(panel.getByRole('region', { name: '待申请动作', exact: true }).getByText('child-run', { exact: true })).toBeVisible();
    await expect(panel.getByRole('region', { name: '团队依赖等待', exact: true }).getByText('父任务等待副任务', { exact: true })).toBeVisible();
    const cycle = panel.getByRole('region', { name: '最近循环拒绝', exact: true });
    await expect(cycle.getByText('新依赖等待已拒绝', { exact: true })).toBeVisible();
    await cycle.getByText('循环关系 · 显示 2 / 2', { exact: true }).click();
    await expect(cycle.getByText('原租约 lease-original', { exact: true })).toBeVisible();
    await expect(page.getByRole('heading', { name: '核心运行状态', exact: true })).toBeVisible();
    expect(await panel.getByRole('button').count()).toBe(1);
    expect(state.requests).toEqual([{ path: '/api/resources?limit=50', method: 'GET', authorization: 'Bearer resource-fixture-token' }]);
    expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true);
    expect(state.errors).toEqual([]);
  });
}

test('资源诊断只在打开和手动刷新时读取，失败清除旧快照并可恢复', async ({ page }) => {
  await page.clock.install();
  const state = await fixture(page), panel = await openDiagnostics(page);
  await expect(panel.getByText(/读取时快照/)).toBeVisible();
  await page.clock.runFor(10000); expect(state.requests).toHaveLength(1);
  state.control.status = 503; state.control.value = { message: '资源读取暂时失败' };
  await panel.getByRole('button', { name: '刷新资源快照' }).click();
  await expect(panel.getByRole('alert')).toHaveText('资源读取暂时失败');
  await expect(panel.getByText(/读取时快照/)).toHaveCount(0);
  await expect(panel.getByRole('region', { name: '已持有租约', exact: true })).toHaveCount(0);
  state.control.status = 200; state.control.value = diagnosticSnapshot();
  await panel.getByRole('button', { name: '刷新资源快照' }).click();
  await expect(panel.getByText(/读取时快照/)).toBeVisible();
  expect(state.requests).toHaveLength(3); expect(state.errors).toEqual([]);
});

for (const [name, change] of [
  ['版本不匹配', (value: any) => { value.protocolVersion = 2; }],
  ['范围不匹配', (value: any) => { value.scope = 'ALL_REMOTE_OPERATIONS'; }],
  ['非法来源', (value: any) => { value.holders.items[0].owner.agentRunId = 42; }],
  ['非法循环种类', (value: any) => { value.rejectedCycles.items[0].rejectedKind = ['DEPENDENCY']; }],
  ['超量占用', (value: any) => { value.used.model = 3; }],
  ['超过读取边界', (value: any) => { value.holders.items = Array.from({ length: 51 }, (_, index) => ({ ...value.holders.items[0], leaseId: `lease-${index}` })); value.holders.total = 51; }],
  ['重复申请', (value: any) => { value.waiters.items.push(value.waiters.items[0]); value.waiters.total = 2; }],
] as const) {
  test(`资源诊断拒绝${name}回执`, async ({ page }) => {
    const state = await fixture(page), invalid = diagnosticSnapshot(); change(invalid); state.control.value = invalid;
    const panel = await openDiagnostics(page);
    await expect(panel.getByRole('alert')).toContainText(/无效|不一致/);
    await expect(panel.getByText(/读取时快照/)).toHaveCount(0);
    await expect(panel.getByRole('region', { name: '已持有租约', exact: true })).toHaveCount(0);
    expect(state.errors).toEqual([]);
  });
}

test('同一连接的资源快照时间回退时清空，后续原时点可重新读取', async ({ page }) => {
  const state = await fixture(page), panel = await openDiagnostics(page);
  await expect(panel.getByText(/读取时快照/)).toBeVisible();
  state.control.value = { ...diagnosticSnapshot(), capturedAt: '2026-12-04T10:00:00Z' };
  await panel.getByRole('button', { name: '刷新资源快照' }).click();
  await expect(panel.getByRole('alert')).toContainText('早于上次读取');
  await expect(panel.getByText(/读取时快照/)).toHaveCount(0);
  state.control.value = diagnosticSnapshot();
  await panel.getByRole('button', { name: '刷新资源快照' }).click();
  await expect(panel.getByText(/读取时快照/)).toBeVisible();
  expect(state.errors).toEqual([]);
});

test('断连取消资源读取，迟到快照不能覆盖恢复后的手动读取', async ({ page }) => {
  const state = await fixture(page), panel = await openDiagnostics(page);
  await expect(panel.getByText(/读取时快照/)).toBeVisible();
  const stale = diagnosticSnapshot(); stale.holders.items[0].owner.agentRunId = 'late-stale-run';
  state.control.value = stale; state.control.holdNext = true;
  await panel.getByRole('button', { name: '刷新资源快照' }).click(); await expect.poll(() => state.requests.length).toBe(2);
  state.control.stateFailure = true; await page.evaluate(() => window.dispatchEvent(new Event('offline')));
  await expect(page.getByRole('button', { name: '本地核心未连接', exact: true })).toBeVisible();
  await expect(panel.getByText(/资源快照已清除/)).toBeVisible();
  state.control.stateFailure = false; state.control.value = diagnosticSnapshot(); await page.evaluate(() => window.dispatchEvent(new Event('online')));
  await expect(page.getByRole('button', { name: '本地核心已连接', exact: true })).toBeVisible();
  expect(state.requests).toHaveLength(2);
  await panel.getByRole('button', { name: '刷新资源快照' }).click(); await expect(panel.getByText(/读取时快照/)).toBeVisible();
  state.control.release(); await expect.poll(() => state.control.returned).toBe(3);
  await expect(panel.getByText('late-stale-run', { exact: true })).toHaveCount(0);
  expect(state.requests.every(request => request.method === 'GET')).toBe(true); expect(state.errors).toEqual([]);
});

test('页面暂停后取消原读取，恢复与离开设置均不接受迟到快照', async ({ page }) => {
  const state = await fixture(page), panel = await openDiagnostics(page);
  await expect(panel.getByText(/读取时快照/)).toBeVisible(); state.control.holdNext = true;
  await panel.getByRole('button', { name: '刷新资源快照' }).click(); await expect.poll(() => state.requests.length).toBe(2);
  await page.evaluate(() => { window.dispatchEvent(new PageTransitionEvent('pagehide', { persisted: true })); window.dispatchEvent(new PageTransitionEvent('pageshow', { persisted: true })); });
  await expect(panel.getByText('页面已暂停，资源快照已清除。恢复后请刷新读取。', { exact: true })).toBeVisible(); state.control.release(); await expect.poll(() => state.control.returned).toBe(2);
  await expect(panel.getByText(/读取时快照/)).toHaveCount(0); expect(state.requests).toHaveLength(2);
  await panel.getByRole('button', { name: '刷新资源快照' }).click(); await expect(panel.getByText(/读取时快照/)).toBeVisible();
  state.control.holdNext = true; await panel.getByRole('button', { name: '刷新资源快照' }).click(); await expect.poll(() => state.requests.length).toBe(4);
  await page.getByRole('button', { name: '运行器与模型', exact: true }).click(); state.control.release(); await expect.poll(() => state.control.returned).toBe(4);
  await expect(panel).toHaveCount(0); expect(state.errors).toEqual([]);
});

test('切换连接配置后资源诊断需手动重读，旧地址迟到响应不能覆盖新来源', async ({ page }) => {
  const state = await fixture(page), panel = await openDiagnostics(page);
  await expect(panel.getByText(/读取时快照/)).toBeVisible();
  const stale = diagnosticSnapshot(); stale.holders.items[0].owner.agentRunId = 'old-connection-run';
  state.control.value = stale; state.control.holdNext = true;
  await panel.getByRole('button', { name: '刷新资源快照' }).click(); await expect.poll(() => state.requests.length).toBe(2);
  await page.getByRole('button', { name: '核心连接', exact: true }).click();
  await page.getByLabel('本机核心地址', { exact: true }).fill('/chosen');
  await page.getByLabel('访问令牌', { exact: true }).fill('chosen-resource-token');
  await page.getByRole('button', { name: '连接并验证', exact: true }).click(); await expect(page.getByRole('dialog')).toBeHidden();
  await expect(panel.getByText(/读取时快照/)).toHaveCount(0); expect(state.requests).toHaveLength(2);
  state.control.value = diagnosticSnapshot();
  await panel.getByRole('button', { name: '刷新资源快照' }).click(); await expect(panel.getByText(/读取时快照/)).toBeVisible();
  expect(state.requests[2]).toEqual({ path: '/chosen/api/resources?limit=50', method: 'GET', authorization: 'Bearer chosen-resource-token' });
  state.control.release(); await expect.poll(() => state.control.returned).toBe(3);
  await expect(panel.getByText('old-connection-run', { exact: true })).toHaveCount(0); expect(state.errors).toEqual([]);
});

test('有界截断与长来源按文本显示，不将资源内容解释为页面代码', async ({ page }) => {
  await page.setViewportSize({ width: 430, height: 1000 });
  const state = await fixture(page), value = diagnosticSnapshot();
  const literal = `<script>literal-only</script>${'长目录与运行来源-'.repeat(35)}`;
  value.capacities = { model: 2, process: 4, tool: 2 }; value.used = {};
  for (let index = 0; index < 60; index++) { value.capacities[`database:environment-${index}`] = 1; value.used[`database:environment-${index}`] = 1; }
  value.holders = { total: 60, items: Array.from({ length: 50 }, (_, index) => ({ ...value.holders.items[0], leaseId: `lease-${index}`, requestId: `request-${index}`, resources: { [`database:environment-${index}`]: 1 }, owner: { ...value.holders.items[0].owner, agentRunId: index ? `run-${index}` : literal } })) };
  value.waiters = { total: 0, items: [] }; value.blocked = { total: 0, items: [] }; value.rejectedCycles = { total: 0, items: [] };
  state.control.value = value;
  const panel = await openDiagnostics(page), holders = panel.getByRole('region', { name: '已持有租约', exact: true });
  await expect(holders.getByText('显示 50 / 60', { exact: true })).toBeVisible();
  await expect(holders.getByText(literal, { exact: true })).toBeVisible();
  expect(await panel.locator('script').count()).toBe(0);
  expect(await holders.locator(':scope > ul > li').count()).toBe(50);
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true); expect(state.errors).toEqual([]);
});
