import { readFile } from 'node:fs/promises';
import { expect, test } from '@playwright/test';
import type { Page } from '@playwright/test';
import type { AgentDefinition } from '../src/types';
import { candidateContent, createCandidateProtocol } from './agent-definition-candidate-fixture';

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
  const definitions: AgentDefinition[] = [{ id: 'portable-auditor', name: '可移植核查员', version: 1, role: 'reviewer', instructions: '核对原始证据并保留未知项。', capabilities: ['read', 'search'], scope: ['src/**'], maxCalls: 4, enabled: true, projectId: '', routeId: '' }];
  const previews: { markdown: string; projectId: string; id?: string }[] = [];
  const errors: string[] = [];
  const control = { holdPreview: false, releasePreview: null as (() => void) | null, previewFinished: 0, failStateOnce: false, listedVersion: undefined as number | undefined };
  const parsedName = (markdown: string) => markdown.includes('改版核查员') ? '改版核查员' : markdown.includes('无编号核查员') ? '无编号核查员' : definitions[0].name;
  const candidates = createCandidateProtocol({ definitions: () => definitions, route,
    contentForRequest: body => ({ ...candidateContent(definitions[0]), name: parsedName(body.markdown!), projectId: body.projectId || '', routeId: body.routeId || '' }) });
  const imports = candidates.candidatePosts;
  page.on('pageerror', error => errors.push(error.message));
  await page.route('**/api/**', async intercepted => {
    const request = intercepted.request(), path = new URL(request.url()).pathname;
    const send = (json: unknown) => intercepted.fulfill({ json });
    if (await candidates.handle(intercepted)) return;
    if (path === '/api/state') {
      if (control.failStateOnce) { control.failStateOnce = false; return intercepted.fulfill({ status: 503, json: { message: '临时读取失败' } }); }
      const listed = definitions.map(item => ({ ...item, version: control.listedVersion ?? item.version }));
      return send({ projects: [project], routes: [route], tasks: [], profiles: [], memories: [], agentDefinitions: listed, system: { version: 'markdown-fixture', storageHealthy: true } });
    }
    if (path === '/api/agent-definitions/portable-auditor/markdown') return send({ fileName: 'portable-auditor.md', markdown: originalMarkdown });
    if (path === '/api/agent-definitions/markdown/preview') {
      const body = request.postDataJSON(); previews.push(body);
      const definitionId = body.markdown.includes('id: portable-auditor\n') ? 'portable-auditor' : body.id;
      const found = definitions.find(item => item.id === definitionId);
      const existing = found ? { id: found.id, name: found.name, version: found.version } : null;
      const parsed = { ...definitions[0], id: definitionId, name: parsedName(body.markdown) };
      if (control.holdPreview) {
        control.holdPreview = false;
        await new Promise<void>(resolve => { control.releasePreview = resolve; });
      }
      try { await send({ valid: true, parsed, existing, permissionBoundaryNote: '进行中任务保留原快照版本，实际权限仍受根任务约束。' }); }
      catch { /* A page reload can abort the original preview response. */ }
      control.previewFinished++;
      return;
    }
    if (path === '/api/agent-definitions/markdown/import') throw new Error('Markdown must create an unpublished candidate');
    return send({});
  });
  return { project, route, definitions, previews, imports, errors, control, candidates };
}

