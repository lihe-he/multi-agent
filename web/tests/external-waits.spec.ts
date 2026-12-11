import { expect, test } from '@playwright/test';
import type { Page } from '@playwright/test';
import { emptyExternalWaits, originalExternalWaits } from './external-waits-fixture';
import { emptyModelRequestLeases } from './model-request-leases-fixture';
import { emptySharedModelCapacity } from './shared-model-capacity-fixture';

const stateSnapshot = { projects: [], tasks: [], routes: [], profiles: [], memories: [], system: { storageHealthy: true, version: 'external-waits-fixture' } };
const resources = () => ({ protocolVersion: 1, scope: 'LOCAL_LEASES_AND_TEAM_DEPENDENCIES', capturedAt: '2026-12-05T12:00:00Z', capacities: { model: 2, tool: 2, process: 4 }, used: {},
  holders: { total: 0, items: [] }, waiters: { total: 0, items: [] }, dependencyWaits: { total: 0, items: [] }, blocked: { total: 0, items: [] }, rejectedCycles: { total: 0, items: [] } });

async function fixture(page: Page) {
  const control = { value: originalExternalWaits() as unknown, externalStatus: 200, resourceStatus: 200, stateFailure: false, holdExternal: false, releaseExternal: () => {}, returned: 0 };
  const requests: { path: string; method: string; token: string; cache: string }[] = [], errors: string[] = [];
  await page.addInitScript(() => sessionStorage.setItem('workbench-token', 'external-fixture-token'));
  page.on('pageerror', error => errors.push(error.message));
  await page.route('**/workbench-config.json', route => route.fulfill({ json: { apiBaseUrl: '' } }));
  await page.route('**/api/**', async route => {
    const request = route.request(), url = new URL(request.url());
    if (url.pathname.endsWith('/api/state')) return route.fulfill({ status: control.stateFailure ? 503 : 200, json: control.stateFailure ? { message: '核心暂不可达' } : stateSnapshot });
    if (url.pathname.endsWith('/api/resources/model-request-leases')) return route.fulfill({ json: emptyModelRequestLeases() });
    if (url.pathname.endsWith('/api/resources/shared-model-capacity')) return route.fulfill({ json: emptySharedModelCapacity() });
    if (url.pathname.endsWith('/api/resources') || url.pathname.endsWith('/api/resources/external-waits')) {
      requests.push({ path: url.pathname + url.search, method: request.method(), token: request.headers().authorization || '', cache: request.headers()['cache-control'] || '' });
      if (url.pathname.endsWith('/external-waits')) {
        const value = structuredClone(control.value), status = control.externalStatus;
        if (control.holdExternal) { control.holdExternal = false; await new Promise<void>(resolve => { control.releaseExternal = resolve; }); }
        await route.fulfill({ status, json: status === 200 ? value : { message: '外部等待暂不可读' } }).catch(() => {}); control.returned++; return;
      }
      return route.fulfill({ status: control.resourceStatus, json: control.resourceStatus === 200 ? resources() : { message: '资源容量暂不可读' } });
    }
    if (url.pathname.endsWith('/api/stage-resources')) return route.fulfill({ json: { protocolVersion: 1, scope: 'LOCAL_CORE_LOGICAL_RESERVATIONS', definitions: [] } });
    return route.fulfill({ json: {} });
  });
  return { control, requests, errors, externalRequests: () => requests.filter(item => item.path.includes('/external-waits')) };
}

async function openDiagnostics(page: Page) {
  await page.goto('/'); await expect(page.getByRole('button', { name: '本地核心已连接', exact: true })).toBeVisible();
  await page.getByRole('button', { name: '资源与设置', exact: true }).click();
  await page.getByRole('button', { name: '资源与运行状态', exact: true }).click();
  const panel = page.getByRole('region', { name: '资源持有与等待', exact: true });
  return { panel, external: panel.getByRole('region', { name: '外部等待与保护', exact: true }), refresh: panel.getByRole('button', { name: '刷新资源快照', exact: true }) };
}

