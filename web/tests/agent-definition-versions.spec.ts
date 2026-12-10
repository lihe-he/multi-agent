import { expect, test } from '@playwright/test';
import type { Page } from '@playwright/test';
import type { AgentDefinition } from '../src/types';
import { candidateContent, createCandidateProtocol } from './agent-definition-candidate-fixture';

const definitionId = 'versioned-auditor';
const rootPath = `/api/agent-definitions/${definitionId}`;
const archivedAt = '2026-12-04T01:00:00Z';

async function fixture(page: Page) {
  const project = { id: 'current-project', name: '当前项目', path: 'fixture-only' };
  const currentRoute = { id: 'current-route', name: '当前 API 路由', engine: 'API', model: 'fixture', version: 1, enabled: true };
  const historicalRoute = { ...currentRoute, id: 'historical-route', name: '历史路由' };
  let current: AgentDefinition = { id: definitionId, version: 19, name: '现行核查员', role: 'reviewer', instructions: '当前职责规则。', capabilities: ['read', 'search'], scope: ['src/**'], maxCalls: 8, projectId: project.id, routeId: currentRoute.id, enabled: false };
  let configurationReads = 0;
  const versions = new Map<number, AgentDefinition>();
  for (let version = 1; version <= 18; version++) versions.set(version, { ...current, version, name: `历史核查员 v${version}`, role: 'researcher', instructions: `历史职责 v${version}：保留未知与原始证据。<script>literal data</script>`, capabilities: ['read'], scope: ['docs/**'], maxCalls: 2, routeId: historicalRoute.id, projectId: '', enabled: true });
  const pages: { before: number; limit: number }[] = [];
  const details: number[] = [];
  const errors: string[] = [];
  const control = { holdBefore: -1, releasePage: null as (() => void) | null, heldPageFinished: false, holdDetail: 0, releaseDetail: null as (() => void) | null, heldDetailFinished: false,
    conflictOnce: false, invalidPage: false, invalidDetail: false, failConfigurationOnce: false };
  function bumpCurrent() {
    versions.set(current.version, { ...current });
    current = { ...current, version: current.version + 1, name: '另行更新的核查员' };
  }
  const candidates = createCandidateProtocol({ definitions: () => [current], route: currentRoute,
    beforeCreate: () => { if (control.conflictOnce) { control.conflictOnce = false; bumpCurrent(); } },
    contentForRequest: body => {
      const source = versions.get(body.sourceVersion!);
      if (!source) throw new Error('Missing historical fixture');
      return { ...candidateContent(current), name: source.name, role: source.role, instructions: source.instructions,
        capabilities: [...source.capabilities], scope: [...source.scope], maxCalls: source.maxCalls };
    } });
  const writes = candidates.candidatePosts;
  page.on('pageerror', error => errors.push(error.message));
  await page.route('**/workbench-config.json', intercepted => {
    configurationReads++;
    if (control.failConfigurationOnce) {
      control.failConfigurationOnce = false;
      return intercepted.fulfill({ status: 503, json: { message: '配置暂时不可用' } });
    }
    return intercepted.fulfill({ json: { apiBaseUrl: '' } });
  });
  await page.route('**/api/**', async intercepted => {
    const request = intercepted.request(), url = new URL(request.url()), path = url.pathname;
    const send = (json: unknown) => intercepted.fulfill({ json });
    if (await candidates.handle(intercepted)) return;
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
    if (path === `${rootPath}/rollback`) throw new Error('Historical content must create an unpublished candidate');
    return send({});
  });
  return { project, currentRoute, historicalRoute, pages, details, writes, errors, control, candidates, bumpCurrent, current: () => current, versions, configurationReads: () => configurationReads };
}

