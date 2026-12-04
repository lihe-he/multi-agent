import { readFile } from 'node:fs/promises';
import { expect, test } from '@playwright/test';
import type { Page } from '@playwright/test';
import type { AgentDefinition } from '../src/types';

const originalMarkdown = `---
schemaVersion: 1
id: portable-auditor
name: "可移植核查员"
role: reviewer
capabilities: [read, search]
scope: ["src/**"]
maxCalls: 4
enabled: true
---

核对原始证据并保留未知项。
`;

async function fixture(page: Page) {
  const project = { id: 'markdown-project', name: '模板验证项目', path: 'fixture-only' };
  const route = { id: 'markdown-route', name: '本机 API', engine: 'API', model: 'fixture', enabled: true, version: 1 };
  const definitions: AgentDefinition[] = [{ id: 'portable-auditor', name: '可移植核查员', version: 1, role: 'reviewer', instructions: '核对原始证据并保留未知项。', capabilities: ['read', 'search'], scope: ['src/**'], maxCalls: 4, enabled: true }];
  const previews: { markdown: string; projectId: string; id?: string }[] = [];
  const imports: { id: string; markdown: string; projectId: string; routeId: string; expectedVersion?: number }[] = [];
  const errors: string[] = [];
  const control = { holdPreview: false, releasePreview: null as (() => void) | null, previewFinished: 0, holdImport: false, releaseImport: null as (() => void) | null, failStateOnce: false, loseImportReceiptOnce: false };
  page.on('pageerror', error => errors.push(error.message));
  await page.route('**/api/**', async intercepted => {
    const request = intercepted.request(), path = new URL(request.url()).pathname;
    const send = (json: unknown) => intercepted.fulfill({ json });
    if (path === '/api/state') {
      if (control.failStateOnce) { control.failStateOnce = false; return intercepted.fulfill({ status: 503, json: { message: '临时读取失败' } }); }
      return send({ projects: [project], routes: [route], tasks: [], profiles: [], memories: [], agentDefinitions: definitions, system: { version: 'markdown-fixture', storageHealthy: true } });
    }
    if (path === '/api/agent-definitions/portable-auditor/markdown') return send({ fileName: 'portable-auditor.md', markdown: originalMarkdown });
    if (path === '/api/agent-definitions/markdown/preview') {
      const body = request.postDataJSON(); previews.push(body);
      const definitionId = body.markdown.includes('id: portable-auditor\n') ? 'portable-auditor' : body.id;
      const found = definitions.find(item => item.id === definitionId);
      const existing = found ? { id: found.id, name: found.name, version: found.version } : null;
      const parsed = { ...definitions[0], id: definitionId, name: body.markdown.includes('改版核查员') ? '改版核查员' : body.markdown.includes('无编号核查员') ? '无编号核查员' : definitions[0].name };
      if (control.holdPreview) {
        control.holdPreview = false;
        await new Promise<void>(resolve => { control.releasePreview = resolve; });
      }
      try { await send({ valid: true, parsed, existing, permissionBoundaryNote: '进行中任务保留原快照版本，实际权限仍受根任务约束。' }); }
      catch { /* A page reload can abort the original preview response. */ }
      control.previewFinished++;
      return;
    }
    if (path === '/api/agent-definitions/markdown/import') {
      const body = request.postDataJSON(); imports.push(body);
      if (control.holdImport) await new Promise<void>(resolve => { control.releaseImport = resolve; });
      const existing = definitions.find(item => item.id === body.id);
      if (existing && body.expectedVersion !== existing.version) return intercepted.fulfill({ status: 409, json: { message: 'Agent 定义已变化，请刷新后编辑' } });
      const saved = { ...definitions[0], id: body.id, version: (existing?.version || 0) + 1, projectId: body.projectId, routeId: body.routeId, name: body.markdown.includes('改版核查员') ? '改版核查员' : body.markdown.includes('无编号核查员') ? '无编号核查员' : definitions[0].name };
      if (existing) Object.assign(existing, saved); else definitions.push(saved);
      if (control.loseImportReceiptOnce) { control.loseImportReceiptOnce = false; return intercepted.fulfill({ status: 500, json: { message: '导入回执未确认' } }); }
      return send(saved);
    }
    return send({});
  });
  return { project, route, definitions, previews, imports, errors, control };
}