async function openDefinitions(page: Page) {
  await page.goto('/');
  await expect(page.getByRole('button', { name: '本地核心已连接', exact: true })).toBeVisible();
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

    test('下载模板并经明确预览保存候选，正式职责保持原版本', async ({ page }, info) => {
      const state = await fixture(page);
      await openDefinitions(page);
      const downloadPromise = page.waitForEvent('download');
      await page.getByRole('button', { name: '导出 .md', exact: true }).click();
      const download = await downloadPromise;
      expect(download.suggestedFilename()).toBe('portable-auditor.md');
      const path = info.outputPath('portable-auditor.md'); await download.saveAs(path);
      expect(await readFile(path, 'utf8')).toBe(originalMarkdown);

      const dialog = await openImport(page), confirm = dialog.getByRole('button', { name: '保存 Markdown 候选' });
      await expect(confirm).toBeDisabled();
      await dialog.getByLabel('选择本地 .md 文件（可选）').setInputFiles(path);
      await expect(dialog.getByLabel('Markdown 模板内容')).toHaveValue(originalMarkdown);
      await dialog.getByLabel('绑定模型路由').selectOption(state.route.id);
      await dialog.getByLabel('绑定项目范围').selectOption(state.project.id);
      await expect(confirm).toBeDisabled(); expect(state.imports).toHaveLength(0);
      await dialog.getByRole('button', { name: '校验预览' }).click();
      await expect(dialog.getByText(/候选基准 v1/)).toBeVisible();
      await expect(confirm).toBeEnabled();
      await expect.poll(() => page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true);
      await page.screenshot({ path: info.outputPath('markdown-preview.png') });
      await confirm.click();
      await expect(dialog).toHaveCount(0);
      expect(state.previews).toEqual([{ markdown: originalMarkdown, projectId: state.project.id }]);
      expect(state.imports).toHaveLength(1);
      expect(state.imports[0]).toMatchObject({ definitionId: 'portable-auditor', source: 'MARKDOWN', markdown: originalMarkdown, projectId: state.project.id, routeId: state.route.id, expectedBaseVersion: 1 });
      await expect(page.getByRole('dialog', { name: '职责候选、试运行与发布' }).getByRole('region', { name: '不可变职责候选' })).toContainText('可移植核查员');
      await expect(page.getByText('reviewer · v1', { exact: true })).toBeVisible();
      expect(state.definitions[0].version).toBe(1); expect(state.candidates.trialPosts).toHaveLength(0); expect(state.candidates.publicationPosts).toHaveLength(0);
      expect(state.errors).toEqual([]);
    });

    test('内容、项目或路由变化废止旧预览且冲突后必须重新核对版本', async ({ page }) => {
      const state = await fixture(page);
      await openDefinitions(page);
      const dialog = await openImport(page), confirm = dialog.getByRole('button', { name: '保存 Markdown 候选' });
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
      await expect(dialog.getByText(/候选基准 v1/)).toBeVisible();
      await dialog.getByLabel('绑定模型路由').selectOption(state.route.id);
      await expect(confirm).toBeDisabled();
      await dialog.getByRole('button', { name: '校验预览' }).click();
      await expect(confirm).toBeEnabled();
      state.control.listedVersion = 1;
      state.definitions[0].version = 2;
      await confirm.click();
      await expect(dialog.getByRole('alert')).toContainText('Agent 定义已变化');
      await expect(confirm).toBeDisabled();
      await expect(dialog.getByLabel('Markdown 模板内容')).toHaveValue(edited);
      expect(state.imports).toHaveLength(1); expect(state.imports[0].expectedBaseVersion).toBe(1);
      await dialog.getByRole('button', { name: '校验预览' }).click();
      await expect(dialog.getByText(/候选基准 v2/)).toBeVisible();
      await expect(dialog.getByRole('alert')).toHaveCount(0);
      state.control.listedVersion = undefined;
      await expect(page.getByText('reviewer · v2', { exact: true })).toBeVisible({ timeout: 10000 });
      await expect(confirm).toBeEnabled();
      await confirm.click(); await expect(dialog).toHaveCount(0);
      expect(state.imports.map(item => item.expectedBaseVersion)).toEqual([1, 2]);
      await expect(page.getByRole('dialog', { name: '职责候选、试运行与发布' }).getByRole('heading', { name: '改版核查员', exact: true })).toBeVisible();
      expect(state.definitions[0]).toMatchObject({ version: 2, name: '可移植核查员' });
      expect(state.errors).toEqual([]);
    });
  });
}