async function openVersions(page: Page) {
  await page.goto('/');
  const connected = page.getByRole('button', { name: '本地核心已连接', exact: true });
  const retry = page.getByRole('button', { name: '重试连接', exact: true, disabled: false });
  await expect.poll(async () => await connected.isVisible() || await retry.isVisible(), { timeout: 15000 }).toBe(true);
  if (!(await connected.isVisible())) {
    await retry.click();
  }
  await expect(connected).toBeVisible();
  await page.getByRole('button', { name: '资源与设置', exact: true }).click();
  await page.getByRole('button', { name: '动态副 Agent', exact: true }).click();
  await page.getByRole('button', { name: '版本与回退', exact: true }).click();
  const dialog = page.getByRole('dialog', { name: /^职责版本 · / });
  await expect(dialog.getByText('当前 v19', { exact: true })).toBeVisible();
  await expect(dialog.getByRole('region', { name: '职责 v19 内容' })).toBeVisible();
  return dialog;
}

for (const width of [1440, 430]) {
  test.describe(`职责历史 ${width}px`, () => {
    test.use({ viewport: { width, height: 1000 } });

    test('有界读取历史并明确确认候选，保留当前路由项目和停用状态', async ({ page }, info) => {
      const state = await fixture(page), dialog = await openVersions(page);
      const create = dialog.getByRole('button', { name: '用历史内容保存候选' });
      await expect(create).toBeDisabled();
      await expect(dialog.getByLabel('职责历史版本').locator('option')).toHaveCount(15);
      await dialog.getByRole('button', { name: '读取更早版本', exact: true }).click();
      await expect(dialog.getByLabel('职责历史版本').locator('option')).toHaveCount(19);
      await expect(dialog.getByRole('button', { name: '读取更早版本', exact: true })).toHaveCount(0);
      expect(state.configurationReads()).toBeGreaterThanOrEqual(1);
      expect(state.configurationReads()).toBeLessThanOrEqual(2);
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
      const confirmation = dialog.getByRole('checkbox', { name: '确认以 v2 的职责内容建立未发布候选' });
      await confirmation.check(); await expect(create).toBeEnabled();
      await expect.poll(() => page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true);
      await page.screenshot({ path: info.outputPath('definition-history-confirmation.png') });
      await create.click();
      await expect(dialog).toHaveCount(0);
      const candidateDialog = page.getByRole('dialog', { name: '职责候选、试运行与发布' });
      await expect(candidateDialog.getByRole('region', { name: '不可变职责候选' })).toContainText('历史核查员 v2');
      expect(state.writes).toHaveLength(1);
      expect(state.writes[0]).toMatchObject({ definitionId, expectedBaseVersion: 19, source: 'ROLLBACK', sourceVersion: 2 });
      expect(state.current()).toMatchObject({ id: definitionId, version: 19, projectId: state.project.id, routeId: state.currentRoute.id, enabled: false, name: '现行核查员' });
      expect([...state.candidates.candidates.values()][0].definition).toMatchObject({ projectId: state.project.id, routeId: state.currentRoute.id, enabled: false, name: '历史核查员 v2', scope: ['docs/**'], maxCalls: 2 });
      expect(state.versions.has(19)).toBe(false);
      expect(state.candidates.trialPosts).toHaveLength(0); expect(state.candidates.publicationPosts).toHaveLength(0);
      expect(state.errors).toEqual([]);
    });

    test('冲突保留历史选择，刷新当前版本后必须再次确认', async ({ page }) => {
      const state = await fixture(page), dialog = await openVersions(page);
      await dialog.getByLabel('职责历史版本').selectOption('18');
      const create = dialog.getByRole('button', { name: '用历史内容保存候选' });
      await dialog.getByRole('checkbox', { name: '确认以 v18 的职责内容建立未发布候选' }).check();
      state.control.conflictOnce = true;
      await create.click();
      await expect(dialog.getByRole('alert')).toContainText('Agent 定义已变化');
      await expect(create).toBeDisabled();
      await expect(dialog.getByLabel('职责历史版本')).toHaveValue('18');
      await dialog.getByRole('button', { name: '刷新版本', exact: true }).click();
      await expect(dialog.getByText('当前 v20', { exact: true })).toBeVisible();
      const confirmation = dialog.getByRole('checkbox', { name: '确认以 v18 的职责内容建立未发布候选' });
      await expect(confirmation).not.toBeChecked(); await expect(create).toBeDisabled();
      expect(state.writes).toHaveLength(1);
      await confirmation.check(); await create.click();
      await expect(page.getByRole('dialog', { name: '职责候选、试运行与发布' })).toBeVisible();
      expect(state.writes.map(({ definitionId: id, expectedBaseVersion, source, sourceVersion }) => ({ definitionId: id, expectedBaseVersion, source, sourceVersion })))
        .toEqual([{ definitionId, expectedBaseVersion: 19, source: 'ROLLBACK', sourceVersion: 18 }, { definitionId, expectedBaseVersion: 20, source: 'ROLLBACK', sourceVersion: 18 }]);
      expect(state.current().version).toBe(20); expect(state.candidates.publicationPosts).toHaveLength(0);
      expect(state.errors).toEqual([]);
    });
  });
}