async function openDefinitions(page: Page) {
  await page.goto('/');
  await page.getByRole('button', { name: '资源与设置', exact: true }).click();
  await page.getByRole('button', { name: '动态副 Agent', exact: true }).click();
  await expect(page.getByRole('heading', { name: '动态副 Agent 定义', exact: true })).toBeVisible();
}

async function openImport(page: Page) {
  await page.getByRole('button', { name: '导入 Markdown 模板', exact: true }).click();
  return page.getByRole('dialog', { name: '导入 Markdown 职责模板' });
}

for (const width of [1440, 430]) {
  test.describe(`职责 Markdown ${width}px`, () => {
    test.use({ viewport: { width, height: 1000 } });

    test('下载模板并经明确预览更新原定义版本', async ({ page }, info) => {
      const state = await fixture(page);
      await openDefinitions(page);
      const downloadPromise = page.waitForEvent('download');
      await page.getByRole('button', { name: '导出 .md', exact: true }).click();
      const download = await downloadPromise;
      expect(download.suggestedFilename()).toBe('portable-auditor.md');
      const path = info.outputPath('portable-auditor.md'); await download.saveAs(path);
      expect(await readFile(path, 'utf8')).toBe(originalMarkdown);

      const dialog = await openImport(page), confirm = dialog.getByRole('button', { name: '确认导入模板' });
      await expect(confirm).toBeDisabled();
      await dialog.getByLabel('选择本地 .md 文件（可选）').setInputFiles(path);
      await expect(dialog.getByLabel('Markdown 模板内容')).toHaveValue(originalMarkdown);
      await dialog.getByLabel('绑定模型路由').selectOption(state.route.id);
      await dialog.getByLabel('绑定项目范围').selectOption(state.project.id);
      await expect(confirm).toBeDisabled(); expect(state.imports).toHaveLength(0);
      await dialog.getByRole('button', { name: '校验预览' }).click();
      await expect(dialog.getByText(/当前 v1 → v2/)).toBeVisible();
      await expect(confirm).toBeEnabled();
      await expect.poll(() => page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true);
      await page.screenshot({ path: info.outputPath('markdown-preview.png') });
      await confirm.click();
      await expect(dialog).toHaveCount(0);
      expect(state.previews).toEqual([{ markdown: originalMarkdown, projectId: state.project.id }]);
      expect(state.imports).toEqual([{ id: 'portable-auditor', markdown: originalMarkdown, projectId: state.project.id, routeId: state.route.id, expectedVersion: 1 }]);
      await expect(page.getByText('reviewer · v2', { exact: true })).toBeVisible();
      expect(state.errors).toEqual([]);
    });

    test('内容或项目变化废止旧预览且冲突后必须重新核对版本', async ({ page }) => {
      const state = await fixture(page);
      await openDefinitions(page);
      const dialog = await openImport(page), confirm = dialog.getByRole('button', { name: '确认导入模板' });
      await dialog.getByLabel('Markdown 模板内容').fill(originalMarkdown);
      await dialog.getByRole('button', { name: '校验预览' }).click();
      await expect(confirm).toBeEnabled();
      const edited = originalMarkdown.replace('可移植核查员', '改版核查员');
      await dialog.getByLabel('Markdown 模板内容').fill(edited);
      await expect(confirm).toBeDisabled(); await expect(dialog.getByText('预览通过：')).toHaveCount(0);
      await dialog.getByRole('button', { name: '校验预览' }).click();
      await expect(confirm).toBeEnabled();
      await dialog.getByLabel('绑定项目范围').selectOption(state.project.id);
      await expect(confirm).toBeDisabled();
      await dialog.getByRole('button', { name: '校验预览' }).click();
      await expect(dialog.getByText(/当前 v1 → v2/)).toBeVisible();
      state.definitions[0].version = 2;
      await confirm.click();
      await expect(dialog.getByRole('alert')).toContainText('Agent 定义已变化');
      await expect(confirm).toBeDisabled();
      await expect(dialog.getByLabel('Markdown 模板内容')).toHaveValue(edited);
      expect(state.imports).toHaveLength(1); expect(state.imports[0].expectedVersion).toBe(1);
      await dialog.getByRole('button', { name: '校验预览' }).click();
      await expect(dialog.getByText(/当前 v2 → v3/)).toBeVisible();
      await confirm.click(); await expect(dialog).toHaveCount(0);
      expect(state.imports.map(item => item.expectedVersion)).toEqual([1, 2]);
      await expect(page.getByRole('heading', { name: '改版核查员', exact: true })).toBeVisible();
      expect(state.errors).toEqual([]);
    });
  });
}