for (const width of [1440, 430]) {
  test(`外部等待逐段显示原持有、等待与历史保护 ${width}px`, async ({ page }) => {
    await page.setViewportSize({ width, height: 1000 }); const state = await fixture(page), { panel, external, refresh } = await openDiagnostics(page);
    await expect(external.getByText(/外部诊断组装时间/)).toBeVisible(); await expect(refresh).toBeEnabled();
    await expect(external.getByRole('region', { name: 'MCP 服务持有', exact: true }).getByText('持有服务串行锁', { exact: true })).toBeVisible();
    await expect(external.getByRole('region', { name: 'MCP 服务等待', exact: true }).getByText('正在等待服务串行锁', { exact: true })).toBeVisible();
    await expect(external.getByRole('region', { name: '保留的传输容量', exact: true })).toContainText('本地停止检查已确认停止');
    await expect(external.getByRole('region', { name: '未决 MCP 操作', exact: true })).toContainText('原配置版本 未记录');
    for (const summary of await external.locator('details > summary').all()) await summary.click();
    for (const id of ['original-holder', 'original-waiter', 'original-mcp-operation', 'original-write-protection', 'original-worker-operation', 'original-model-request']) await expect(external.getByText(id, { exact: true }).first()).toBeVisible();
    await expect(external.getByRole('region', { name: '进程恢复候选', exact: true })).toContainText('未进行当前系统探测');
    await expect(external.getByRole('region', { name: '工作区写入保护', exact: true })).toContainText('不代表当前系统锁仍有效');
    expect(await external.getByRole('button').count()).toBe(0); expect(await panel.getByRole('button').count()).toBe(1);
    expect(state.requests.map(item => item.path).sort()).toEqual(['/api/resources/external-waits?limit=50', '/api/resources?limit=50'].sort());
    expect(state.requests.every(item => item.method === 'GET' && item.token === 'Bearer external-fixture-token')).toBe(true);
    expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true); expect(state.errors).toEqual([]);
  });

  test(`外部等待保留职责试运行与候选来源 ${width}px`, async ({ page }) => {
    await page.setViewportSize({ width, height: 1000 });
    const state = await fixture(page), value = originalExternalWaits();
    for (const segment of Object.values(value.segments)) {
      for (const item of segment.items) item.source = { ...item.source, agentDefinitionTrialId: 'original-trial', candidateId: 'original-candidate', candidateDigest: 'a'.repeat(64) };
    }
    state.control.value = value;
    const { external } = await openDiagnostics(page);
    await expect(external.getByText(/外部诊断组装时间/)).toBeVisible();
    for (const summary of await external.locator('details > summary').all()) await summary.click();
    await expect(external.getByText('original-trial', { exact: true }).first()).toBeVisible();
    await expect(external.getByText('original-candidate', { exact: true }).first()).toBeVisible();
    await expect(external.getByText('a'.repeat(64), { exact: true }).first()).toBeVisible();
    expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true);
    expect(state.requests.every(item => item.method === 'GET')).toBe(true); expect(state.errors).toEqual([]);
  });
}

test('同一刷新并发独立读取，外部等待挂起不阻塞容量结果且不会轮询', async ({ page }) => {
  await page.clock.install(); const state = await fixture(page); state.control.holdExternal = true;
  const { panel, external, refresh } = await openDiagnostics(page);
  await expect(panel.getByText(/读取时快照/)).toBeVisible(); await expect(external.getByText('正在读取外部等待诊断…', { exact: true })).toBeVisible();
  await expect(refresh).toBeDisabled(); expect(state.externalRequests()).toHaveLength(1);
  state.control.releaseExternal(); await expect(external.getByText(/外部诊断组装时间/)).toBeVisible(); await expect(refresh).toBeEnabled();
  await page.clock.runFor(10000); expect(state.requests).toHaveLength(2); expect(state.errors).toEqual([]);
});

