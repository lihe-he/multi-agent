import { expect, test } from '@playwright/test';
import type { Page } from '@playwright/test';
import { modelRequestLeasesBrowserFixture, openModelDiagnostics } from './model-request-leases-browser-fixture';
import { emptySharedModelCapacity, originalSharedModelCapacity } from './shared-model-capacity-fixture';

async function fixture(page: Page) {
  const local = await modelRequestLeasesBrowserFixture(page);
  const control = { value: originalSharedModelCapacity() as unknown, status: 200, raw: false, holdNext: false, release: () => {}, returned: 0 };
  const requests: { path: string; method: string; token: string }[] = [];
  await page.route('**/api/resources/shared-model-capacity?*', async route => {
    const request = route.request(), url = new URL(request.url()), value = structuredClone(control.value), status = control.status, raw = control.raw;
    requests.push({ path: url.pathname + url.search, method: request.method(), token: request.headers().authorization || '' });
    if (control.holdNext) { control.holdNext = false; await new Promise<void>(resolve => { control.release = resolve; }); }
    if (raw) await route.fulfill({ status, contentType: 'application/json', body: '{"protocolVersion":' }).catch(() => {});
    else await route.fulfill({ status, json: status === 200 ? value : { message: '共享模型容量当前不可读' } }).catch(() => {});
    control.returned++;
  });
  return { ...local, shared: control, sharedRequests: requests };
}

for (const width of [1440, 430]) {
  test(`共享模型容量显示双目录原身份与只读核对边界 ${width}px`, async ({ page }) => {
    await page.setViewportSize({ width, height: 1000 });
    const state = await fixture(page), { panel, refresh } = await openModelDiagnostics(page);
    const shared = panel.getByRole('region', { name: '同机共享模型容量', exact: true });
    await expect(shared.getByText(/共享账本采样/)).toBeVisible(); await expect(refresh).toBeEnabled();
    await expect(shared.getByRole('region', { name: '共享模型容量上限', exact: true })).toContainText('2 / 2');
    await expect(shared.getByText('本数据目录 · 记录版本 2 · 本地事实版本 1', { exact: true })).toBeVisible();
    await expect(shared.getByText('其他数据目录 · 记录版本 3 · 本地事实版本 2', { exact: true })).toBeVisible();
    await expect(shared.getByText(/请回到原数据目录/)).toBeVisible(); await expect(shared.getByText(/两处占用不相加/)).toBeVisible();
    for (const summary of await shared.locator('details > summary').all()) await summary.click();
    for (const identity of ['shared-remote-lease-1', 'shared-original-request-1', 'shared-model-request-1', 'shared-route-1', 'original-core-1', 'shared-task-execution-1']) await expect(shared.getByText(identity, { exact: true })).toBeVisible();
    expect(await shared.getByRole('button').count()).toBe(0); expect(await panel.getByRole('button').count()).toBe(1);
    expect(state.sharedRequests).toEqual([{ path: '/api/resources/shared-model-capacity?limit=50', method: 'GET', token: 'Bearer model-request-fixture-token' }]);
    expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true); expect(state.errors).toEqual([]); expect(state.posts).toEqual([]);
  });
}

test('共享预约尚未绑定时明确显示PREPARED且长来源只显示文本', async ({ page }) => {
  await page.setViewportSize({ width: 430, height: 1000 }); const state = await fixture(page), value = originalSharedModelCapacity();
  const literal = `<script>literal-shared-only</script>${'original-source-'.repeat(40)}`;
  Object.assign(value.items[0], { state: 'PREPARED', version: 1, localVersion: 0, modelRequestId: '', ownerCoreSessionId: literal });
  state.shared.value = value;
  const { panel } = await openModelDiagnostics(page), shared = panel.getByRole('region', { name: '同机共享模型容量', exact: true });
  await expect(shared.getByText('PREPARED · 已预留，尚未绑定模型请求', { exact: true })).toBeVisible();
  await expect(shared.getByText('尚未绑定，不代表已经发送 HTTP', { exact: true })).toBeVisible(); await expect(shared.getByText(literal, { exact: true })).toBeVisible();
  expect(await shared.locator('script').count()).toBe(0); expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true); expect(state.errors).toEqual([]);
});