test('配置首次失败后明确重试，职责历史仍只读取原两页', async ({ page }) => {
  const state = await fixture(page);
  state.control.failConfigurationOnce = true;
  const dialog = await openVersions(page);
  await expect(dialog.getByLabel('职责历史版本').locator('option')).toHaveCount(15);
  await dialog.getByRole('button', { name: '读取更早版本', exact: true }).click();
  await expect(dialog.getByLabel('职责历史版本').locator('option')).toHaveCount(19);
  expect(state.configurationReads()).toBe(2);
  expect(state.pages).toEqual([{ before: 0, limit: 15 }, { before: 5, limit: 15 }]);
  expect(state.writes).toHaveLength(0);
  expect(state.errors).toEqual([]);
});

test('详情切换丢弃迟到响应，关闭重开不复用旧列表', async ({ page }) => {
  const state = await fixture(page), dialog = await openVersions(page);
  state.control.holdDetail = 18;
  await dialog.getByLabel('职责历史版本').selectOption('18');
  await expect.poll(() => !!state.control.releaseDetail).toBe(true);
  await expect(dialog.getByRole('button', { name: '用历史内容保存候选' })).toBeDisabled();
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
  const create = dialog.getByRole('button', { name: '用历史内容保存候选' });
  await dialog.getByRole('checkbox', { name: '确认以 v18 的职责内容建立未发布候选' }).check();
  await expect(create).toBeEnabled();
  state.bumpCurrent();
  await expect(dialog.getByText('当前 v20', { exact: true })).toBeVisible();
  await expect(dialog.getByLabel('职责历史版本')).toHaveValue('18');
  await expect(dialog.getByRole('checkbox', { name: '确认以 v18 的职责内容建立未发布候选' })).not.toBeChecked();
  await expect(create).toBeDisabled();
  expect(state.writes).toHaveLength(0); expect(state.pages.every(item => item.limit === 15)).toBe(true); expect(state.errors).toEqual([]);
});

test('历史候选在途锁定选择和关闭，重复提交只创建一次候选', async ({ page }) => {
  const state = await fixture(page), dialog = await openVersions(page);
  await dialog.getByLabel('职责历史版本').selectOption('18');
  await dialog.getByRole('checkbox', { name: '确认以 v18 的职责内容建立未发布候选' }).check();
  state.candidates.control.holdCreate = true;
  await dialog.getByRole('button', { name: '用历史内容保存候选' }).click();
  await expect.poll(() => !!state.candidates.control.releaseCreate).toBe(true);
  await expect(dialog.getByLabel('职责历史版本')).toBeDisabled();
  await expect(dialog.getByRole('button', { name: '关闭', exact: true })).toBeDisabled();
  await dialog.getByRole('button', { name: '关闭对话框', exact: true }).click();
  await page.keyboard.press('Escape'); await expect(dialog).toBeVisible();
  await dialog.locator('form').evaluate(form => {
    form.dispatchEvent(new Event('submit', { bubbles: true, cancelable: true }));
    form.dispatchEvent(new Event('submit', { bubbles: true, cancelable: true }));
  });
  state.candidates.control.releaseCreate!();
  await expect(dialog).toHaveCount(0);
  await expect(page.getByRole('dialog', { name: '职责候选、试运行与发布' })).toBeVisible();
  expect(state.writes).toHaveLength(1); expect(state.current().version).toBe(19); expect(state.errors).toEqual([]);
});

