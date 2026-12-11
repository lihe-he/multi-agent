import { randomUUID } from 'node:crypto';
import { expect, test } from '@playwright/test';
import type { Locator, Page, Request } from '@playwright/test';
import type { AgentDefinition } from '../src/types';
import { candidateContent, createCandidateProtocol } from './agent-definition-candidate-fixture';

type ConnectionEvent = { event: string; atMs: number; path: string; requestId: number; status?: number; error?: string; timing?: ReturnType<Request['timing']> };
const connectionDiagnostics = new WeakMap<Page, ConnectionEvent[]>();

function observeConnectionRequests(page: Page) {
  const events: ConnectionEvent[] = [], requests = new WeakMap<Request, number>();
  const startedAt = performance.now(); let nextRequest = 0;
  connectionDiagnostics.set(page, events);
  function record(event: string, request: Request, details: Partial<ConnectionEvent> = {}) {
    const path = new URL(request.url()).pathname;
    if (!path.endsWith('/workbench-config.json') && !path.endsWith('/api/state')) return;
    let requestId = requests.get(request);
    if (requestId === undefined) { requestId = ++nextRequest; requests.set(request, requestId); }
    events.push({ event, atMs: Math.round(performance.now() - startedAt), path, requestId, ...details });
  }
  page.on('request', request => record('request', request));
  page.on('response', response => record('response', response.request(), { status: response.status() }));
  page.on('requestfinished', request => record('request-finished', request, { timing: request.timing() }));
  page.on('requestfailed', request => record('request-failed', request, { error: request.failure()?.errorText, timing: request.timing() }));
}

test.afterEach(async ({ page }, testInfo) => {
  if (testInfo.status === testInfo.expectedStatus) return;
  const banner = await page.locator('.connection-banner').allTextContents().catch(() => []);
  await testInfo.attach('candidate-connection-failure', { body: JSON.stringify({ fixture: 'agent-definition-candidates.spec.ts owns runtime config and /api state',
    connectionBanner: banner, events: connectionDiagnostics.get(page) || [] }, null, 2), contentType: 'application/json' });
});

async function fixture(page: Page, capabilities = ['read', 'search', 'write'], withSamples = true, protocolVersion: 1 | 2 | 3 = 1, collaborationEnabled = true) {
  observeConnectionRequests(page);
  const project = { id: 'candidate-project', name: '候选试运行项目', path: 'fixture-only' };
  const route = { id: 'candidate-route', name: '已确认 API 路由', engine: 'API', model: 'candidate-model', version: 1, enabled: true };
  const definitions: AgentDefinition[] = [{ id: 'candidate-auditor', version: 3, name: '候选核查员', role: 'reviewer', instructions: '核对真实文件和原始证据。<script>literal data</script>', capabilities, scope: [protocolVersion === 2 ? '**' : 'src/**'], maxCalls: 5, enabled: true, projectId: project.id, routeId: route.id }];
  const samples = withSamples ? [{ id: 'sample-task', title: '已准备的试运行样例', state: 'PLANNED', projectId: project.id, version: 'a'.repeat(64), routeName: route.name, budget: { maxCalls: 24, usedCalls: 5, reserveCalls: 4 } }] : [];
  const protocol = createCandidateProtocol({ definitions: () => definitions, route, samples, protocolVersion, collaborationEnabled });
  const errors: string[] = [], legacyPosts: unknown[] = [];
  const ui = { includeStateDraft: false, holdDisable: false, releaseDisable: null as (() => void) | null };
  page.on('pageerror', failure => errors.push(failure.message));
  await page.route('**/workbench-config.json', intercepted => intercepted.fulfill({ json: { apiBaseUrl: '' } }));
  await page.route('**/api/**', async intercepted => {
    if (await protocol.handle(intercepted)) return;
    const request = intercepted.request(), path = new URL(request.url()).pathname;
    if (path === '/api/state') return intercepted.fulfill({ json: { projects: [project], routes: [route], tasks: ui.includeStateDraft ? [{ id: 'unconfirmed-draft', projectId: project.id, title: '未经服务端确认的草稿', state: 'DRAFT' }] : [], profiles: [], memories: [], agentDefinitions: definitions, system: { version: 'candidate-browser-protocol', storageHealthy: true } } });
    if (path === '/api/agent-definitions' && request.method() === 'POST') {
      const body = request.postDataJSON(); legacyPosts.push(body);
      if (ui.holdDisable) { ui.holdDisable = false; await new Promise<void>(resolve => { ui.releaseDisable = resolve; }); }
      if (body.enabled !== false || body.instructions !== definitions[0].instructions) return intercepted.fulfill({ status: 409, json: { message: '职责修改必须建立候选' } });
      Object.assign(definitions[0], { ...body, version: definitions[0].version + 1 });
      return intercepted.fulfill({ json: definitions[0] });
    }
    return intercepted.fulfill({ json: {} });
  });
  function seedCandidate() {
    const candidate = protocol.buildCandidate({ requestId: randomUUID(), definitionId: definitions[0].id, expectedBaseVersion: definitions[0].version, source: 'EDIT', definition: candidateContent(definitions[0]) });
    protocol.candidates.set(candidate.id, candidate); return candidate;
  }
  return { project, route, definitions, protocol, errors, legacyPosts, ui, seedCandidate };
}

async function openDefinitions(page: Page) {
  await page.goto('/');
  await expect(page.getByRole('button', { name: '本地核心已连接', exact: true })).toBeVisible();
  await page.getByRole('button', { name: '资源与设置', exact: true }).click();
  await page.getByRole('button', { name: '动态副 Agent', exact: true }).click();
  await expect(page.getByRole('heading', { name: '动态副 Agent 定义', exact: true })).toBeVisible();
}