test('职责列表出现比预览更新的版本时必须重新校验', async ({ page }) => {
  const state = await fixture(page);
  await openDefinitions(page);
  const dialog = await openImport(page);
  await dialog.getByLabel('Markdown 模板内容').fill(originalMarkdown);
  await dialog.getByRole('button', { name: '校验预览' }).click();
  await expect(dialog.getByText(/候选基准 v1/)).toBeVisible();
  state.definitions[0].version = 2;
  await expect(page.getByText('reviewer · v2', { exact: true })).toBeVisible({ timeout: 10000 });
  await expect(dialog.getByRole('button', { name: '保存 Markdown 候选' })).toBeDisabled();
  await expect(dialog.getByRole('region', { name: '模板预览' })).toHaveCount(0);
  expect(state.imports).toHaveLength(0);
});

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
  const confirm = dialog.getByRole('button', { name: '保存 Markdown 候选' }); await expect(confirm).toBeEnabled();
  state.candidates.control.holdCreate = true;
  await confirm.click();
  await expect.poll(() => state.imports.length).toBe(1);
  await dialog.locator('form').evaluate(form => {
    form.dispatchEvent(new Event('submit', { bubbles: true, cancelable: true }));
    form.dispatchEvent(new Event('submit', { bubbles: true, cancelable: true }));
  });
  await expect(dialog.getByLabel('Markdown 模板内容')).toBeDisabled();
  state.candidates.control.releaseCreate!();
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
  await reopened.getByRole('button', { name: '保存 Markdown 候选' }).click();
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
  await expect(dialog.getByRole('button', { name: '保存 Markdown 候选' })).toBeEnabled();
  expect(state.previews).toHaveLength(1); expect(state.imports).toHaveLength(0); expect(state.errors).toEqual([]);
});

test('候选保存后的读取失败可恢复，不重复创建或修改正式职责', async ({ page }) => {
  const state = await fixture(page);
  await openDefinitions(page);
  const dialog = await openImport(page);
  await dialog.getByLabel('Markdown 模板内容').fill(originalMarkdown);
  await dialog.getByRole('button', { name: '校验预览' }).click();
  await expect(dialog.getByRole('button', { name: '保存 Markdown 候选' })).toBeEnabled();
  state.candidates.control.failCandidateReadOnce = true;
  await dialog.getByRole('button', { name: '保存 Markdown 候选' }).click();
  await expect(dialog).toHaveCount(0);
  expect(state.imports).toHaveLength(1);
  const candidateDialog = page.getByRole('dialog', { name: '职责候选、试运行与发布' });
  await expect(candidateDialog.getByRole('alert')).toContainText('临时读取失败');
  await candidateDialog.getByRole('button', { name: '重新读取原记录' }).click();
  await expect(candidateDialog.getByRole('region', { name: '不可变职责候选' })).toBeVisible();
  await expect(page.getByText('reviewer · v1', { exact: true })).toBeVisible();
  expect(state.imports).toHaveLength(1); expect(state.candidates.candidateReads).toEqual([state.imports[0].requestId, state.imports[0].requestId]); expect(state.errors).toEqual([]);
});

test('无编号模板候选回执丢失时按同一编号找回，不重新导入或生成第二个职责', async ({ page }) => {
  const state = await fixture(page);
  await openDefinitions(page);
  const dialog = await openImport(page), confirm = dialog.getByRole('button', { name: '保存 Markdown 候选' });
  const markdown = originalMarkdown.replace('id: portable-auditor\n', '').replace('可移植核查员', '无编号核查员');
  await dialog.getByLabel('Markdown 模板内容').fill(markdown);
  await dialog.getByRole('button', { name: '校验预览' }).click();
  await expect(confirm).toBeEnabled();
  state.candidates.control.loseCreateOnce = true;
  await confirm.click();
  await expect(dialog.getByRole('alert')).toBeVisible();
  await expect(confirm).toBeDisabled();
  expect(state.imports).toHaveLength(1); expect(state.definitions).toHaveLength(1);
  const stableId = state.imports[0].definitionId;
  expect(stableId).toMatch(/^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/);
  expect(state.imports[0].expectedBaseVersion).toBe(0);
  await expect(dialog.getByRole('button', { name: '校验预览' })).toBeDisabled();
  await dialog.getByRole('button', { name: '读取原候选' }).click();
  await expect(dialog).toHaveCount(0);
  const candidateDialog = page.getByRole('dialog', { name: '职责候选、试运行与发布' });
  await expect(candidateDialog.getByRole('region', { name: '不可变职责候选' })).toContainText(stableId);
  expect(state.candidates.candidateReads).toContain(state.imports[0].requestId);
  expect(state.imports).toHaveLength(1); expect(state.definitions).toHaveLength(1);
  expect(state.errors).toEqual([]);
});
