import { expect, test } from '@playwright/test';
import { emptyModelRequestLeases, originalModelRequestLeases } from './model-request-leases-fixture';
import { modelRequestLeasesBrowserFixture, openModelDiagnostics } from './model-request-leases-browser-fixture';

for (const width of [1440, 430]) {
  test(`未决模型调用显示原双授予、数值来源和未知费用说明 ${width}px`, async ({ page }) => {
    await page.setViewportSize({ width, height: 1000 }); const state = await modelRequestLeasesBrowserFixture(page), { panel, models, refresh } = await openModelDiagnostics(page);
    await expect(models.getByText(/模型账本组装时间/)).toBeVisible(); await expect(refresh).toBeEnabled();
    await expect(models.getByText('original-model-request-0', { exact: true })).toBeVisible();
    await expect(models.getByText('远端结果未知，原容量保留', { exact: true })).toBeVisible();
    for (const summary of await models.locator('details > summary').all()) await summary.click();
    for (const id of ['original-remote-lease-0', 'original-local-lease-0', 'original-aggregate-request-0', 'original-root-attempt', 'original-dispatch-action', 'original-worker-lease']) await expect(models.getByText(id, { exact: true }).first()).toBeVisible();
    await expect(models.getByText('17', { exact: true })).toBeVisible(); await expect(models.getByText(/远端执行结果与费用仍未知/)).toBeVisible();
    await expect(models.getByText(/重启不会恢复此本地租约/)).toBeVisible(); expect(await models.getByRole('button').count()).toBe(0); expect(await panel.getByRole('button').count()).toBe(1);
    expect(state.globalRequests()).toEqual([{ path: '/api/resources/model-request-leases?limit=50', method: 'GET', token: 'Bearer model-request-fixture-token' }]);
    expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true); expect(state.errors).toEqual([]);
  });
}

test('未决模型调用只手动刷新，失败和坏JSON均清除旧结果，空段不推断供应商停止', async ({ page }) => {
  await page.clock.install(); const state = await modelRequestLeasesBrowserFixture(page), { models, refresh } = await openModelDiagnostics(page);
  await expect(models.getByText(/模型账本组装时间/)).toBeVisible(); await page.clock.runFor(10000); expect(state.globalRequests()).toHaveLength(1);
  state.control.globalStatus = 503; await refresh.click(); await expect(models.getByRole('alert')).toContainText('原模型预约当前不可读');
  await expect(models.getByRole('region', { name: '未释放模型预约', exact: true })).toHaveCount(0); await expect(models.getByText('显示 0 / 0', { exact: true })).toHaveCount(0);
  state.control.globalStatus = 200; state.control.rawGlobal = true; await refresh.click(); await expect(models.getByRole('alert')).toBeVisible();
  await expect(models.getByText(/模型账本组装时间/)).toHaveCount(0);
  state.control.rawGlobal = false; state.control.global = emptyModelRequestLeases(); await refresh.click();
  await expect(models.getByText('本次持久账本未返回未释放模型预约；不证明供应商已停止或不再计费。', { exact: true })).toBeVisible(); expect(state.errors).toEqual([]);
});

for (const [name, change] of [
  ['协议字段', (value: any) => { value.protocolVersion = 2; }],
  ['双授予来源', (value: any) => { value.reservations.items[0].localProcessLease.owner.taskId = 'another-task'; }],
  ['重复原预约', (value: any) => { value.reservations.items.push(value.reservations.items[0]); value.reservations.total = value.reservations.returned = 2; }],
] as const) {
  test(`界面拒绝${name}损坏回执且不显示零未决`, async ({ page }) => {
    const state = await modelRequestLeasesBrowserFixture(page), value = originalModelRequestLeases(); change(value); state.control.global = value;
    const { models } = await openModelDiagnostics(page); await expect(models.getByRole('alert')).toContainText(/无效|重复/);
    await expect(models.getByRole('region', { name: '未释放模型预约', exact: true })).toHaveCount(0); await expect(models.getByText('显示 0 / 0', { exact: true })).toHaveCount(0); expect(state.errors).toEqual([]);
  });
}

