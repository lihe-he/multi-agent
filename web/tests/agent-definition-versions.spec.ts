import { expect, test } from '@playwright/test';
import type { Page } from '@playwright/test';
import type { AgentDefinition } from '../src/types';

const definitionId = 'versioned-auditor';
const rootPath = `/api/agent-definitions/${definitionId}`;
const archivedAt = '2026-12-04T01:00:00Z';

async function fixture(page: Page) {
  const project = { id: 'current-project', name: '当前项目', path: 'fixture-only' };
  const currentRoute = { id: 'current-route', name: '当前 API 路由', engine: 'API', model: 'fixture', version: 1, enabled: true };
  const historicalRoute = { ...currentRoute, id: 'historical-route', name: '历史路由' };
  let current: AgentDefinition = { id: definitionId, version: 19, name: '现行核查员', role: 'reviewer', instructions: '当前职责规则。', capabilities: ['read', 'search'], scope: ['src/**'], maxCalls: 8, projectId: project.id, routeId: currentRoute.id, enabled: false };
  const versions = new Map<number, AgentDefinition>();
  for (let version = 1; version <= 18; version++) versions.set(version, { ...current, version, name: `历史核查员 v${version}`, role: 'researcher', instructions: `历史职责 v${version}：保留未知与原始证据。<script>literal data</script>`, capabilities: ['read'], scope: ['docs/**'], maxCalls: 2, routeId: historicalRoute.id, projectId: '', enabled: true });
  const pages: { before: number; limit: number }[] = [];
  const details: number[] = [];
  const writes: { expectedVersion: number; version: number }[] = [];
  const errors: string[] = [];
  const control = { holdBefore: -1, releasePage: null as (() => void) | null, heldPageFinished: false, holdDetail: 0, releaseDetail: null as (() => void) | null, heldDetailFinished: false,
    conflictOnce: false, loseReceiptOnce: false, invalidReceipt: '' as '' | 'id' | 'version' | 'partial', invalidPage: false, invalidDetail: false,
    holdRollback: false, releaseRollback: null as (() => void) | null };
  function bumpCurrent() {
    versions.set(current.version, { ...current });
    current = { ...current, version: current.version + 1, name: '另行更新的核查员' };
  }
  page.on('pageerror', error => errors.push(error.message));
  await page.route('**/api/**', async intercepted => {
    const request = intercepted.request(), url = new URL(request.url()), path = url.pathname;
    const send = (json: unknown) => intercepted.fulfill({ json });
    if (path === '/api/state') return send({ projects: [project], routes: [currentRoute, historicalRoute], tasks: [], profiles: [], memories: [], agentDefinitions: [current], system: { version: 'definition-versions-fixture', storageHealthy: true } });
    if (path === `${rootPath}/versions`) {
      const before = Number(url.searchParams.get('before') || 0), limit = Number(url.searchParams.get('limit') || 15);
      pages.push({ before, limit });
      const ordered = [current, ...versions.values()].filter(item => !before || item.version < before).sort((left, right) => right.version - left.version);
      const selected = ordered.slice(0, limit);
      const response = { definition: { ...current }, versions: selected.map(item => ({ version: item.version, name: item.name, role: item.role, current: item.version === current.version, source: item.version === 17 ? 'INTERNAL_UNKNOWN' : 'EDIT',
        ...(item.version !== current.version ? { archivedAt } : {}) })), hasMore: selected.length < ordered.length, next: selected.length < ordered.length ? selected.at(-1)!.version : 0 };
      if (control.invalidPage) return send({ ...response, versions: null });
      if (control.holdBefore === before) {
        control.holdBefore = -1;
        await new Promise<void>(resolve => { control.releasePage = resolve; });
        try { await send(response); } catch { /* The old dialog can abort its request. */ }
        control.heldPageFinished = true;
        return;
      }
      return send(response);
    }
    if (path.startsWith(`${rootPath}/versions/`)) {
      const version = Number(path.split('/').at(-1)); details.push(version);
      const response = version === current.version ? { ...current } : versions.get(version);
      if (!response) return intercepted.fulfill({ status: 404, json: { message: '版本不存在' } });
      if (control.invalidDetail) return send({ ...response, capabilities: null });
      if (control.holdDetail === version) {
        control.holdDetail = 0;
        await new Promise<void>(resolve => { control.releaseDetail = resolve; });
        try { await send(response); } catch { /* Switching versions can abort the previous detail request. */ }
        control.heldDetailFinished = true;
        return;
      }
      return send(response);
    }
    if (path === `${rootPath}/rollback` && request.method() === 'POST') {
      const body = request.postDataJSON(); writes.push(body);
      if (control.holdRollback) {
        control.holdRollback = false;
        await new Promise<void>(resolve => { control.releaseRollback = resolve; });
      }
      if (control.conflictOnce) { control.conflictOnce = false; bumpCurrent(); }
      if (body.expectedVersion !== current.version) return intercepted.fulfill({ status: 409, json: { message: 'Agent 定义已变化，请刷新后编辑' } });
      const source = versions.get(body.version);
      if (!source) return intercepted.fulfill({ status: 400, json: { message: '只能回退到历史版本' } });
      versions.set(current.version, { ...current });
      current = { ...current, version: current.version + 1, name: source.name, role: source.role, instructions: source.instructions, capabilities: [...source.capabilities], scope: [...source.scope], maxCalls: source.maxCalls };
      if (control.loseReceiptOnce) { control.loseReceiptOnce = false; return intercepted.abort('connectionreset'); }
      if (control.invalidReceipt === 'partial') {
        const { projectId: ignoredProject, routeId: ignoredRoute, ...withoutBindings } = current;
        return send(withoutBindings);
      }
      if (control.invalidReceipt) return send({ ...current, name: '错误回执中的名称', ...(control.invalidReceipt === 'id' ? { id: 'other-definition' } : { version: 999 }) });
      return send(current);
    }
    return send({});
  });
  return { project, currentRoute, historicalRoute, pages, details, writes, errors, control, bumpCurrent, current: () => current, versions };
}