test('共享读取失败与坏JSON只清除共享段，恢复空段不推断供应商停止', async ({ page }) => {
  await page.clock.install(); const state = await fixture(page), { panel, models, refresh } = await openModelDiagnostics(page);
  const shared = panel.getByRole('region', { name: '同机共享模型容量', exact: true });
  await expect(shared.getByText(/共享账本采样/)).toBeVisible(); await expect(refresh).toBeEnabled();
  await page.clock.runFor(10000); expect(state.sharedRequests).toHaveLength(1);
  state.shared.status = 503; await refresh.click(); await expect(shared.getByRole('alert')).toHaveText('共享模型容量当前不可读');
  await expect(shared.getByRole('region', { name: '共享模型容量上限', exact: true })).toHaveCount(0); await expect(models.getByText(/模型账本组装时间/)).toBeVisible();
  await expect(panel.getByText(/读取时快照/)).toBeVisible();
  state.shared.status = 200; state.shared.raw = true; await refresh.click(); await expect(shared.getByRole('alert')).toBeVisible(); await expect(shared.getByText(/共享账本采样/)).toHaveCount(0);
  state.shared.raw = false; state.shared.value = emptySharedModelCapacity(); await refresh.click();
  await expect(shared.getByText('本次共享账本未返回未释放预约；不证明供应商已停止执行或费用已结清。', { exact: true })).toBeVisible(); expect(state.errors).toEqual([]);
});

for (const [name, change] of [
  ['重复服务桶', (value: any) => { value.items[1].capacityKey = value.items[0].capacityKey; }],
  ['双授予来源', (value: any) => { value.items[0].remoteLease.owner.agentRunId = 'changed-run'; }],
  ['超量占用', (value: any) => { value.usedModel = value.total = 3; }],
] as const) {
  test(`共享界面拒绝${name}回执且不显示零占用`, async ({ page }) => {
    const state = await fixture(page), value = originalSharedModelCapacity(); change(value); state.shared.value = value;
    const { panel, models } = await openModelDiagnostics(page), shared = panel.getByRole('region', { name: '同机共享模型容量', exact: true });
    await expect(shared.getByRole('alert')).toContainText(/无效|不一致/); await expect(shared.getByRole('region', { name: '共享未释放预约', exact: true })).toHaveCount(0);
    await expect(models.getByText(/模型账本组装时间/)).toBeVisible(); expect(state.errors).toEqual([]);
  });
}

test('共享时间回退拒绝安装，合法后续原请求可重新读取', async ({ page }) => {
  const state = await fixture(page), { panel, refresh } = await openModelDiagnostics(page), shared = panel.getByRole('region', { name: '同机共享模型容量', exact: true });
  await expect(shared.getByText(/共享账本采样/)).toBeVisible(); await expect(refresh).toBeEnabled();
  const older = originalSharedModelCapacity(); older.capturedAt = '2026-12-09T05:30:00Z'; state.shared.value = older;
  await refresh.click(); await expect(shared.getByRole('alert')).toContainText('早于上次读取'); await expect(shared.getByText(/共享账本采样/)).toHaveCount(0);
  state.shared.value = originalSharedModelCapacity(); await refresh.click(); await expect(shared.getByText(/共享账本采样/)).toBeVisible(); expect(state.errors).toEqual([]);
});