test('两种诊断失败独立清除，另一种有效结果保持可读', async ({ page }) => {
  const state = await fixture(page); state.control.resourceStatus = 503;
  const { panel, external, refresh } = await openDiagnostics(page);
  await expect(panel.getByRole('alert')).toHaveText('资源容量暂不可读'); await expect(external.getByText(/外部诊断组装时间/)).toBeVisible(); await expect(refresh).toBeEnabled();
  state.control.resourceStatus = 200; state.control.externalStatus = 503; await refresh.click();
  await expect(panel.getByText(/读取时快照/)).toBeVisible(); await expect(external.getByRole('alert')).toHaveText('外部等待暂不可读');
  await expect(external.getByRole('region', { name: 'MCP 服务持有', exact: true })).toHaveCount(0); await expect(refresh).toBeEnabled();
  state.control.externalStatus = 200; await refresh.click(); await expect(external.getByText(/外部诊断组装时间/)).toBeVisible(); expect(state.errors).toEqual([]);
});

for (const [name, change] of [
  ['未知协议', (value: any) => { value.protocolVersion = 2; }],
  ['未知字段', (value: any) => { value.segments.serviceWaiters.items[0].arguments = { unexpected: true }; }],
  ['错误覆盖范围', (value: any) => { value.coverage.osProcessesProbed = true; }],
  ['缺失分段', (value: any) => { delete value.segments.mcpGates; }],
  ['错误数量', (value: any) => { value.segments.serviceHolders.returned = 2; }],
  ['缺失来源', (value: any) => { delete value.segments.serviceWaiters.items[0].source.taskId; }],
  ['字符串职责版本', (value: any) => { value.segments.serviceHolders.items[0].source.definitionVersion = '2'; }],
  ['缺失候选来源组', (value: any) => { value.segments.serviceHolders.items[0].source.agentDefinitionTrialId = 'trial-without-candidate'; }],
  ['错误候选摘要', (value: any) => { Object.assign(value.segments.processGates.items[0].source, { agentDefinitionTrialId: 'trial', candidateId: 'candidate', candidateDigest: 'not-a-digest' }); }],
  ['重复调用身份', (value: any) => { value.segments.serviceWaiters.items.push(value.segments.serviceWaiters.items[0]); value.segments.serviceWaiters.total = 2; value.segments.serviceWaiters.returned = 2; }],
  ['错误租约主体', (value: any) => { value.segments.serviceHolders.items[0].resourceLease.owner = { ...value.segments.serviceHolders.items[0].owner, ownerId: 'another-owner' }; }],
  ['等待已持操作', (value: any) => { value.segments.serviceWaiters.items[0].operationId = 'impossible-operation'; value.segments.serviceWaiters.items[0].owner.operationId = 'impossible-operation'; }],
] as const) {
  test(`外部等待拒绝${name}且不清除有效容量结果`, async ({ page }) => {
    const state = await fixture(page), value = originalExternalWaits(); change(value); state.control.value = value;
    const { panel, external } = await openDiagnostics(page);
    await expect(external.getByRole('alert')).toContainText(/无效|不一致/); await expect(external.getByText(/外部诊断组装时间/)).toHaveCount(0);
    await expect(panel.getByText(/读取时快照/)).toBeVisible(); expect(state.errors).toEqual([]);
  });
}

test('交互原租约的授予时操作为空可以关联后来持久的MCP操作', async ({ page }) => {
  const state = await fixture(page), value = emptyExternalWaits(), holder = originalExternalWaits().segments.serviceHolders.items[0];
  holder.invocationKind = 'INTERACTIVE'; holder.source = { taskId: '', projectId: 'original-project' };
  holder.owner = { ...holder.owner, taskId: '', taskExecutionId: '', agentRunId: '' };
  holder.resourceLease = { ...holder.resourceLease!, owner: { ...holder.owner, operationId: '' } };
  value.segments.serviceHolders = { ...value.segments.serviceHolders, total: 1, returned: 1, items: [holder] }; state.control.value = value;
  const { external } = await openDiagnostics(page); await expect(external.getByText(/外部诊断组装时间/)).toBeVisible();
  await external.getByText('原资源租约', { exact: true }).click(); await expect(external.getByText('授予时尚未落账', { exact: true })).toBeVisible();
  await expect(external.getByRole('alert')).toHaveCount(0); expect(state.errors).toEqual([]);
});