async function openCandidate(page: Page, id: string) {
  await openDefinitions(page);
  await page.locator('.definition-candidate-row').filter({ hasText: id }).getByRole('button', { name: '查看候选与试运行' }).click();
  const dialog = page.getByRole('dialog', { name: '职责候选、试运行与发布' });
  await expect(dialog.getByRole('region', { name: '不可变职责候选' })).toBeVisible(); return dialog;
}

async function previewTrial(dialog: Locator, allCapabilities = true) {
  await dialog.getByLabel('试运行样例', { exact: true }).selectOption('sample-task');
  if (allCapabilities) {
    for (const label of ['检索', '修改（仅独立副本内）', '继续委派（单层直接副任务）']) {
      const checkbox = dialog.getByRole('checkbox', { name: label, exact: true });
      if (await checkbox.count()) await checkbox.check();
    }
  }
  await dialog.getByLabel('试运行文件范围', { exact: true }).fill('src/**');
  await dialog.getByLabel('本次最多调用', { exact: true }).fill('3');
  await dialog.getByRole('button', { name: '核对试运行输入与权限' }).click();
  await expect(dialog.getByRole('region', { name: '实际试运行预览' })).toBeVisible();
}

async function startTrial(dialog: Locator) {
  await previewTrial(dialog);
  await dialog.getByRole('checkbox', { name: /^确认向上述路由发送样例/ }).check();
  await dialog.getByRole('button', { name: '确认并开始真实试运行' }).click();
}

async function approvePublish(dialog: Locator) {
  await dialog.getByRole('checkbox', { name: /^已核对原结果、变化文件和能力覆盖/ }).check();
  await dialog.getByRole('button', { name: '明确批准并发布职责' }).click();
}

for (const width of [1440, 430]) {
  test(`候选明确预览、真实试运行和批准发布分别确认 ${width}px`, async ({ page }, info) => {
    await page.setViewportSize({ width, height: 1100 });
    const state = await fixture(page), candidate = state.seedCandidate(), dialog = await openCandidate(page, candidate.id);
    await expect(dialog.getByRole('region', { name: '不可变职责候选' })).toContainText('<script>literal data</script>');
    await previewTrial(dialog);
    const preview = dialog.getByRole('region', { name: '实际试运行预览' }), start = dialog.getByRole('button', { name: '确认并开始真实试运行' });
    await expect(preview).toContainText(`${state.route.name} v1`); await expect(preview).toContainText('24'); await expect(preview).toContainText('5');
    await expect(preview).toContainText('a'.repeat(64)); await expect(preview).toContainText('读取、检索、修改'); await expect(start).toBeDisabled();
    const sampleInputs = preview.getByRole('region', { name: '样例目标与原完成约定' });
    await expect(sampleInputs).toContainText('在独立副本核查原样例目标 <script>literal goal</script>');
    await expect(sampleInputs).toContainText('原样例文件与证据保持原值。'); await expect(sampleInputs).toContainText('node verify.mjs'); await expect(sampleInputs).toContainText('读取、检索、修改、验证命令');
    await sampleInputs.getByText('查看完整输入与规则来源', { exact: true }).click();
    await expect(sampleInputs).toContainText('AGENTS.md'); await expect(sampleInputs).toContainText('保留项目注释 <script>literal rule</script>'); await expect(sampleInputs.locator('script')).toHaveCount(0);
    expect(state.protocol.trialPosts).toHaveLength(0); expect(state.protocol.publicationPosts).toHaveLength(0);
    await dialog.getByRole('checkbox', { name: /^确认向上述路由发送样例/ }).check();
    await dialog.getByLabel('本次最多调用', { exact: true }).fill('2'); await expect(preview).toHaveCount(0);
    await dialog.getByRole('button', { name: '核对试运行输入与权限' }).click();
    await expect(dialog.getByRole('checkbox', { name: /^确认向上述路由发送样例/ })).not.toBeChecked();
    await dialog.getByRole('checkbox', { name: /^确认向上述路由发送样例/ }).check();
    await start.click();
    const result = dialog.getByRole('region', { name: '原试运行结果' });
    await expect(result).toContainText('原始试运行证据 <script>literal data</script>'); await expect(result.locator('script')).toHaveCount(0);
    await expect(result).toContainText('src/output.txt'); await expect(result).toContainText('fixture-worker'); await expect(result).toContainText('fixture-lease');
    await result.getByText('原模型请求与用量（1 条）', { exact: true }).click(); await expect(result).toContainText('inputTokens');
    const publish = dialog.getByRole('button', { name: '明确批准并发布职责' }); await expect(publish).toBeDisabled();
    expect(state.definitions[0].version).toBe(3); expect(state.protocol.publicationPosts).toHaveLength(0);
    await expect.poll(() => page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true);
    await page.screenshot({ path: info.outputPath(`candidate-trial-${width}.png`) });
    await approvePublish(dialog); await expect(dialog.getByRole('region', { name: '原发布记录' })).toContainText('已发布职责 v4');
    expect(state.protocol.trialPosts).toHaveLength(1); expect(state.protocol.trialPosts[0]).toMatchObject({ candidateId: candidate.id, confirmed: true, maxCalls: 2, permissions: ['read', 'search', 'write'], scope: ['src/**'] });
    expect(state.protocol.publicationPosts).toHaveLength(1); expect(state.definitions[0].version).toBe(4); expect(state.legacyPosts).toHaveLength(0); expect(state.errors).toEqual([]);
  });
}