test('断连取消共享读取，迟到结果不覆盖恢复后的原目录来源', async ({ page }) => {
  const state = await fixture(page), { panel, refresh } = await openModelDiagnostics(page), shared = panel.getByRole('region', { name: '同机共享模型容量', exact: true });
  await expect(shared.getByText(/共享账本采样/)).toBeVisible(); await expect(refresh).toBeEnabled();
  const stale = originalSharedModelCapacity(); stale.items[0].ownerCoreSessionId = 'late-stale-shared-core'; state.shared.value = stale; state.shared.holdNext = true;
  await refresh.click(); await expect.poll(() => state.sharedRequests.length).toBe(2);
  state.control.stateFailure = true; await page.evaluate(() => window.dispatchEvent(new Event('offline')));
  await expect(page.getByRole('button', { name: '本地核心未连接', exact: true })).toBeVisible(); await expect(shared.getByText('连接未确认，同机共享模型容量诊断已清除。', { exact: true })).toBeVisible();
  state.control.stateFailure = false; state.shared.value = originalSharedModelCapacity(); await page.evaluate(() => window.dispatchEvent(new Event('online')));
  await expect(page.getByRole('button', { name: '本地核心已连接', exact: true })).toBeVisible(); expect(state.sharedRequests).toHaveLength(2);
  await refresh.click(); await expect(shared.getByText(/共享账本采样/)).toBeVisible(); state.shared.release(); await expect.poll(() => state.shared.returned).toBe(3);
  await expect(shared.getByText('late-stale-shared-core', { exact: true })).toHaveCount(0); expect(state.errors).toEqual([]);
});

test('页面暂停、连接切换和离开设置均丢弃旧共享读取', async ({ page }) => {
  const state = await fixture(page), { panel, refresh } = await openModelDiagnostics(page), shared = panel.getByRole('region', { name: '同机共享模型容量', exact: true });
  await expect(shared.getByText(/共享账本采样/)).toBeVisible(); await expect(refresh).toBeEnabled();
  state.shared.holdNext = true; await refresh.click(); await expect.poll(() => state.sharedRequests.length).toBe(2);
  await page.evaluate(() => { window.dispatchEvent(new PageTransitionEvent('pagehide', { persisted: true })); window.dispatchEvent(new PageTransitionEvent('pageshow', { persisted: true })); });
  await expect(shared.getByText('页面已暂停，同机共享模型容量诊断已清除。', { exact: true })).toBeVisible();
  state.shared.release(); await expect.poll(() => state.shared.returned).toBe(2); await expect(shared.getByText(/共享账本采样/)).toHaveCount(0);
  await refresh.click(); await expect(shared.getByText(/共享账本采样/)).toBeVisible(); await expect(refresh).toBeEnabled();
  state.shared.holdNext = true; await refresh.click(); await expect.poll(() => state.sharedRequests.length).toBe(4);
  await page.getByRole('button', { name: '核心连接', exact: true }).click(); await page.getByLabel('本机核心地址', { exact: true }).fill('/chosen'); await page.getByLabel('访问令牌', { exact: true }).fill('chosen-shared-token');
  await page.getByRole('button', { name: '连接并验证', exact: true }).click(); await expect(page.getByRole('dialog')).toBeHidden(); await expect(shared.getByText(/共享账本采样/)).toHaveCount(0);
  expect(state.sharedRequests).toHaveLength(4); await refresh.click(); await expect(shared.getByText(/共享账本采样/)).toBeVisible();
  expect(state.sharedRequests[4]).toEqual({ path: '/chosen/api/resources/shared-model-capacity?limit=50', method: 'GET', token: 'Bearer chosen-shared-token' });
  state.shared.release(); await expect.poll(() => state.shared.returned).toBe(5); await expect(refresh).toBeEnabled();
  state.shared.holdNext = true; await refresh.click(); await expect.poll(() => state.sharedRequests.length).toBe(6);
  await page.getByRole('button', { name: '运行器与模型', exact: true }).click(); state.shared.release(); await expect.poll(() => state.shared.returned).toBe(6);
  await expect(shared).toHaveCount(0); expect(state.sharedRequests.every(item => item.method === 'GET')).toBe(true); expect(state.posts).toEqual([]); expect(state.errors).toEqual([]);
});