test('分段时间回退被拒绝，恢复原时间后可以重新读取', async ({ page }) => {
  const state = await fixture(page), { external, refresh } = await openDiagnostics(page);
  await expect(external.getByText(/外部诊断组装时间/)).toBeVisible(); await expect(refresh).toBeEnabled();
  const stale = originalExternalWaits(); stale.segments.mcpGates.capturedAt = '2026-12-05T11:00:00Z'; state.control.value = stale;
  await refresh.click(); await expect(external.getByRole('alert')).toContainText('早于上次读取'); await expect(refresh).toBeEnabled();
  state.control.value = originalExternalWaits(); await refresh.click(); await expect(external.getByText(/外部诊断组装时间/)).toBeVisible(); expect(state.errors).toEqual([]);
});

test('截断、状态过渡和历史进程覆盖保留限度，长来源按文本换行', async ({ page }) => {
  await page.setViewportSize({ width: 430, height: 1000 }); const state = await fixture(page), value = originalExternalWaits(), base = value.segments.serviceHolders.items[0];
  const literal = `<script>literal-only</script>${'长来源编号-'.repeat(40)}`;
  value.segments.serviceHolders = { ...value.segments.serviceHolders, total: 55, returned: 50, hasMore: true, transitionCount: 2, items: Array.from({ length: 50 }, (_, index) => ({
    ...base, invocationId: `holder-${index}`, serverId: `server-${index}`, owner: { ...base.owner, ownerId: `mcp-invocation:holder-${index}`, agentRunId: index ? `agent-${index}` : literal },
    source: { ...base.source, agentRunId: index ? `agent-${index}` : literal }, resourceLease: null,
  })) };
  value.segments.serviceWaiters.transitionCount = 2;
  value.segments.serviceWaiters.items[0].holderInvocationId = 'holder-not-returned';
  const process = value.segments.processGates.items[0], observation = process.recordedProcesses[0];
  process.recordedProcessCount = 60; process.processesTruncated = true;
  process.recordedProcesses = Array.from({ length: 50 }, (_, index) => ({ ...observation, id: `observation-${index}`, pid: 500 + index }));
  state.control.value = value; const { external } = await openDiagnostics(page);
  const holders = external.getByRole('region', { name: 'MCP 服务持有', exact: true });
  await expect(holders.getByText('显示 50 / 55', { exact: true })).toBeVisible(); await expect(holders.locator('.resource-source > dl').getByText(literal, { exact: true })).toBeVisible();
  await expect(external.getByText(/服务登记正在过渡/)).toBeVisible(); await expect(external.getByText(/未在本页返回或正在过渡/)).toBeVisible();
  await external.getByText('历史进程身份 · 显示 50 / 60', { exact: true }).click(); await expect(external.getByText(/未返回的后代不能认定已停止/)).toBeVisible();
  expect(await external.locator('script').count()).toBe(0); expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true); expect(state.errors).toEqual([]);
});