for (const width of [1440, 430]) {
  test(`新版职责试运行须确认验证命令与完整范围 ${width}px`, async ({ browser, page }) => {
    if (width === 1440) {
      page.on('close', () => console.info(`[browser-lifecycle] page closed at ${new Date().toISOString()}`));
      browser.on('disconnected', () => console.info(`[browser-lifecycle] browser disconnected at ${new Date().toISOString()}`));
    }
    await page.setViewportSize({ width, height: 1100 });
    const state = await fixture(page, ['read', 'verify', 'write'], true, 2);
    const candidate = state.seedCandidate();
    const dialog = await openCandidate(page, candidate.id);
    const verify = dialog.getByRole('checkbox', { name: '验证命令（需完整读取与写入范围）', exact: true });
    await expect(verify).toBeVisible();
    await dialog.getByLabel('试运行样例', { exact: true }).selectOption('sample-task');
    await verify.check();
    await dialog.getByRole('button', { name: '核对试运行输入与权限' }).click();
    await expect(dialog.getByRole('alert')).toContainText('验证命令需要修改能力');
    expect(state.protocol.trialPosts).toHaveLength(0);
    await dialog.getByRole('checkbox', { name: '修改（仅独立副本内）', exact: true }).check();
    await dialog.getByLabel('试运行文件范围', { exact: true }).fill('src/**');
    await dialog.getByRole('button', { name: '核对试运行输入与权限' }).click();
    await expect(dialog.getByRole('alert')).toContainText('完整文件范围');
    expect(state.protocol.trialPosts).toHaveLength(0);
    await dialog.getByLabel('试运行文件范围', { exact: true }).fill('**');
    await dialog.getByRole('button', { name: '核对试运行输入与权限' }).click();
    const preview = dialog.getByRole('region', { name: '实际试运行预览' });
    await expect(preview).toContainText('读取、验证命令、修改');
    await expect(preview).toContainText('node verify.mjs');
    state.protocol.control.coveredCapabilities = ['read', 'write'];
    await dialog.getByRole('checkbox', { name: /^确认向上述路由发送样例/ }).check();
    await dialog.getByRole('button', { name: '确认并开始真实试运行' }).click();
    await expect(dialog.getByRole('region', { name: '原试运行结果' })).toContainText('已覆盖读取、修改');
    await expect(dialog.getByRole('button', { name: '明确批准并发布职责' })).toHaveCount(0);
    await expect(dialog.getByRole('region', { name: '原试运行结果' })).toContainText('未覆盖验证命令');
    expect(state.protocol.trialPosts).toHaveLength(1);
    expect(state.protocol.trialPosts[0]).toMatchObject({ permissions: ['read', 'verify', 'write'], scope: ['**'] });
    await expect.poll(() => page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true);
    expect(state.errors).toEqual([]);
  });
}

for (const width of [1440, 430]) {
  test(`v3 子任务证据缺省 taskId 时展示根授权和等待回执并允许发布 ${width}px`, async ({ page }, info) => {
    await page.setViewportSize({ width, height: 1100 });
    const state = await fixture(page, ['read', 'search', 'delegate'], true, 3);
    const candidate = state.seedCandidate(), dialog = await openCandidate(page, candidate.id);
    await expect(dialog.getByRole('region', { name: '不可变职责候选' })).toContainText('继续委派');
    await previewTrial(dialog);
    const preview = dialog.getByRole('region', { name: '实际试运行预览' });
    await expect(preview).toContainText('继续委派');
    await expect(preview).toContainText('读取、检索、修改、验证命令、继续委派');
    await dialog.getByRole('checkbox', { name: /^确认向上述路由发送样例/ }).check();
    await dialog.getByRole('button', { name: '确认并开始真实试运行' }).click();
    await expect.poll(() => state.protocol.trials.size).toBe(1);
    expect([...state.protocol.trials.values()][0].subtasks?.[0].evidence?.taskId).toBeUndefined();
    const result = dialog.getByRole('region', { name: '原试运行结果' });
    await expect(result).toContainText('样例累计委派');
    await expect(result).toContainText('单层委派直接副任务（1 项）');
    await expect(result).toContainText('只读调查副任务');
    await expect(result).toContainText('等待回执：1 条');
    await expect(result).toContainText('模型请求：1 条');
    await expect.poll(() => page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true);
    await page.screenshot({ path: info.outputPath(`candidate-delegate-${width}.png`) });
    await expect(dialog.getByRole('button', { name: '明确批准并发布职责' })).toBeVisible();
    await approvePublish(dialog);
    await expect(dialog.getByRole('region', { name: '原发布记录' })).toContainText('已发布职责 v4');
    expect(state.protocol.trialPosts).toHaveLength(1);
    expect(state.protocol.trialPosts[0]).toMatchObject({ permissions: ['read', 'search', 'delegate'], scope: ['src/**'] });
    expect(state.protocol.publicationPosts).toHaveLength(1);
    expect(state.errors).toEqual([]);
  });
}