test('截断总量与恢复问题如实展示，长来源只按文本呈现且430px不溢出', async ({ page }) => {
  await page.setViewportSize({ width: 430, height: 1000 }); const state = await modelRequestLeasesBrowserFixture(page), value = originalModelRequestLeases('', 50);
  const literal = `<script>literal-model-only</script>${'原模型请求来源-'.repeat(40)}`;
  value.reservations.total = 75; value.reservations.hasMore = true; value.reservations.items[0].source.candidateId = literal;
  value.admission = { blocked: true, reason: '原未决请求缺少授予' }; value.recovery = { state: 'BLOCKED', reason: '需要核对旧记录' };
  value.issues = { ...value.issues, total: 2, returned: 1, hasMore: true, items: [{ code: 'LEGACY_GRANT_MISSING', modelRequestId: 'legacy-request', modelRequestLeaseId: '', taskId: 'model-task', agentRunId: '', routeId: '', reason: '缺少原授予，不生成新租约。' }] };
  state.control.global = value; const { models } = await openModelDiagnostics(page), records = models.getByRole('region', { name: '未释放模型预约', exact: true });
  await expect(records.getByText('显示 50 / 75', { exact: true })).toBeVisible(); await expect(records.getByText(/未释放预约仍有记录未显示/)).toBeVisible();
  await records.locator('details > summary').first().click(); await expect(records.getByText(literal, { exact: true })).toBeVisible();
  await expect(models.getByRole('region', { name: '模型预约恢复问题', exact: true })).toContainText('显示 1 / 2');
  await expect(models.getByText(/新资源申请已阻塞/)).toBeVisible(); expect(await records.locator(':scope > ul > li').count()).toBe(50);
  expect(await models.locator('script').count()).toBe(0); expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true); expect(state.errors).toEqual([]);
});

test('断连与恢复丢弃旧模型回执，恢复后必须手动读取', async ({ page }) => {
  const state = await modelRequestLeasesBrowserFixture(page), { models, refresh } = await openModelDiagnostics(page);
  await expect(models.getByText(/模型账本组装时间/)).toBeVisible(); const stale = originalModelRequestLeases(); stale.reservations.items[0].source.candidateId = 'late-stale-model-source';
  state.control.global = stale; state.control.holdGlobal = true; await refresh.click(); await expect.poll(() => state.globalRequests().length).toBe(2);
  state.control.stateFailure = true; await page.evaluate(() => window.dispatchEvent(new Event('offline')));
  await expect(page.getByRole('button', { name: '本地核心未连接', exact: true })).toBeVisible(); await expect(models.getByText('连接未确认，未决模型调用诊断已清除。', { exact: true })).toBeVisible();
  state.control.stateFailure = false; state.control.global = originalModelRequestLeases(); await page.evaluate(() => window.dispatchEvent(new Event('online')));
  await expect(page.getByRole('button', { name: '本地核心已连接', exact: true })).toBeVisible(); expect(state.globalRequests()).toHaveLength(2);
  await refresh.click(); await expect(models.getByText(/模型账本组装时间/)).toBeVisible(); state.control.releaseGlobal(); await expect.poll(() => state.control.globalReturned).toBe(3);
  await expect(models.getByText('late-stale-model-source', { exact: true })).toHaveCount(0); expect(state.errors).toEqual([]);
});

test('页面暂停和切换连接配置不会接纳旧模型回执', async ({ page }) => {
  const state = await modelRequestLeasesBrowserFixture(page), { models, refresh } = await openModelDiagnostics(page);
  await expect(models.getByText(/模型账本组装时间/)).toBeVisible(); state.control.holdGlobal = true; await refresh.click(); await expect.poll(() => state.globalRequests().length).toBe(2);
  await page.evaluate(() => { window.dispatchEvent(new PageTransitionEvent('pagehide', { persisted: true })); window.dispatchEvent(new PageTransitionEvent('pageshow', { persisted: true })); });
  await expect(models.getByText('页面已暂停，未决模型调用诊断已清除。', { exact: true })).toBeVisible(); state.control.releaseGlobal(); await expect.poll(() => state.control.globalReturned).toBe(2);
  await expect(models.getByText(/模型账本组装时间/)).toHaveCount(0); await refresh.click(); await expect(models.getByText(/模型账本组装时间/)).toBeVisible();
  state.control.holdGlobal = true; await refresh.click(); await expect.poll(() => state.globalRequests().length).toBe(4);
  await page.getByRole('button', { name: '核心连接', exact: true }).click(); await page.getByLabel('本机核心地址', { exact: true }).fill('/chosen'); await page.getByLabel('访问令牌', { exact: true }).fill('chosen-model-token');
  await page.getByRole('button', { name: '连接并验证', exact: true }).click(); await expect(page.getByRole('dialog')).toBeHidden();
  await expect(models.getByText(/模型账本组装时间/)).toHaveCount(0); expect(state.globalRequests()).toHaveLength(4);
  await refresh.click(); await expect(models.getByText(/模型账本组装时间/)).toBeVisible();
  expect(state.globalRequests()[4]).toMatchObject({ path: '/chosen/api/resources/model-request-leases?limit=50', token: 'Bearer chosen-model-token', method: 'GET' });
  state.control.releaseGlobal(); await expect.poll(() => state.control.globalReturned).toBe(5); expect(state.errors).toEqual([]);
});