test('断连清除外部等待并取消原读取，迟到结果不覆盖手动恢复', async ({ page }) => {
  const state = await fixture(page), { external, refresh } = await openDiagnostics(page);
  await expect(external.getByText(/外部诊断组装时间/)).toBeVisible(); await expect(refresh).toBeEnabled();
  const stale = originalExternalWaits(); stale.segments.mcpGates.items[0].operationId = 'late-old-operation'; state.control.value = stale; state.control.holdExternal = true;
  await refresh.click(); await expect.poll(() => state.externalRequests().length).toBe(2);
  state.control.stateFailure = true; await page.evaluate(() => window.dispatchEvent(new Event('offline')));
  await expect(page.getByRole('button', { name: '本地核心未连接', exact: true })).toBeVisible(); await expect(external.getByText(/连接未确认/)).toBeVisible();
  state.control.stateFailure = false; state.control.value = originalExternalWaits(); await page.evaluate(() => window.dispatchEvent(new Event('online')));
  await expect(page.getByRole('button', { name: '本地核心已连接', exact: true })).toBeVisible(); expect(state.externalRequests()).toHaveLength(2);
  await refresh.click(); await expect(external.getByText(/外部诊断组装时间/)).toBeVisible(); state.control.releaseExternal(); await expect.poll(() => state.control.returned).toBe(3);
  await expect(external.getByText('late-old-operation', { exact: true })).toHaveCount(0); expect(state.errors).toEqual([]);
});

test('页面暂停与离开诊断页丢弃外部迟到读取', async ({ page }) => {
  const state = await fixture(page), { panel, external, refresh } = await openDiagnostics(page);
  await expect(external.getByText(/外部诊断组装时间/)).toBeVisible(); await expect(refresh).toBeEnabled(); state.control.holdExternal = true;
  await refresh.click(); await expect.poll(() => state.externalRequests().length).toBe(2);
  await page.evaluate(() => { window.dispatchEvent(new PageTransitionEvent('pagehide', { persisted: true })); window.dispatchEvent(new PageTransitionEvent('pageshow', { persisted: true })); });
  await expect(external.getByText(/页面已暂停/)).toBeVisible(); state.control.releaseExternal(); await expect.poll(() => state.control.returned).toBe(2);
  await expect(external.getByText(/外部诊断组装时间/)).toHaveCount(0); await refresh.click(); await expect(external.getByText(/外部诊断组装时间/)).toBeVisible(); await expect(refresh).toBeEnabled();
  state.control.holdExternal = true; await refresh.click(); await expect.poll(() => state.externalRequests().length).toBe(4);
  await page.getByRole('button', { name: '运行器与模型', exact: true }).click(); state.control.releaseExternal(); await expect.poll(() => state.control.returned).toBe(4);
  await expect(panel).toHaveCount(0); expect(state.errors).toEqual([]);
});

test('切换核心地址和令牌后只接受新来源手动读取', async ({ page }) => {
  const state = await fixture(page), { external, refresh } = await openDiagnostics(page);
  await expect(external.getByText(/外部诊断组装时间/)).toBeVisible(); await expect(refresh).toBeEnabled();
  const stale = originalExternalWaits(); stale.segments.mcpGates.items[0].operationId = 'old-address-operation'; state.control.value = stale; state.control.holdExternal = true;
  await refresh.click(); await expect.poll(() => state.externalRequests().length).toBe(2);
  await page.getByRole('button', { name: '核心连接', exact: true }).click(); await page.getByLabel('本机核心地址', { exact: true }).fill('/chosen');
  await page.getByLabel('访问令牌', { exact: true }).fill('chosen-external-token'); await page.getByRole('button', { name: '连接并验证', exact: true }).click();
  await expect(page.getByRole('dialog')).toBeHidden(); await expect(external.getByText(/外部诊断组装时间/)).toHaveCount(0); expect(state.externalRequests()).toHaveLength(2);
  state.control.value = originalExternalWaits(); await refresh.click(); await expect(external.getByText(/外部诊断组装时间/)).toBeVisible();
  expect(state.externalRequests()[2]).toMatchObject({ path: '/chosen/api/resources/external-waits?limit=50', token: 'Bearer chosen-external-token', method: 'GET' });
  state.control.releaseExternal(); await expect.poll(() => state.control.returned).toBe(3); await expect(external.getByText('old-address-operation', { exact: true })).toHaveCount(0); expect(state.errors).toEqual([]);
});