test('v3 写入委派展示试运行副本内采纳与变化文件', async ({ page }) => {
  const state = await fixture(page, ['read', 'write', 'delegate'], true, 3);
  const candidate = state.seedCandidate(), dialog = await openCandidate(page, candidate.id);
  await startTrial(dialog);
  const result = dialog.getByRole('region', { name: '原试运行结果' });
  await expect(result).toContainText('独立实现副任务');
  await expect(result).toContainText('已采纳至试运行副本');
  await expect(result).toContainText('src/output.txt');
  await expect(result).toContainText('副任务原始写入证据');
  await expect(dialog.getByRole('button', { name: '明确批准并发布职责' })).toBeVisible();
  expect(state.protocol.publicationPosts).toHaveLength(0);
  expect(state.errors).toEqual([]);
});

test('v3 已收尾失败副任务保留历史，成功等待的另一副任务仍可证明委派', async ({ page }) => {
  const state = await fixture(page, ['read', 'search', 'delegate'], true, 3);
  state.protocol.control.includeFailedSibling = true;
  const candidate = state.seedCandidate(); let dialog = await openCandidate(page, candidate.id);
  await startTrial(dialog);
  const trial = [...state.protocol.trials.values()][0];
  expect(trial.subtasks?.[1].evidence).toBeUndefined();
  expect(trial.subtasks?.[1].requests?.[0].state).toBe('FAILED');
  await expect(dialog.getByRole('region', { name: '原试运行结果' })).toContainText('单层委派直接副任务（2 项）');
  await expect(dialog.getByRole('region', { name: '原试运行结果' })).toContainText('已收尾失败副任务');
  await expect(dialog.getByRole('button', { name: '明确批准并发布职责' })).toBeVisible();
  dialog = await openCandidate(page, candidate.id);
  await expect(dialog.getByRole('region', { name: '原试运行结果' })).toContainText('已收尾失败副任务');
  await expect(dialog.getByRole('button', { name: '明确批准并发布职责' })).toBeVisible();
  expect(state.protocol.publicationPosts).toHaveLength(0);
  expect(state.errors).toEqual([]);
});

test('v3 的 MCP 声明保持未支持，成功委派回执也不提供发布入口', async ({ page }) => {
  const state = await fixture(page, ['read', 'delegate', 'mcp'], true, 3);
  const candidate = state.seedCandidate(), dialog = await openCandidate(page, candidate.id);
  await startTrial(dialog);
  await expect(dialog.getByRole('region', { name: '不可变职责候选' })).toContainText('尚未覆盖：已确认的 MCP');
  await expect(dialog.getByRole('region', { name: '原试运行结果' })).toContainText('单层委派直接副任务（1 项）');
  await expect(dialog.getByRole('button', { name: '明确批准并发布职责' })).toHaveCount(0);
  expect(state.protocol.publicationPosts).toHaveLength(0);
});

test('v3 未启用协作样例申请委派时服务端返回 403 且不显示预览', async ({ page }) => {
  const state = await fixture(page, ['read', 'search', 'delegate'], true, 3, false);
  const candidate = state.seedCandidate(), dialog = await openCandidate(page, candidate.id);
  await dialog.getByLabel('试运行样例', { exact: true }).selectOption('sample-task');
  await dialog.getByRole('checkbox', { name: '检索', exact: true }).check();
  await dialog.getByRole('checkbox', { name: '继续委派（单层直接副任务）', exact: true }).check();
  await dialog.getByLabel('试运行文件范围', { exact: true }).fill('src/**');
  await dialog.getByLabel('本次最多调用', { exact: true }).fill('3');
  await dialog.getByRole('button', { name: '核对试运行输入与权限' }).click();
  await expect(dialog.getByRole('alert')).toContainText('样例未启用协作团队');
  await expect(dialog.getByRole('region', { name: '实际试运行预览' })).toHaveCount(0);
  expect(state.protocol.previewPosts).toHaveLength(0);
  expect(state.protocol.trialPosts).toHaveLength(0);
  expect(state.errors).toEqual([]);
});

test('无服务端样例时禁止试运行，不把状态列表中的草稿当作样例', async ({ page }) => {
  const state = await fixture(page, ['read'], false); state.ui.includeStateDraft = true;
  const candidate = state.seedCandidate(), dialog = await openCandidate(page, candidate.id);
  await expect(dialog.getByText(/^没有可用样例/)).toBeVisible();
  await expect(dialog.getByLabel('试运行样例', { exact: true }).locator('option')).toHaveCount(1);
  await expect(dialog.getByRole('button', { name: '核对试运行输入与权限' })).toBeDisabled(); expect(state.protocol.previewPosts).toHaveLength(0);
});

for (const invalid of ['inputs', 'version', 'contract', 'context', 'permissions'] as const) {
  test(`拒绝无效${invalid}样例预览，不提供确认入口，恢复后必须重新核对`, async ({ page }) => {
    const state = await fixture(page), candidate = state.seedCandidate(), dialog = await openCandidate(page, candidate.id);
    state.protocol.control.invalidPreview = invalid;
    await dialog.getByLabel('试运行样例', { exact: true }).selectOption('sample-task'); await dialog.getByRole('button', { name: '核对试运行输入与权限' }).click();
    await expect(dialog.getByRole('alert')).toBeVisible(); await expect(dialog.getByRole('region', { name: '实际试运行预览' })).toHaveCount(0);
    await expect(dialog.getByRole('checkbox', { name: /^确认向上述路由发送样例/ })).toHaveCount(0); expect(state.protocol.trialPosts).toHaveLength(0);
    state.protocol.control.invalidPreview = ''; await previewTrial(dialog);
    await expect(dialog.getByRole('region', { name: '样例目标与原完成约定' })).toContainText('node verify.mjs');
    await expect(dialog.getByRole('checkbox', { name: /^确认向上述路由发送样例/ })).not.toBeChecked(); expect(state.protocol.trialPosts).toHaveLength(0); expect(state.errors).toEqual([]);
  });
}