async function openVersions(page: Page) {
  await page.goto('/');
  await page.getByRole('button', { name: '资源与设置', exact: true }).click();
  await page.getByRole('button', { name: '动态副 Agent', exact: true }).click();
  await page.getByRole('button', { name: '版本与回退', exact: true }).click();
  const dialog = page.getByRole('dialog');
  await expect(dialog.getByText('当前 v19', { exact: true })).toBeVisible();
  await expect(dialog.getByRole('region', { name: '职责 v19 内容' })).toBeVisible();
  return dialog;
}

for (const width of [1440, 430]) {
  test.describe(`职责历史 ${width}px`, () => {
    test.use({ viewport: { width, height: 1000 } });

    test('有界读取历史并明确确认回退，保留当前路由项目和停用状态', async ({ page }, info) => {
      const state = await fixture(page), dialog = await openVersions(page);
      const create = dialog.getByRole('button', { name: '按所选内容创建新版本' });
      await expect(create).toBeDisabled();
      await expect(dialog.getByLabel('职责历史版本').locator('option')).toHaveCount(15);
      await dialog.getByRole('button', { name: '读取更早版本', exact: true }).click();
      await expect(dialog.getByLabel('职责历史版本').locator('option')).toHaveCount(19);
      await expect(dialog.getByRole('button', { name: '读取更早版本', exact: true })).toHaveCount(0);
      expect(state.pages).toEqual([{ before: 0, limit: 15 }, { before: 5, limit: 15 }]);
      await dialog.getByLabel('职责历史版本').selectOption('2');
      const detail = dialog.getByRole('region', { name: '职责 v2 内容' });
      await expect(detail).toContainText('历史职责 v2');
      await expect(detail).toContainText('<script>literal data</script>');
      await expect(detail).toContainText('归档于');
      await expect(detail).toContainText('编辑保存');
      await expect(detail).not.toContainText('EDIT');
      await expect(detail).not.toContainText('发布时间');
      const bindings = dialog.getByRole('region', { name: '当前定义与绑定' });
      await expect(bindings).toContainText(state.project.name);
      await expect(bindings).toContainText(state.currentRoute.name);
      await expect(bindings).toContainText('已停用');
      await expect(create).toBeDisabled(); expect(state.writes).toHaveLength(0);
      const confirmation = dialog.getByRole('checkbox', { name: '确认以 v2 的职责内容创建 v20' });
      await confirmation.check(); await expect(create).toBeEnabled();
      await expect.poll(() => page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true);
      await page.screenshot({ path: info.outputPath('definition-history-confirmation.png') });
      await create.click();
      await expect(dialog.getByRole('status').filter({ hasText: '已按 v2 的职责内容创建 v20' })).toBeVisible();
      expect(state.writes).toEqual([{ expectedVersion: 19, version: 2 }]);
      expect(state.current()).toMatchObject({ id: definitionId, version: 20, projectId: state.project.id, routeId: state.currentRoute.id, enabled: false, name: '历史核查员 v2', scope: ['docs/**'], maxCalls: 2 });
      await expect(dialog.getByText('当前 v20', { exact: true })).toBeVisible();
      await expect(create).toBeDisabled();
      expect(state.versions.get(19)?.instructions).toBe('当前职责规则。');
      expect(state.errors).toEqual([]);
    });

    test('冲突保留历史选择，刷新当前版本后必须再次确认', async ({ page }) => {
      const state = await fixture(page), dialog = await openVersions(page);
      await dialog.getByLabel('职责历史版本').selectOption('18');
      const create = dialog.getByRole('button', { name: '按所选内容创建新版本' });
      await dialog.getByRole('checkbox', { name: '确认以 v18 的职责内容创建 v20' }).check();
      state.control.conflictOnce = true;
      await create.click();
      await expect(dialog.getByRole('alert')).toContainText('Agent 定义已变化');
      await expect(create).toBeDisabled();
      await expect(dialog.getByLabel('职责历史版本')).toHaveValue('18');
      await dialog.getByRole('button', { name: '刷新版本', exact: true }).click();
      await expect(dialog.getByText('当前 v20', { exact: true })).toBeVisible();
      const confirmation = dialog.getByRole('checkbox', { name: '确认以 v18 的职责内容创建 v21' });
      await expect(confirmation).not.toBeChecked(); await expect(create).toBeDisabled();
      expect(state.writes).toHaveLength(1);
      await confirmation.check(); await create.click();
      await expect(dialog.getByText('当前 v21', { exact: true })).toBeVisible();
      expect(state.writes).toEqual([{ expectedVersion: 19, version: 18 }, { expectedVersion: 20, version: 18 }]);
      expect(state.errors).toEqual([]);
    });
  });
}