test('预览及导入期间锁定输入和关闭动作，重复提交仅写入一次', async ({ page }) => {
  const state = await fixture(page);
  await openDefinitions(page);
  const dialog = await openImport(page);
  await dialog.getByLabel('Markdown 模板内容').fill(originalMarkdown);
  state.control.holdPreview = true;
  await dialog.getByRole('button', { name: '校验预览' }).click();
  await expect.poll(() => !!state.control.releasePreview).toBe(true);
  for (const label of ['Markdown 模板内容', '选择本地 .md 文件（可选）', '绑定模型路由', '绑定项目范围']) await expect(dialog.getByLabel(label)).toBeDisabled();
  await expect(dialog.getByRole('button', { name: '取消', exact: true })).toBeDisabled();
  await dialog.getByRole('button', { name: '关闭对话框' }).click();
  await page.keyboard.press('Escape'); await expect(dialog).toBeVisible();
  state.control.releasePreview!();
  const confirm = dialog.getByRole('button', { name: '确认导入模板' }); await expect(confirm).toBeEnabled();
  state.control.holdImport = true;
  await confirm.click();
  await expect.poll(() => state.imports.length).toBe(1);
  await dialog.locator('form').evaluate(form => {
    form.dispatchEvent(new Event('submit', { bubbles: true, cancelable: true }));
    form.dispatchEvent(new Event('submit', { bubbles: true, cancelable: true }));
  });
  await expect(dialog.getByLabel('Markdown 模板内容')).toBeDisabled();
  state.control.releaseImport!();
  await expect(dialog).toHaveCount(0); expect(state.imports).toHaveLength(1); expect(state.errors).toEqual([]);
});

test('重开页面后的预览不被原页面迟到响应覆盖', async ({ page }) => {
  const state = await fixture(page);
  await openDefinitions(page);
  const dialog = await openImport(page);
  await dialog.getByLabel('Markdown 模板内容').fill(originalMarkdown);
  state.control.holdPreview = true;
  await dialog.getByRole('button', { name: '校验预览' }).click();
  await expect.poll(() => !!state.control.releasePreview).toBe(true);
  await openDefinitions(page);
  const reopened = await openImport(page);
  const edited = originalMarkdown.replace('可移植核查员', '改版核查员');
  await reopened.getByLabel('Markdown 模板内容').fill(edited);
  await reopened.getByRole('button', { name: '校验预览' }).click();
  await expect(reopened.getByText(/改版核查员（reviewer）/)).toBeVisible();
  state.control.releasePreview!(); await expect.poll(() => state.control.previewFinished).toBe(2);
  await expect(reopened.getByText(/改版核查员（reviewer）/)).toBeVisible();
  await reopened.getByRole('button', { name: '确认导入模板' }).click();
  await expect(reopened).toHaveCount(0);
  expect(state.imports).toHaveLength(1); expect(state.imports[0].markdown).toBe(edited); expect(state.errors).toEqual([]);
});