for (const invalid of ['permissions', 'root-authorization'] as const) {
  test(`v3 预览拒绝与原完成约定不一致的${invalid}授权`, async ({ page }) => {
    const state = await fixture(page, ['read', 'search', 'delegate'], true, 3);
    const candidate = state.seedCandidate(), dialog = await openCandidate(page, candidate.id);
    state.protocol.control.invalidPreview = invalid;
    await dialog.getByLabel('试运行样例', { exact: true }).selectOption('sample-task');
    await dialog.getByRole('button', { name: '核对试运行输入与权限' }).click();
    await expect(dialog.getByRole('alert')).toContainText('根授权能力与样例原完成约定不一致');
    await expect(dialog.getByRole('region', { name: '实际试运行预览' })).toHaveCount(0);
    await expect(dialog.getByRole('checkbox', { name: /^确认向上述路由发送样例/ })).toHaveCount(0);
    state.protocol.control.invalidPreview = '';
    await previewTrial(dialog);
    await expect(dialog.getByRole('checkbox', { name: /^确认向上述路由发送样例/ })).not.toBeChecked();
    expect(state.protocol.trialPosts).toHaveLength(0);
    expect(state.errors).toEqual([]);
  });
}

test('连接初始化期间提前打开候选列表，连接就绪后重新读取并舍弃旧响应', async ({ page }) => {
  const state = await fixture(page), candidate = state.seedCandidate();
  let releaseConfiguration: (() => void) | null = null, releaseOldPage: (() => void) | null = null, firstPage = true;
  await page.route('**/workbench-config.json', async intercepted => {
    await new Promise<void>(resolve => { releaseConfiguration = resolve; });
    await intercepted.fulfill({ json: { apiBaseUrl: '' } });
  });
  await page.route(/\/api\/agent-definition-candidates\?/, async intercepted => {
    if (firstPage) { firstPage = false; await new Promise<void>(resolve => { releaseOldPage = resolve; }); }
    try { await state.protocol.handle(intercepted); } catch { /* The prior connection response can be aborted. */ }
  });
  await page.goto('/'); await page.getByRole('button', { name: '资源与设置', exact: true }).click(); await page.getByRole('button', { name: '动态副 Agent', exact: true }).click();
  await expect.poll(() => !!releaseConfiguration && !!releaseOldPage).toBe(true); releaseConfiguration!();
  await expect(page.getByRole('button', { name: '本地核心已连接', exact: true })).toBeVisible();
  const row = page.locator('.definition-candidate-row').filter({ hasText: candidate.id }); await expect(row.getByRole('button', { name: '查看候选与试运行' })).toBeVisible();
  releaseOldPage!(); await expect(row).toBeVisible(); await expect(page.getByRole('button', { name: '刷新候选', exact: true })).toBeEnabled(); expect(state.errors).toEqual([]);
});

test('候选创建丢回执后关闭并重载，按原编号找回而不重新创建', async ({ page }) => {
  const state = await fixture(page); await openDefinitions(page);
  await page.getByRole('button', { name: '编辑定义与模型', exact: true }).click(); const editing = page.getByRole('dialog', { name: '编辑副 Agent 定义' });
  await editing.getByLabel('Agent 名称', { exact: true }).fill('待核对候选'); state.protocol.control.loseCreateOnce = true;
  await editing.getByRole('button', { name: '保存职责候选' }).click(); await expect(editing.getByRole('button', { name: '读取原候选' })).toBeVisible();
  const original = state.protocol.candidatePosts[0].requestId;
  await editing.getByRole('button', { name: '取消', exact: true }).click(); await openDefinitions(page);
  const pending = page.locator('.definition-candidate-row').filter({ hasText: '待核对创建回执' }); await expect(pending).toContainText(original);
  await pending.getByRole('button', { name: '读取原候选' }).click();
  await expect(page.getByRole('dialog').getByRole('region', { name: '不可变职责候选' })).toContainText('待核对候选');
  expect(state.protocol.candidatePosts).toHaveLength(1); expect(state.protocol.candidateReads).toContain(original); expect(state.definitions[0].version).toBe(3);
});

for (const reload of [false, true]) {
  test(`试运行启动丢回执${reload ? '重载后恢复历史' : '按原请求查找'}且不重新发送`, async ({ page }) => {
    const state = await fixture(page), candidate = state.seedCandidate(); let dialog = await openCandidate(page, candidate.id);
    state.protocol.control.loseStartOnce = true; await startTrial(dialog);
    await expect(dialog.getByRole('alert')).toContainText('启动回执未确认');
    const requestId = state.protocol.trialPosts[0].requestId;
    if (reload) dialog = await openCandidate(page, candidate.id);
    else { await dialog.getByRole('button', { name: '查找原试运行' }).click(); expect(state.protocol.trialQueries.at(-1)).toContain(`requestId=${requestId}`); }
    await expect(dialog.getByRole('region', { name: '原试运行结果' })).toContainText(requestId);
    expect(state.protocol.trialPosts).toHaveLength(1); expect(state.protocol.publicationPosts).toHaveLength(0); expect(state.errors).toEqual([]);
  });
}