test('详情切换丢弃迟到响应，关闭重开不复用旧列表', async ({ page }) => {
  const state = await fixture(page), dialog = await openVersions(page);
  state.control.holdDetail = 18;
  await dialog.getByLabel('职责历史版本').selectOption('18');
  await expect.poll(() => !!state.control.releaseDetail).toBe(true);
  await expect(dialog.getByRole('button', { name: '按所选内容创建新版本' })).toBeDisabled();
  await dialog.getByLabel('职责历史版本').selectOption('17');
  await expect(dialog.getByRole('region', { name: '职责 v17 内容' })).toBeVisible();
  await expect(dialog.getByRole('region', { name: '职责 v17 内容' })).toContainText('职责快照');
  await expect(dialog.getByRole('region', { name: '职责 v17 内容' })).not.toContainText('INTERNAL_UNKNOWN');
  state.control.releaseDetail!(); await expect.poll(() => state.control.heldDetailFinished).toBe(true);
  await expect(dialog.getByRole('region', { name: '职责 v17 内容' })).toBeVisible();
  await expect(dialog.getByRole('region', { name: '职责 v18 内容' })).toHaveCount(0);
  state.control.holdBefore = 0;
  await dialog.getByRole('button', { name: '刷新版本', exact: true }).click();
  await expect.poll(() => !!state.control.releasePage).toBe(true);
  await dialog.getByRole('button', { name: '关闭', exact: true }).click();
  await expect(dialog).toHaveCount(0);
  state.bumpCurrent();
  await page.getByRole('button', { name: '版本与回退', exact: true }).click();
  await expect(dialog.getByText('当前 v20', { exact: true })).toBeVisible();
  state.control.releasePage!(); await expect.poll(() => state.control.heldPageFinished).toBe(true);
  await expect(dialog.getByText('当前 v20', { exact: true })).toBeVisible();
  expect(state.writes).toHaveLength(0); expect(state.errors).toEqual([]);
});