test('保存成功但响应丢失只重新读取事实，不自动再次回退', async ({ page }) => {
  const state = await fixture(page), dialog = await openVersions(page);
  await dialog.getByLabel('职责历史版本').selectOption('18');
  await dialog.getByRole('checkbox', { name: '确认以 v18 的职责内容建立未发布候选' }).check();
  state.candidates.control.loseCreateOnce = true;
  const create = dialog.getByRole('button', { name: '用历史内容保存候选' });
  await create.click();
  await expect(dialog.getByRole('alert')).toBeVisible();
  await expect(create).toBeDisabled();
  await dialog.getByRole('button', { name: '读取原候选', exact: true }).click();
  await expect(page.getByRole('dialog', { name: '职责候选、试运行与发布' })).toBeVisible();
  expect(state.candidates.candidateReads).toContain(state.writes[0].requestId);
  expect(state.writes).toHaveLength(1); expect(state.current().version).toBe(19); expect(state.errors).toEqual([]);
});

for (const mismatch of ['id', 'base'] as const) {
  test(`拒绝历史候选响应中的错误${mismatch === 'id' ? '候选归属' : '基准版本'}，读取原编号核对`, async ({ page }) => {
    const state = await fixture(page), dialog = await openVersions(page);
    await dialog.getByLabel('职责历史版本').selectOption('18');
    await dialog.getByRole('checkbox', { name: '确认以 v18 的职责内容建立未发布候选' }).check();
    state.candidates.control.invalidCandidate = mismatch;
    const create = dialog.getByRole('button', { name: '用历史内容保存候选' });
    await create.click();
    await expect(dialog.getByRole('alert')).toBeVisible();
    await expect(create).toBeDisabled();
    await expect(dialog.getByText('当前 v999', { exact: true })).toHaveCount(0);
    await expect(page.getByRole('dialog', { name: '职责版本 · 错误回执中的名称', exact: true })).toHaveCount(0);
    await expect(dialog.getByLabel('职责历史版本')).toHaveValue('18');
    expect(state.writes).toHaveLength(1);
    await dialog.getByRole('button', { name: '读取原候选', exact: true }).click();
    await expect(page.getByRole('dialog', { name: '职责候选、试运行与发布' })).toBeVisible();
    expect(state.writes).toHaveLength(1); expect(state.current().version).toBe(19); expect(state.errors).toEqual([]);
  });
}

test('损坏的版本列表和详情保持错误提示，恢复读取后继续核对', async ({ page }) => {
  const state = await fixture(page), dialog = await openVersions(page);
  const create = dialog.getByRole('button', { name: '用历史内容保存候选' });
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
  await expect(dialog.getByRole('checkbox', { name: '确认以 v18 的职责内容建立未发布候选' })).not.toBeChecked();
  expect(state.writes).toHaveLength(0); expect(state.errors).toEqual([]);
});

test('正确编号和版本的残缺回退回执仍视为未确认，完整绑定不能被清空', async ({ page }) => {
  const state = await fixture(page), dialog = await openVersions(page);
  await dialog.getByLabel('职责历史版本').selectOption('18');
  await dialog.getByRole('checkbox', { name: '确认以 v18 的职责内容建立未发布候选' }).check();
  state.candidates.control.invalidCandidate = 'partial';
  const create = dialog.getByRole('button', { name: '用历史内容保存候选' });
  await create.click();
  await expect(dialog.getByRole('alert')).toContainText('候选职责内容不完整');
  await expect(dialog.getByRole('region', { name: '当前定义与绑定' })).toContainText(state.currentRoute.name);
  await expect(dialog.getByRole('region', { name: '当前定义与绑定' })).toContainText(state.project.name);
  await expect(dialog.getByRole('region', { name: '当前定义与绑定' })).toContainText('已停用');
  await expect(create).toBeDisabled();
  await dialog.getByRole('button', { name: '读取原候选', exact: true }).click();
  await expect(page.getByRole('dialog', { name: '职责候选、试运行与发布' })).toBeVisible();
  expect(state.writes).toHaveLength(1); expect(state.current().version).toBe(19); expect(state.errors).toEqual([]);
});