test('发布丢回执后只读原发布记录，后续正式版本不改写原回执', async ({ page }) => {
  const state = await fixture(page), candidate = state.seedCandidate(); let dialog = await openCandidate(page, candidate.id);
  await startTrial(dialog); await expect(dialog.getByRole('button', { name: '明确批准并发布职责' })).toBeVisible();
  state.protocol.control.losePublicationOnce = true; await approvePublish(dialog);
  await expect(dialog.getByRole('alert').filter({ hasText: '发布回执未确认' })).toContainText('发布回执未确认'); await expect(dialog.getByRole('button', { name: '明确批准并发布职责' })).toHaveCount(0);
  state.definitions[0].version = 5; state.definitions[0].name = '发布之后的另一版本';
  dialog = await openCandidate(page, candidate.id); await expect(dialog.getByRole('region', { name: '原发布记录' })).toContainText('已发布职责 v4');
  await expect(dialog.getByRole('region', { name: '原发布记录' })).not.toContainText('v5');
  expect(state.protocol.publicationPosts).toHaveLength(1); expect(state.definitions[0].version).toBe(5); expect(state.errors).toEqual([]);
});

test('预览冲突废止确认，重新核对后才允许再次启动', async ({ page }) => {
  const state = await fixture(page), candidate = state.seedCandidate(), dialog = await openCandidate(page, candidate.id);
  state.protocol.control.conflictStartOnce = true; await startTrial(dialog);
  await expect(dialog.getByRole('alert')).toContainText('启动请求未获准'); await expect(dialog.getByRole('region', { name: '实际试运行预览' })).toHaveCount(0);
  state.protocol.control.previewRevision++; await previewTrial(dialog);
  await expect(dialog.getByRole('checkbox', { name: /^确认向上述路由发送样例/ })).not.toBeChecked();
  await dialog.getByRole('checkbox', { name: /^确认向上述路由发送样例/ }).check(); await dialog.getByRole('button', { name: '确认并开始真实试运行' }).click();
  await expect(dialog.getByRole('region', { name: '原试运行结果' })).toBeVisible(); expect(state.protocol.trialPosts).toHaveLength(2);
  expect(state.protocol.trialPosts[0].requestId).not.toBe(state.protocol.trialPosts[1].requestId);
});

test('父版本和路由变化废止旧确认并阻止发布', async ({ page }) => {
  const state = await fixture(page), candidate = state.seedCandidate(), dialog = await openCandidate(page, candidate.id);
  await previewTrial(dialog); await dialog.getByRole('checkbox', { name: /^确认向上述路由发送样例/ }).check();
  state.route.version = 2; await expect(dialog.getByRole('region', { name: '实际试运行预览' })).toHaveCount(0);
  await startTrial(dialog); const approval = dialog.getByRole('checkbox', { name: /^已核对原结果、变化文件和能力覆盖/ }); await approval.check();
  state.route.version = 3; await expect(approval).toHaveCount(0); expect(state.protocol.publicationPosts).toHaveLength(0);
  state.definitions[0].version = 4; await expect(dialog.getByRole('alert')).toContainText('正式职责基准已变化');
  await expect(dialog.getByRole('button', { name: '核对试运行输入与权限' })).toBeDisabled(); expect(state.protocol.publicationPosts).toHaveLength(0);
});

test('发布冲突清空批准，读取原记录并重新确认前不会重发', async ({ page }) => {
  const state = await fixture(page), candidate = state.seedCandidate(), dialog = await openCandidate(page, candidate.id);
  await startTrial(dialog); await expect(dialog.getByRole('button', { name: '明确批准并发布职责' })).toBeVisible(); state.protocol.control.conflictPublicationOnce = true; await approvePublish(dialog);
  await expect(dialog.getByRole('alert')).toContainText('职责基准已变化'); await expect(dialog.getByRole('button', { name: '明确批准并发布职责' })).toHaveCount(0);
  expect(state.protocol.publicationPosts).toHaveLength(1); expect(state.definitions[0].version).toBe(3);
  await dialog.getByRole('button', { name: '重新读取原记录' }).click(); await expect(dialog.getByRole('checkbox', { name: /^已核对原结果、变化文件和能力覆盖/ })).not.toBeChecked();
  await expect(dialog.getByRole('button', { name: '明确批准并发布职责' })).toBeDisabled(); expect(state.protocol.publicationPosts).toHaveLength(1);
});

for (const condition of ['unsupported', 'uncovered', 'unknown'] as const) {
  test(`${condition}的试运行不提供发布入口`, async ({ page }) => {
    const state = await fixture(page, condition === 'unsupported' ? ['read', 'verify', 'delegate', 'mcp'] : ['read', 'search', 'write']);
    if (condition === 'uncovered') state.protocol.control.coveredCapabilities = ['read'];
    if (condition === 'unknown') state.protocol.control.trialState = 'UNKNOWN';
    const candidate = state.seedCandidate(), dialog = await openCandidate(page, candidate.id); await startTrial(dialog);
    await expect(dialog.getByRole('region', { name: '原试运行结果' })).toBeVisible(); await expect(dialog.getByRole('button', { name: '明确批准并发布职责' })).toHaveCount(0);
    if (condition === 'unsupported') await expect(dialog.getByRole('region', { name: '不可变职责候选' })).toContainText('本版不能发布这些能力');
    expect(state.protocol.publicationPosts).toHaveLength(0); expect(state.definitions[0].version).toBe(3);
  });
}