test('父页面发现新定义即废止确认，重新读取后保留所选历史', async ({ page }) => {
  const state = await fixture(page), dialog = await openVersions(page);
  await dialog.getByLabel('职责历史版本').selectOption('18');
  const create = dialog.getByRole('button', { name: '按所选内容创建新版本' });
  await dialog.getByRole('checkbox', { name: '确认以 v18 的职责内容创建 v20' }).check();
  await expect(create).toBeEnabled();
  state.bumpCurrent();
  await expect(dialog.getByText('当前 v20', { exact: true })).toBeVisible();
  await expect(dialog.getByLabel('职责历史版本')).toHaveValue('18');
  await expect(dialog.getByRole('checkbox', { name: '确认以 v18 的职责内容创建 v21' })).not.toBeChecked();
  await expect(create).toBeDisabled();
  expect(state.writes).toHaveLength(0); expect(state.pages.every(item => item.limit === 15)).toBe(true); expect(state.errors).toEqual([]);
});

test('回退在途锁定选择和关闭，重复提交只创建一次新版本', async ({ page }) => {
  const state = await fixture(page), dialog = await openVersions(page);
  await dialog.getByLabel('职责历史版本').selectOption('18');
  await dialog.getByRole('checkbox', { name: '确认以 v18 的职责内容创建 v20' }).check();
  state.control.holdRollback = true;
  await dialog.getByRole('button', { name: '按所选内容创建新版本' }).click();
  await expect.poll(() => !!state.control.releaseRollback).toBe(true);
  await expect(dialog.getByLabel('职责历史版本')).toBeDisabled();
  await expect(dialog.getByRole('button', { name: '关闭', exact: true })).toBeDisabled();
  await dialog.getByRole('button', { name: '关闭对话框', exact: true }).click();
  await page.keyboard.press('Escape'); await expect(dialog).toBeVisible();
  await dialog.locator('form').evaluate(form => {
    form.dispatchEvent(new Event('submit', { bubbles: true, cancelable: true }));
    form.dispatchEvent(new Event('submit', { bubbles: true, cancelable: true }));
  });
  state.control.releaseRollback!();
  await expect(dialog.getByText('当前 v20', { exact: true })).toBeVisible();
  expect(state.writes).toHaveLength(1); expect(state.errors).toEqual([]);
});

test('保存成功但响应丢失只重新读取事实，不自动再次回退', async ({ page }) => {
  const state = await fixture(page), dialog = await openVersions(page);
  await dialog.getByLabel('职责历史版本').selectOption('18');
  await dialog.getByRole('checkbox', { name: '确认以 v18 的职责内容创建 v20' }).check();
  state.control.loseReceiptOnce = true;
  const create = dialog.getByRole('button', { name: '按所选内容创建新版本' });
  await create.click();
  await expect(dialog.getByRole('alert')).toContainText('回退回执未确认');
  await expect(create).toBeDisabled();
  await dialog.getByRole('button', { name: '刷新版本', exact: true }).click();
  await expect(dialog.getByText('当前 v20', { exact: true })).toBeVisible();
  await expect(dialog.getByRole('checkbox', { name: '确认以 v18 的职责内容创建 v21' })).not.toBeChecked();
  await expect(create).toBeDisabled();
  expect(state.writes).toHaveLength(1); expect(state.current().version).toBe(20); expect(state.errors).toEqual([]);
});