test('文件与粘贴内容超过 UTF-8 上限时拒绝预览，文件读取失败可恢复', async ({ page }) => {
  const state = await fixture(page);
  await openDefinitions(page);
  const dialog = await openImport(page), file = dialog.getByLabel('选择本地 .md 文件（可选）');
  await file.setInputFiles({ name: 'large.md', mimeType: 'text/markdown', buffer: Buffer.alloc(65537, 65) });
  await expect(dialog.getByRole('alert')).toContainText('64 KiB'); expect(state.previews).toHaveLength(0);
  await dialog.getByLabel('Markdown 模板内容').fill('中'.repeat(22000));
  await expect(dialog.getByRole('alert')).toContainText('64 KiB');
  await expect(dialog.getByRole('button', { name: '校验预览' })).toBeDisabled();
  await page.evaluate(() => { File.prototype.text = async () => { throw new Error('File read fixture'); }; });
  await file.setInputFiles({ name: 'unreadable.md', mimeType: 'text/markdown', buffer: Buffer.from(originalMarkdown) });
  await expect(dialog.getByRole('alert')).toContainText('无法读取所选文件');
  await dialog.getByLabel('Markdown 模板内容').fill(originalMarkdown);
  await dialog.getByRole('button', { name: '校验预览' }).click();
  await expect(dialog.getByRole('button', { name: '确认导入模板' })).toBeEnabled();
  expect(state.previews).toHaveLength(1); expect(state.imports).toHaveLength(0); expect(state.errors).toEqual([]);
});

test('已导入后的列表读取失败经连接恢复更新，不重复导入', async ({ page }) => {
  const state = await fixture(page);
  await openDefinitions(page);
  const dialog = await openImport(page);
  await dialog.getByLabel('Markdown 模板内容').fill(originalMarkdown);
  await dialog.getByRole('button', { name: '校验预览' }).click();
  await expect(dialog.getByRole('button', { name: '确认导入模板' })).toBeEnabled();
  state.control.failStateOnce = true;
  await dialog.getByRole('button', { name: '确认导入模板' }).click();
  await expect(dialog).toHaveCount(0);
  expect(state.imports).toHaveLength(1);
  await expect(page.getByText('reviewer · v2', { exact: true })).toBeVisible();
  expect(state.imports).toHaveLength(1); expect(state.errors).toEqual([]);
});

test('无编号模板提交成功但回执丢失时沿同一编号重新预览，确认后仅更新原定义', async ({ page }) => {
  const state = await fixture(page);
  await openDefinitions(page);
  const dialog = await openImport(page), confirm = dialog.getByRole('button', { name: '确认导入模板' });
  const markdown = originalMarkdown.replace('id: portable-auditor\n', '').replace('可移植核查员', '无编号核查员');
  await dialog.getByLabel('Markdown 模板内容').fill(markdown);
  await dialog.getByRole('button', { name: '校验预览' }).click();
  await expect(confirm).toBeEnabled();
  state.control.loseImportReceiptOnce = true;
  await confirm.click();
  await expect(dialog.getByRole('alert')).toContainText('导入回执未确认');
  await expect(confirm).toBeDisabled();
  expect(state.imports).toHaveLength(1); expect(state.definitions).toHaveLength(2);
  const stableId = state.imports[0].id;
  expect(stableId).toMatch(/^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/);
  expect(state.imports[0].expectedVersion).toBeUndefined();
  await dialog.getByRole('button', { name: '校验预览' }).click();
  await expect(dialog.getByText(/当前 v1 → v2/)).toBeVisible();
  expect(state.previews.at(-1)?.id).toBe(stableId);
  expect(state.imports).toHaveLength(1);
  await confirm.click(); await expect(dialog).toHaveCount(0);
  expect(state.imports.map(item => item.id)).toEqual([stableId, stableId]);
  expect(state.imports[1].expectedVersion).toBe(1);
  expect(state.definitions).toHaveLength(2);
  expect(state.definitions.find(item => item.id === stableId)?.version).toBe(2);
  expect(state.errors).toEqual([]);
});