for (const invalid of ['source', 'evidence', 'requests', 'cancelable'] as const) {
  test(`试运行详情拒绝损坏的${invalid}回执，恢复后重新核对`, async ({ page }) => {
    const state = await fixture(page), candidate = state.seedCandidate(), dialog = await openCandidate(page, candidate.id);
    state.protocol.control.invalidTrial = invalid; await startTrial(dialog);
    await expect(dialog.getByRole('alert')).toBeVisible(); await expect(dialog.getByRole('button', { name: '明确批准并发布职责' })).toHaveCount(0);
    state.protocol.control.invalidTrial = ''; await dialog.getByRole('button', { name: '重新读取原记录' }).click();
    await expect(dialog.getByRole('region', { name: '原试运行结果' })).toBeVisible(); await expect(dialog.getByRole('checkbox', { name: /^已核对原结果、变化文件和能力覆盖/ })).not.toBeChecked();
    expect(state.protocol.publicationPosts).toHaveLength(0); expect(state.errors).toEqual([]);
  });
}

for (const invalid of ['child-parent', 'child-request-task', 'child-request-trial', 'child-request-candidate', 'child-evidence-task', 'child-evidence-trial', 'child-evidence-candidate', 'child-evidence-candidate-id', 'root-authorization', 'wait-version', 'wait-tool', 'wait-order', 'missing-wait', 'spawned-count', 'sibling-active', 'sibling-unknown', 'sibling-unfinished', 'sibling-request-active', 'sibling-request-unknown'] as const) {
  test(`v3 委派试运行拒绝损坏的${invalid}副任务回执，恢复后可重新读取`, async ({ page }) => {
    const state = await fixture(page, ['read', 'search', 'delegate'], true, 3);
    state.protocol.control.includeFailedSibling = invalid.startsWith('sibling-');
    const candidate = state.seedCandidate(), dialog = await openCandidate(page, candidate.id);
    state.protocol.control.invalidTrial = invalid;
    await startTrial(dialog);
    await expect(dialog.getByRole('alert')).toBeVisible();
    await expect(dialog.getByRole('button', { name: '明确批准并发布职责' })).toHaveCount(0);
    state.protocol.control.invalidTrial = '';
    await dialog.getByRole('button', { name: '重新读取原记录' }).click();
    await expect(dialog.getByRole('region', { name: '原试运行结果' })).toBeVisible();
    await expect(dialog.getByRole('checkbox', { name: /^已核对原结果、变化文件和能力覆盖/ })).not.toBeChecked();
    expect(state.protocol.publicationPosts).toHaveLength(0);
    expect(state.errors).toEqual([]);
  });
}

for (const invalid of ['id', 'version', 'partial', 'content'] as const) {
  test(`发布拒绝损坏的${invalid}回执，读取原记录恢复且不重发`, async ({ page }) => {
    const state = await fixture(page), candidate = state.seedCandidate(), dialog = await openCandidate(page, candidate.id);
    await startTrial(dialog); await expect(dialog.getByRole('button', { name: '明确批准并发布职责' })).toBeVisible(); state.protocol.control.invalidPublication = invalid; await approvePublish(dialog);
    await expect(dialog.getByRole('alert').filter({ hasText: '发布回执未确认' })).toBeVisible(); await expect(dialog.getByRole('region', { name: '原发布记录' })).toHaveCount(0);
    await dialog.getByRole('button', { name: '重新读取原记录' }).click(); await expect(dialog.getByRole('region', { name: '原发布记录' })).toContainText('已发布职责 v4');
    expect(state.protocol.publicationPosts).toHaveLength(1); expect(state.errors).toEqual([]);
  });
}

test('试运行成功但根执行尚在收尾时仍可停止，只发送一次取消且不能发布', async ({ page }) => {
  const state = await fixture(page), candidate = state.seedCandidate(), dialog = await openCandidate(page, candidate.id);
  state.protocol.control.cancelable = true; state.protocol.control.publicationBlocked = '根执行仍在收尾'; await startTrial(dialog);
  await expect(dialog.getByRole('region', { name: '原试运行结果' })).toContainText('执行收尾成功');
  await expect(dialog.getByRole('button', { name: '明确批准并发布职责' })).toHaveCount(0);
  await dialog.getByRole('button', { name: '停止原试运行' }).click(); await expect(dialog.getByRole('region', { name: '原试运行结果' })).toContainText('已取消');
  await expect(dialog.getByRole('button', { name: '停止原试运行' })).toHaveCount(0); expect(state.protocol.cancellationPosts).toEqual(['trial-1']); expect(state.protocol.publicationPosts).toHaveLength(0);
});

test('根执行在试运行开始前等待处理仍可读取历史，保留原因并禁止发布', async ({ page }) => {
  const state = await fixture(page), candidate = state.seedCandidate(); state.protocol.control.trialState = 'WAITING_INPUT'; state.protocol.control.publicationBlocked = '工作目录写入锁等待处理';
  let dialog = await openCandidate(page, candidate.id); await startTrial(dialog);
  await expect(dialog.getByRole('region', { name: '原试运行结果' })).toContainText('等待处理');
  await expect(dialog.getByRole('region', { name: '原试运行结果' })).toContainText('工作目录写入锁等待处理');
  await expect(dialog.getByRole('button', { name: '明确批准并发布职责' })).toHaveCount(0);
  dialog = await openCandidate(page, candidate.id); await expect(dialog.getByLabel('试运行历史', { exact: true }).locator('option')).toHaveText([/等待处理/]);
  await expect(dialog.getByRole('alert')).toHaveCount(0); await previewTrial(dialog); await expect(dialog.getByRole('button', { name: '确认并开始真实试运行' })).toBeDisabled();
  expect(state.protocol.trialPosts).toHaveLength(1); expect(state.protocol.publicationPosts).toHaveLength(0); expect(state.errors).toEqual([]);
});