for (const mismatch of ['id', 'version'] as const) {
  test(`拒绝回退成功响应中的错误${mismatch === 'id' ? '定义归属' : '版本编号'}，刷新当前事实后重新确认`, async ({ page }) => {
    const state = await fixture(page), dialog = await openVersions(page);
    await dialog.getByLabel('职责历史版本').selectOption('18');
    await dialog.getByRole('checkbox', { name: '确认以 v18 的职责内容创建 v20' }).check();
    state.control.invalidReceipt = mismatch;
    const create = dialog.getByRole('button', { name: '按所选内容创建新版本' });
    await create.click();
    await expect(dialog.getByRole('alert')).toContainText('回退回执未确认');
    await expect(dialog.getByRole('alert')).toContainText('职责编号或新版本与本次回退不一致');
    await expect(create).toBeDisabled();
    await expect(dialog.getByText('当前 v999', { exact: true })).toHaveCount(0);
    await expect(page.getByRole('dialog', { name: '职责版本 · 错误回执中的名称', exact: true })).toHaveCount(0);
    await expect(dialog.getByLabel('职责历史版本')).toHaveValue('18');
    expect(state.writes).toHaveLength(1);
    await dialog.getByRole('button', { name: '刷新版本', exact: true }).click();
    await expect(dialog.getByText('当前 v20', { exact: true })).toBeVisible();
    await expect(dialog.getByRole('checkbox', { name: '确认以 v18 的职责内容创建 v21' })).not.toBeChecked();
    await expect(create).toBeDisabled();
    expect(state.writes).toHaveLength(1); expect(state.errors).toEqual([]);
  });
}

test('损坏的版本列表和详情保持错误提示，恢复读取后继续核对', async ({ page }) => {
  const state = await fixture(page), dialog = await openVersions(page);
  const create = dialog.getByRole('button', { name: '按所选内容创建新版本' });
  state.control.invalidPage = true;
  await dialog.getByRole('button', { name: '刷新版本', exact: true }).click();
  await expect(dialog.getByRole('alert')).toContainText('职责版本列表回执无效');
  await expect(create).toBeDisabled();
  state.control.invalidPage = false;
  await dialog.getByRole('button', { name: '刷新版本', exact: true }).click();
  await expect(dialog.getByRole('alert')).toHaveCount(0);
  state.control.invalidDetail = true;
  await dialog.getByLabel('职责历史版本').selectOption('18');
  await expect(dialog.getByRole('alert')).toContainText('职责快照回执不完整');
  await expect(dialog.getByRole('region', { name: '职责 v18 内容' })).toHaveCount(0);
  await expect(create).toBeDisabled();
  state.control.invalidDetail = false;
  await dialog.getByRole('button', { name: '刷新版本', exact: true }).click();
  await expect(dialog.getByRole('region', { name: '职责 v18 内容' })).toBeVisible();
  await expect(dialog.getByRole('checkbox', { name: '确认以 v18 的职责内容创建 v20' })).not.toBeChecked();
  expect(state.writes).toHaveLength(0); expect(state.errors).toEqual([]);
});

test('正确编号和版本的残缺回退回执仍视为未确认，完整绑定不能被清空', async ({ page }) => {
  const state = await fixture(page), dialog = await openVersions(page);
  await dialog.getByLabel('职责历史版本').selectOption('18');
  await dialog.getByRole('checkbox', { name: '确认以 v18 的职责内容创建 v20' }).check();
  state.control.invalidReceipt = 'partial';
  const create = dialog.getByRole('button', { name: '按所选内容创建新版本' });
  await create.click();
  await expect(dialog.getByRole('alert')).toContainText('回退回执未确认');
  await expect(dialog.getByRole('region', { name: '当前定义与绑定' })).toContainText(state.currentRoute.name);
  await expect(dialog.getByRole('region', { name: '当前定义与绑定' })).toContainText(state.project.name);
  await expect(dialog.getByRole('region', { name: '当前定义与绑定' })).toContainText('已停用');
  await expect(create).toBeDisabled();
  await dialog.getByRole('button', { name: '刷新版本', exact: true }).click();
  await expect(dialog.getByText('当前 v20', { exact: true })).toBeVisible();
  await expect(create).toBeDisabled();
  expect(state.writes).toHaveLength(1); expect(state.errors).toEqual([]);
});