test('在途启动和发布使用同步锁，快速重复点击只发送一次', async ({ page }) => {
  const state = await fixture(page), candidate = state.seedCandidate(), dialog = await openCandidate(page, candidate.id);
  await previewTrial(dialog); await dialog.getByRole('checkbox', { name: /^确认向上述路由发送样例/ }).check(); state.protocol.control.holdStart = true;
  const start = dialog.getByRole('button', { name: '确认并开始真实试运行' });
  await start.evaluate(button => { (button as HTMLButtonElement).click(); (button as HTMLButtonElement).click(); }); await expect.poll(() => !!state.protocol.control.releaseStart).toBe(true);
  expect(state.protocol.trialPosts).toHaveLength(1); state.protocol.control.releaseStart!();
  await dialog.getByRole('checkbox', { name: /^已核对原结果、变化文件和能力覆盖/ }).check(); state.protocol.control.holdPublication = true;
  await dialog.getByRole('button', { name: '明确批准并发布职责' }).evaluate(button => { (button as HTMLButtonElement).click(); (button as HTMLButtonElement).click(); });
  await expect.poll(() => !!state.protocol.control.releasePublication).toBe(true); expect(state.protocol.publicationPosts).toHaveLength(1); state.protocol.control.releasePublication!();
  await expect(dialog.getByRole('region', { name: '原发布记录' })).toBeVisible(); expect(state.errors).toEqual([]);
});

test('候选列表保持有界分页，坏列表恢复后可以重载读取原候选', async ({ page }) => {
  const state = await fixture(page); const entries = Array.from({ length: 18 }, () => state.seedCandidate()); await openDefinitions(page);
  const list = page.getByRole('region', { name: '待发布职责候选' }); await expect(list.locator('.definition-candidate-row')).toHaveCount(15);
  await list.getByRole('button', { name: '读取更早候选' }).click(); await expect(list.locator('.definition-candidate-row')).toHaveCount(3);
  expect(state.protocol.candidatePages).toEqual([0, 4]); state.protocol.control.invalidPage = true; await list.getByRole('button', { name: '刷新候选' }).click();
  await expect(list.getByRole('alert')).toContainText('候选列表回执无效'); state.protocol.control.invalidPage = false; await list.getByRole('button', { name: '刷新候选' }).click();
  await expect(list.locator('.definition-candidate-row')).toHaveCount(15); const dialog = await openCandidate(page, entries[17].id);
  await expect(dialog.getByRole('region', { name: '不可变职责候选' })).toContainText(entries[17].id); expect(state.errors).toEqual([]);
});

test('会话存储不可用时同进程仍保留原候选请求，查回前不重放', async ({ page }) => {
  await page.addInitScript(() => { const original = Storage.prototype.setItem; Storage.prototype.setItem = function (key, value) { if (this === sessionStorage) throw new Error('fixture storage unavailable'); return original.call(this, key, value); }; });
  const state = await fixture(page); await openDefinitions(page); await page.getByRole('button', { name: '编辑定义与模型' }).click(); const dialog = page.getByRole('dialog', { name: '编辑副 Agent 定义' });
  state.protocol.control.loseCreateOnce = true; await dialog.getByRole('button', { name: '保存职责候选' }).click(); await expect(dialog.getByRole('button', { name: '读取原候选' })).toBeVisible();
  await expect(dialog.getByRole('button', { name: '保存职责候选' })).toBeDisabled(); await dialog.getByRole('button', { name: '读取原候选' }).click();
  await expect(page.getByRole('dialog', { name: '职责候选、试运行与发布' })).toBeVisible(); expect(state.protocol.candidatePosts).toHaveLength(1); expect(state.errors).toEqual([]);
});

test('有效形状但不同内容的候选回执也被拒绝，按原编号恢复', async ({ page }) => {
  const state = await fixture(page); await openDefinitions(page); await page.getByRole('button', { name: '编辑定义与模型' }).click(); const dialog = page.getByRole('dialog', { name: '编辑副 Agent 定义' });
  state.protocol.control.invalidCandidate = 'content'; await dialog.getByRole('button', { name: '保存职责候选' }).click();
  await expect(dialog.getByRole('alert')).toContainText('候选回执不属于本次内容和基准'); await expect(dialog.getByRole('button', { name: '保存职责候选' })).toBeDisabled();
  await dialog.getByRole('button', { name: '读取原候选' }).click(); await expect(page.getByRole('dialog', { name: '职责候选、试运行与发布' })).toBeVisible();
  expect(state.protocol.candidatePosts).toHaveLength(1); expect(state.definitions[0].version).toBe(3);
});

test('独立立即停用明确确认后撤权，拒绝时保持当前职责', async ({ page }) => {
  const state = await fixture(page); await openDefinitions(page); page.once('dialog', dialog => dialog.dismiss()); await page.getByRole('button', { name: '立即停用', exact: true }).click();
  expect(state.legacyPosts).toHaveLength(0); expect(state.definitions[0].enabled).toBe(true);
  page.once('dialog', dialog => dialog.accept()); state.ui.holdDisable = true; await page.getByRole('button', { name: '立即停用', exact: true }).click();
  await expect.poll(() => !!state.ui.releaseDisable).toBe(true); expect(state.legacyPosts).toHaveLength(1); state.ui.releaseDisable!();
  await expect(page.getByRole('button', { name: '立即停用', exact: true })).toHaveCount(0); expect(state.definitions[0]).toMatchObject({ enabled: false, version: 4 }); expect(state.protocol.candidatePosts).toHaveLength(0);
});
