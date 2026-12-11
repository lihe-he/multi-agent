import { expect, test } from '@playwright/test';
import type { Locator, Page } from '@playwright/test';
import { emptyExternalWaits } from './external-waits-fixture';
import { emptySharedModelCapacity } from './shared-model-capacity-fixture';

const consentLabel = '我已核对并同意新的完整 MCP 动作清单、固定参数、超时和工具预算';
const fixedTool = {
  serverId: 'mcp-files', serverName: '文件工具服务', identity: 'fixed-service-identity', name: 'inspect_path', configVersion: 3,
  definitionVersion: 'tools-sha256-1', description: '检查指定项目文件', available: true, disabledReason: '',
  mode: 'FIXED_ARGUMENTS', allowedStageKinds: ['IMPLEMENT', 'REPAIR'],
  inputSchema: { type: 'object', properties: { path: { type: 'string' } }, required: ['path'], additionalProperties: false },
};

async function authorizationFixture(page: Page, options: { bindings?: number; state?: string; historical?: boolean; engine?: string } = {}) {
  const project = { id: 'mcp-project', name: '固定动作授权项目', path: 'D:/Projects/mcp-project' };
  const runner = { id: 'mcp-route', name: '固定动作路由', engine: options.engine || 'API', version: 2, model: 'fixture', enabled: true };
  const existingBindings = Array.from({ length: options.bindings ?? 1 }, (_, index) => ({ ...fixedTool, fixedArguments: { path: `src/part-${index}.ts` }, timeoutMs: 30000,
    actionKey: `existing-fixed-action-${index}`, alias: `mcp_existing_${index}` }));
  const task: any = { id: 'mcp-task', projectId: project.id, title: '重新确认固定动作的任务', goal: '保留真实授权与预算事实', mode: 'LEAD', state: options.state || 'PAUSED',
    createdAt: '2026-12-10T08:00:00Z', updatedAt: '2026-12-10T08:00:00Z', routeId: runner.id, routeSnapshot: runner,
    contract: { scope: ['src'], acceptance: ['授权前核对完整固定动作'], commands: ['node verify.mjs'] },
    budget: { maxCalls: 20, reserveCalls: 3, usedCalls: 5, committedCalls: 2 }, verification: { status: 'PASSED' }, review: { status: 'APPROVED' },
    plan: [{ id: 'verify', title: '验证', state: 'COMPLETED' }, { id: 'review', title: '审查', state: 'COMPLETED' }, { id: 'delivery', title: '交付', state: 'PENDING' }], evidence: [],
    ...(!options.historical ? { mcpAuthorization: { version: 1, projectId: project.id, mode: 'FIXED_ARGUMENTS', bindings: existingBindings },
      mcpBudget: { maxCalls: 8, maxDurationMs: 240000, usedCalls: 2, committedDurationMs: 60000 } } : {}),
  };
  const control = { tools: [structuredClone(fixedTool)] as any[], toolsStatus: 200, rawTools: false, taskSnapshot: null as any, operations: [] as any[], postStatus: 200,
    postMode: 'normal' as 'normal' | 'lost' | 'raw' | 'invalid' | 'lost-before-save', holdTools: false, releaseTools: () => {}, toolsReturned: 0,
    holdPost: false, releasePost: () => {}, holdTask: false, releaseTask: () => {}, stateFailure: false };
  const requests: { path: string; method: string; token: string; body?: any }[] = [], posts: any[] = [], errors: string[] = [];
  await page.addInitScript(() => sessionStorage.setItem('workbench-token', 'mcp-authorization-fixture-token'));
  page.on('pageerror', failure => errors.push(failure.message));
  await page.route('**/workbench-config.json', route => route.fulfill({ json: { apiBaseUrl: '' } }));
  await page.route('**/api/**', async route => {
    const request = route.request(), url = new URL(request.url()), path = url.pathname.slice(url.pathname.indexOf('/api'));
    requests.push({ path: url.pathname + url.search, method: request.method(), token: request.headers().authorization || '', ...(request.method() === 'POST' ? { body: request.postDataJSON() } : {}) });
    if (path === '/api/state') return route.fulfill({ status: control.stateFailure ? 503 : 200, json: control.stateFailure ? { message: '核心暂不可达' } : {
      projects: [project], tasks: [task], routes: [runner], profiles: [], memories: [], system: { storageHealthy: true, version: 'mcp-fixture' },
    } });
    if (path === '/api/mcp/task-tools') {
      const tools = structuredClone(control.tools), status = control.toolsStatus, raw = control.rawTools;
      if (control.holdTools) { control.holdTools = false; await new Promise<void>(resolve => { control.releaseTools = resolve; }); }
      if (raw) await route.fulfill({ contentType: 'application/json', body: '{"tools":' }).catch(() => {});
      else await route.fulfill({ status, json: status === 200 ? { tools, limitations: ['仅固定参数，不自动重试'] } : { message: '工具定义暂不可读' } }).catch(() => {});
      control.toolsReturned++; return;
    }
    if (path === '/api/tasks/mcp-task/mcp-authorization' && request.method() === 'POST') {
      const body = request.postDataJSON(); posts.push(body);
      if (control.holdPost) { control.holdPost = false; await new Promise<void>(resolve => { control.releasePost = resolve; }); }
      if (control.postStatus !== 200) return route.fulfill({ status: control.postStatus, json: { message: 'MCP 授权版本已变化，请刷新任务后重新确认' } });
      if (control.postMode === 'lost-before-save') return route.abort('connectionfailed');
      task.mcpAuthorization = { version: body.expectedVersion + 1, projectId: project.id, mode: 'FIXED_ARGUMENTS', createdAt: '2026-12-10T09:00:00Z',
        bindings: body.mcpBindings.map((binding: any, index: number) => ({ ...control.tools.find(tool => tool.serverId === binding.serverId && tool.name === binding.name), ...binding,
          actionKey: `saved-fixed-action-${index}`, alias: `mcp_saved_${index}`, allowedStageKinds: ['IMPLEMENT', 'REPAIR'] })) };
      task.mcpBudget = { ...body.mcpBudget, usedCalls: task.mcpBudget?.usedCalls ?? 0, committedDurationMs: task.mcpBudget?.committedDurationMs ?? 0 };
      task.state = task.state === 'DRAFT' ? 'DRAFT' : 'PAUSED'; task.verification = { status: 'NOT_RUN' }; task.review = { status: 'NOT_RUN' };
      task.plan.forEach((stage: any) => { stage.state = 'PENDING'; }); task.updatedAt = '2026-12-10T09:00:00Z';
      if (control.postMode === 'lost') return route.abort('connectionfailed');
      if (control.postMode === 'raw') return route.fulfill({ contentType: 'application/json', body: '{"id":' });
      if (control.postMode === 'invalid') return route.fulfill({ json: { task } });
      return route.fulfill({ json: task });
    }
    if (path === '/api/tasks/mcp-task') {
      const value = structuredClone(control.taskSnapshot || task);
      if (control.holdTask) { control.holdTask = false; await new Promise<void>(resolve => { control.releaseTask = resolve; }); }
      return route.fulfill({ json: value }).catch(() => {});
    }
    if (path === '/api/resources') return route.fulfill({ json: { protocolVersion: 1, scope: 'LOCAL_LEASES_AND_TEAM_DEPENDENCIES', capturedAt: '2026-12-10T08:00:00Z',
      capacities: { model: 2, tool: 2, process: 4 }, used: {}, holders: { total: 0, items: [] }, waiters: { total: 0, items: [] },
      dependencyWaits: { total: 0, items: [] }, blocked: { total: 0, items: [] }, rejectedCycles: { total: 0, items: [] } } });
    if (path === '/api/resources/external-waits') return route.fulfill({ json: emptyExternalWaits() });
    if (path === '/api/resources/shared-model-capacity') return route.fulfill({ json: emptySharedModelCapacity() });
    if (path === '/api/stage-resources') return route.fulfill({ json: { protocolVersion: 1, scope: 'LOCAL_CORE_LOGICAL_RESERVATIONS', definitions: [] } });
    if (path.endsWith('/events')) return route.fulfill({ json: { events: [], cursor: 0, hasMore: false } });
    if (path.endsWith('/mcp-operations')) return route.fulfill({ json: control.operations });
    return route.fulfill({ json: {} });
  });
  return { task, control, posts, requests, errors };
}

async function openAuthorization(page: Page) {
  await page.goto('/'); await expect(page.getByRole('button', { name: '本地核心已连接', exact: true })).toBeVisible();
  await page.getByRole('button', { name: '研发任务', exact: true }).click();
  await page.getByRole('button', { name: '重新确认固定动作的任务' }).click();
  await page.getByRole('button', { name: '重新授权 MCP 动作', exact: true }).click();
  return page.getByRole('dialog', { name: '重新授权 MCP 固定动作', exact: true });
}

async function addAction(dialog: Locator, path = 'src/new.ts') {
  await dialog.getByLabel('添加固定动作', { exact: true }).selectOption(JSON.stringify(['mcp-files', 'inspect_path']));
  await dialog.getByRole('button', { name: '添加到授权清单', exact: true }).click();
  const rows = dialog.getByRole('region', { name: /^固定动作 \d+$/ });
  const index = await rows.count();
  await dialog.getByLabel(`固定 JSON 参数 · 动作 ${index}`, { exact: true }).fill(JSON.stringify({ path }, null, 2));
}

for (const width of [1440, 430]) {
  test(`空绑定任务可新增完整固定动作，保存不调用模型或MCP ${width}px`, async ({ page }) => {
    await page.setViewportSize({ width, height: 1000 });
    const state = await authorizationFixture(page, { bindings: 0, state: 'AWAITING_ACCEPTANCE' }), dialog = await openAuthorization(page);
    await expect(dialog.getByText('当前授权版本 1', { exact: false })).toBeVisible();
    await expect(dialog.getByText(/当前清单为空/)).toBeVisible(); await addAction(dialog);
    await dialog.getByLabel('单次超时（毫秒）· 动作 1', { exact: true }).fill('42000');
    await dialog.getByLabel('MCP 最大调用数', { exact: true }).fill('12'); await dialog.getByLabel('MCP 总超时承诺（毫秒）', { exact: true }).fill('360000');
    const save = dialog.getByRole('button', { name: '保存 MCP 授权', exact: true }); await expect(save).toBeDisabled();
    await dialog.getByLabel(consentLabel).check(); await expect(save).toBeEnabled();
    expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true);
    await save.click(); await expect(dialog).toBeHidden();
    expect(state.posts).toEqual([{ expectedVersion: 1, mcpBindings: [{ serverId: 'mcp-files', name: 'inspect_path', configVersion: 3, definitionVersion: 'tools-sha256-1',
      fixedArguments: { path: 'src/new.ts' }, timeoutMs: 42000 }], mcpBudget: { maxCalls: 12, maxDurationMs: 360000 } }]);
    expect(state.task.state).toBe('PAUSED'); expect(state.task.verification.status).toBe('NOT_RUN'); expect(state.task.review.status).toBe('NOT_RUN');
    expect(state.task.budget).toEqual({ maxCalls: 20, reserveCalls: 3, usedCalls: 5, committedCalls: 2 });
    expect(state.task.mcpBudget).toMatchObject({ usedCalls: 2, committedDurationMs: 60000 });
    expect(state.requests.filter(request => request.method === 'POST').map(request => request.path)).toEqual(['/api/tasks/mcp-task/mcp-authorization']);
    expect(state.requests.some(request => /\/call$|\/probe$|\/approve$|\/resume$|\/chat\/completions/.test(request.path))).toBe(false);
    expect(state.errors).toEqual([]);
  });
}

test('历史任务没有授权快照时使用后端缺省版本1，草稿保存保持DRAFT', async ({ page }) => {
  const state = await authorizationFixture(page, { historical: true, state: 'DRAFT' }), dialog = await openAuthorization(page);
  await expect(dialog.getByText(/当前授权版本 1/)).toBeVisible(); await addAction(dialog);
  await dialog.getByLabel(consentLabel).check(); await dialog.getByRole('button', { name: '保存 MCP 授权', exact: true }).click();
  await expect(dialog).toBeHidden(); expect(state.posts[0].expectedVersion).toBe(1); expect(state.task.state).toBe('DRAFT'); expect(state.task.mcpAuthorization.version).toBe(2);
  expect(state.task.mcpBudget).toMatchObject({ maxCalls: 8, maxDurationMs: 240000, usedCalls: 0, committedDurationMs: 0 }); expect(state.errors).toEqual([]);
});

test('空绑定任务仍展示UNKNOWN和ACK原操作与来源，核心409保留旧事实', async ({ page }) => {
  const state = await authorizationFixture(page, { bindings: 0 });
  state.control.operations = ['UNKNOWN', 'ACKNOWLEDGED'].map((status, index) => ({ id: `original-operation-${index}`, taskId: state.task.id, projectId: state.task.projectId,
    serverId: fixedTool.serverId, serverName: fixedTool.serverName, identity: fixedTool.identity, tool: fixedTool.name, actionKey: `removed-action-${index}`, authorizationVersion: 1,
    state: status, dispatchState: index ? 'ACKNOWLEDGED' : 'UNKNOWN', stopState: index ? 'CONFIRMED' : 'UNCONFIRMED',
    agentRunId: `original-agent-${index}`, modelRequestId: `original-model-${index}`, toolCallId: `original-tool-${index}`, taskExecutionId: `original-execution-${index}`,
    dispatchActionId: `original-dispatch-${index}`, workspaceWriteLeaseId: `original-write-${index}` }));
  const dialog = await openAuthorization(page), history = dialog.getByRole('region', { name: '原 MCP 操作历史', exact: true });
  for (const value of ['original-operation-0', 'removed-action-0', 'UNKNOWN', 'UNCONFIRMED', 'original-agent-0', 'original-model-0', 'original-tool-0', 'original-write-0', 'original-operation-1']) await expect(history.getByText(value, { exact: true }).first()).toBeVisible();
  await expect(history.getByText('ACKNOWLEDGED', { exact: true }).first()).toBeVisible(); await addAction(dialog);
  state.control.postStatus = 409; await dialog.getByLabel(consentLabel).check(); await dialog.getByRole('button', { name: '保存 MCP 授权', exact: true }).click();
  await expect(dialog.getByRole('alert')).toContainText('草稿已保留'); await expect(history.getByText('original-operation-0', { exact: true })).toBeVisible();
  expect(state.posts).toHaveLength(1); expect(state.task.mcpAuthorization.bindings).toEqual([]); expect(state.control.operations[0].state).toBe('UNKNOWN'); expect(state.errors).toEqual([]);
});

test('同一工具的不同固定动作完整保留，编辑内容会撤销同意', async ({ page }) => {
  const state = await authorizationFixture(page, { bindings: 2 }), dialog = await openAuthorization(page);
  await expect(dialog.getByLabel('固定 JSON 参数 · 动作 2', { exact: true })).toHaveValue(JSON.stringify({ path: 'src/part-1.ts' }, null, 2));
  await dialog.getByLabel(consentLabel).check();
  await dialog.getByLabel('固定 JSON 参数 · 动作 1', { exact: true }).fill('{"path":"src/changed.ts"}');
  await expect(dialog.getByLabel(consentLabel)).not.toBeChecked(); await expect(dialog.getByRole('button', { name: '保存 MCP 授权', exact: true })).toBeDisabled();
  await dialog.getByLabel(consentLabel).check(); await dialog.getByRole('button', { name: '保存 MCP 授权', exact: true }).click(); await expect(dialog).toBeHidden();
  expect(state.posts[0].mcpBindings.map((item: any) => item.fixedArguments)).toEqual([{ path: 'src/changed.ts' }, { path: 'src/part-1.ts' }]);
  expect(state.posts[0].mcpBindings.every((item: any) => !('actionKey' in item) && !('alias' in item))).toBe(true); expect(state.errors).toEqual([]);
});

test('预算不低于已登记消耗，完整参数与重复动作校验阻止提交', async ({ page }) => {
  const state = await authorizationFixture(page), dialog = await openAuthorization(page), consent = dialog.getByLabel(consentLabel);
  await expect(consent).toBeEnabled(); await dialog.getByLabel('MCP 最大调用数', { exact: true }).fill('1'); await expect(consent).toBeDisabled();
  await dialog.getByLabel('MCP 最大调用数', { exact: true }).fill('8'); await dialog.getByLabel('MCP 总超时承诺（毫秒）', { exact: true }).fill('59000'); await expect(consent).toBeDisabled();
  await dialog.getByLabel('MCP 总超时承诺（毫秒）', { exact: true }).fill('240000');
  for (const [value, message] of [['[]', '不能使用数组或空值'], ['{"path":', '完整有效的 JSON 对象'], ['{"token":"credential"}', '不能保存凭据'], ['{"path":"' + 'x'.repeat(16385) + '"}', '不能超过 16 KiB']] as const) {
    await dialog.getByLabel('固定 JSON 参数 · 动作 1', { exact: true }).fill(value); await expect(dialog.getByRole('alert')).toContainText(message); await expect(consent).toBeDisabled();
  }
  await dialog.getByLabel('固定 JSON 参数 · 动作 1', { exact: true }).fill('{"path":"src/same.ts"}'); await addAction(dialog, 'src/same.ts');
  await expect(dialog.getByRole('alert')).toContainText('不能重复授权'); await expect(consent).toBeDisabled(); expect(state.posts).toEqual([]); expect(state.errors).toEqual([]);
});

test('已探测服务版本变化时保留固定参数，明确采用新定义并重新同意', async ({ page }) => {
  const state = await authorizationFixture(page); state.control.tools[0].configVersion = 4; state.control.tools[0].definitionVersion = 'tools-sha256-2';
  const dialog = await openAuthorization(page); await expect(dialog.getByRole('button', { name: '保存 MCP 授权', exact: true })).toBeDisabled();
  await dialog.getByRole('button', { name: '采用当前工具定义 · 动作 1', exact: true }).click();
  await expect(dialog.getByLabel('固定 JSON 参数 · 动作 1', { exact: true })).toHaveValue(JSON.stringify({ path: 'src/part-0.ts' }, null, 2));
  await dialog.getByLabel(consentLabel).check(); await dialog.getByRole('button', { name: '保存 MCP 授权', exact: true }).click(); await expect(dialog).toBeHidden();
  expect(state.posts[0].mcpBindings[0]).toMatchObject({ configVersion: 4, definitionVersion: 'tools-sha256-2', fixedArguments: { path: 'src/part-0.ts' } }); expect(state.errors).toEqual([]);
});

test('409保留草稿和预算，重新读取实际版本后需要再次同意', async ({ page }) => {
  const state = await authorizationFixture(page), dialog = await openAuthorization(page);
  await expect(dialog.getByLabel(consentLabel)).toBeEnabled();
  await dialog.getByLabel('固定 JSON 参数 · 动作 1', { exact: true }).fill('{"path":"src/draft.ts"}'); await dialog.getByLabel('MCP 最大调用数', { exact: true }).fill('10');
  await dialog.getByLabel(consentLabel).check(); state.control.postStatus = 409;
  await dialog.getByRole('button', { name: '保存 MCP 授权', exact: true }).click(); await expect(dialog.getByRole('alert')).toContainText('草稿已保留');
  await expect(dialog.getByLabel(consentLabel)).not.toBeChecked(); await expect(dialog.getByRole('button', { name: '保存 MCP 授权', exact: true })).toBeDisabled();
  state.task.mcpAuthorization.version = 5; state.control.postStatus = 200;
  await dialog.getByRole('button', { name: '重新读取当前授权', exact: true }).click(); await expect(dialog.getByText(/当前授权版本 5/)).toBeVisible();
  await expect(dialog.getByLabel('固定 JSON 参数 · 动作 1', { exact: true })).toHaveValue('{"path":"src/draft.ts"}'); await expect(dialog.getByLabel('MCP 最大调用数', { exact: true })).toHaveValue('10');
  await expect(dialog.getByLabel(consentLabel)).not.toBeChecked(); await dialog.getByLabel(consentLabel).check();
  await dialog.getByRole('button', { name: '保存 MCP 授权', exact: true }).click(); await expect(dialog).toBeHidden();
  expect(state.posts.map(post => post.expectedVersion)).toEqual([1, 5]); expect(state.posts[1].mcpBindings[0].fixedArguments).toEqual({ path: 'src/draft.ts' }); expect(state.errors).toEqual([]);
});

test('提交进行中禁用重复保存及关闭，完成后仅有一次POST', async ({ page }) => {
  const state = await authorizationFixture(page), dialog = await openAuthorization(page); await dialog.getByLabel(consentLabel).check();
  state.control.holdPost = true; await dialog.getByRole('button', { name: '保存 MCP 授权', exact: true }).click(); await expect.poll(() => state.posts.length).toBe(1);
  await expect(dialog.getByRole('button', { name: '正在保存…', exact: true })).toBeDisabled(); await expect(dialog.getByRole('button', { name: '关闭', exact: true })).toBeDisabled();
  await page.keyboard.press('Escape'); await expect(dialog).toBeVisible(); await dialog.getByRole('button', { name: '关闭对话框', exact: true }).click(); await expect(dialog).toBeVisible();
  state.control.releasePost(); await expect(dialog).toBeHidden(); expect(state.posts).toHaveLength(1); expect(state.errors).toEqual([]);
});

for (const mode of ['lost', 'raw', 'invalid'] as const) {
  test(`保存${mode}响应后只GET核对任务事实，不自动重发授权`, async ({ page }) => {
    const state = await authorizationFixture(page), dialog = await openAuthorization(page); await dialog.getByLabel(consentLabel).check();
    state.control.postMode = mode; await dialog.getByRole('button', { name: '保存 MCP 授权', exact: true }).click();
    await expect(dialog.getByRole('alert')).toContainText('保存结果尚未确认'); await expect(dialog.getByRole('button', { name: '保存 MCP 授权', exact: true })).toBeDisabled();
    const start = state.requests.length; await dialog.getByRole('button', { name: '读取任务核对授权结果', exact: true }).click(); await expect(dialog).toBeHidden();
    expect(state.posts).toHaveLength(1); expect(state.requests.slice(start).filter(request => request.method === 'POST')).toEqual([]);
    expect(state.requests.slice(start).some(request => request.path === '/api/tasks/mcp-task' && request.method === 'GET')).toBe(true);
    expect(state.task.mcpAuthorization.version).toBe(2); expect(state.errors).toEqual([]);
  });
}

test('丢失响应但未保存时保持未知，关窗重开仍不能重复POST', async ({ page }) => {
  const state = await authorizationFixture(page), dialog = await openAuthorization(page); await dialog.getByLabel(consentLabel).check();
  state.control.postMode = 'lost-before-save'; await dialog.getByRole('button', { name: '保存 MCP 授权', exact: true }).click(); await expect(dialog.getByRole('alert')).toContainText('保存结果尚未确认');
  await dialog.getByRole('button', { name: '读取任务核对授权结果', exact: true }).click(); await expect(dialog.getByRole('alert')).toContainText('不能重发授权');
  await dialog.getByRole('button', { name: '关闭', exact: true }).click(); await expect(dialog).toBeHidden();
  await page.getByRole('button', { name: '重新授权 MCP 动作', exact: true }).click(); await expect(dialog.getByRole('alert')).toContainText('不能重发授权');
  await expect(dialog.getByRole('button', { name: '保存 MCP 授权', exact: true })).toBeDisabled(); expect(state.posts).toHaveLength(1); expect(state.task.mcpAuthorization.version).toBe(1); expect(state.errors).toEqual([]);
});

test('浏览器刷新保留待核对授权且不存令牌，重新打开只读事实', async ({ page }) => {
  const state = await authorizationFixture(page), dialog = await openAuthorization(page); await dialog.getByLabel(consentLabel).check();
  state.control.postMode = 'lost-before-save'; await dialog.getByRole('button', { name: '保存 MCP 授权', exact: true }).click(); await expect(dialog.getByRole('alert')).toContainText('保存结果尚未确认');
  const stored = await page.evaluate(() => Object.entries(sessionStorage).filter(([key]) => key.startsWith('workbench-pending-mcp-authorization:')));
  expect(stored).toHaveLength(1); expect(JSON.stringify(stored)).not.toContain('mcp-authorization-fixture-token');
  await page.reload(); const reopened = await openAuthorization(page);
  await expect(reopened.getByRole('alert')).toContainText('不能重发授权'); await expect(reopened.getByRole('button', { name: '保存 MCP 授权', exact: true })).toBeDisabled();
  expect(state.posts).toHaveLength(1); expect(state.errors).toEqual([]);
});

for (const kind of ['malformed', 'duplicate', 'snapshot', 'operation'] as const) {
  test(`当前授权读取${kind}时不接受部分事实或虚构版本`, async ({ page }) => {
    const state = await authorizationFixture(page);
    if (kind === 'malformed') state.control.rawTools = true;
    if (kind === 'duplicate') state.control.tools.push(structuredClone(state.control.tools[0]));
    if (kind === 'snapshot') { state.control.taskSnapshot = structuredClone(state.task); delete state.control.taskSnapshot.mcpAuthorization.bindings[0].identity; }
    if (kind === 'operation') state.control.operations = [{ id: 'cross-task-operation', taskId: 'another-task', projectId: state.task.projectId, serverId: fixedTool.serverId,
      identity: fixedTool.identity, tool: fixedTool.name, state: 'UNKNOWN', dispatchState: 'UNKNOWN', stopState: 'UNCONFIRMED' }];
    const dialog = await openAuthorization(page); await expect(dialog.getByRole('alert')).toBeVisible();
    await expect(dialog.getByRole('button', { name: '保存 MCP 授权', exact: true })).toBeDisabled(); expect(state.posts).toEqual([]); expect(state.errors).toEqual([]);
  });
}

test('浏览器存储拒写时准确提示刷新限制，同页仍阻止重复授权', async ({ page }) => {
  const state = await authorizationFixture(page), dialog = await openAuthorization(page); await dialog.getByLabel(consentLabel).check();
  await page.evaluate(() => {
    const original = Storage.prototype.setItem;
    Storage.prototype.setItem = function(key, value) { if (key.startsWith('workbench-pending-mcp-authorization:')) throw new DOMException('storage blocked', 'SecurityError'); original.call(this, key, value); };
  });
  state.control.postMode = 'lost-before-save'; await dialog.getByRole('button', { name: '保存 MCP 授权', exact: true }).click();
  await expect(dialog.getByText(/浏览器未能保存本次待核对记录/)).toBeVisible(); await expect(dialog.getByRole('button', { name: '保存 MCP 授权', exact: true })).toBeDisabled();
  await dialog.getByRole('button', { name: '关闭', exact: true }).click(); await page.getByRole('button', { name: '重新授权 MCP 动作', exact: true }).click();
  await expect(dialog.getByRole('alert')).toContainText('不能重发授权'); expect(state.posts).toHaveLength(1); expect(state.errors).toEqual([]);
});

test('页面暂停使旧读取和原同意失效，恢复后需手动读取新版本', async ({ page }) => {
  const state = await authorizationFixture(page), dialog = await openAuthorization(page); await dialog.getByLabel(consentLabel).check();
  state.control.holdTools = true; await dialog.getByRole('button', { name: '重新读取当前授权', exact: true }).click();
  await expect.poll(() => state.requests.filter(request => request.path.includes('/mcp/task-tools')).length).toBe(2);
  await page.evaluate(() => { window.dispatchEvent(new PageTransitionEvent('pagehide', { persisted: true })); window.dispatchEvent(new PageTransitionEvent('pageshow', { persisted: true })); });
  await expect(dialog.getByText(/任务事实已失效或页面已暂停/)).toBeVisible(); state.control.releaseTools(); await expect.poll(() => state.control.toolsReturned).toBe(2);
  await expect(dialog.getByLabel(consentLabel)).not.toBeChecked(); await expect(dialog.getByRole('button', { name: '保存 MCP 授权', exact: true })).toBeDisabled();
  state.task.mcpAuthorization.version = 7; await dialog.getByRole('button', { name: '重新读取当前授权', exact: true }).click(); await expect(dialog.getByText(/当前授权版本 7/)).toBeVisible();
  await expect(dialog.getByLabel(consentLabel)).not.toBeChecked(); expect(state.posts).toEqual([]); expect(state.errors).toEqual([]);
});

test('页面暂停中断保存后保持结果未知，恢复只能读取任务事实', async ({ page }) => {
  const state = await authorizationFixture(page), dialog = await openAuthorization(page); await dialog.getByLabel(consentLabel).check(); state.control.holdPost = true;
  await dialog.getByRole('button', { name: '保存 MCP 授权', exact: true }).click(); await expect.poll(() => state.posts.length).toBe(1);
  await page.evaluate(() => { window.dispatchEvent(new PageTransitionEvent('pagehide', { persisted: true })); window.dispatchEvent(new PageTransitionEvent('pageshow', { persisted: true })); });
  await expect(dialog.getByText(/存在已提交且结果未确认的授权/)).toBeVisible(); state.control.releasePost(); await expect.poll(() => state.task.mcpAuthorization.version).toBe(2);
  await dialog.getByRole('button', { name: '读取任务核对授权结果', exact: true }).click(); await expect(dialog).toBeHidden(); expect(state.posts).toHaveLength(1); expect(state.errors).toEqual([]);
});

test('关闭时取消旧清单读取，重开后迟到结果不能覆盖新版本', async ({ page }) => {
  const state = await authorizationFixture(page); state.control.holdTools = true; const dialog = await openAuthorization(page);
  await expect.poll(() => state.requests.filter(request => request.path.includes('/mcp/task-tools')).length).toBe(1); await dialog.getByRole('button', { name: '关闭', exact: true }).click(); await expect(dialog).toBeHidden();
  state.task.mcpAuthorization.version = 9; await page.getByRole('button', { name: '重新授权 MCP 动作', exact: true }).click(); await expect(dialog.getByText(/当前授权版本 9/)).toBeVisible();
  state.control.releaseTools(); await expect.poll(() => state.control.toolsReturned).toBe(2); await expect(dialog.getByText(/当前授权版本 9/)).toBeVisible();
  await expect(dialog.getByLabel(consentLabel)).not.toBeChecked(); expect(state.posts).toEqual([]); expect(state.errors).toEqual([]);
});

test('断连清除同意，更新核心地址和令牌后只接受当前核心授权', async ({ page }) => {
  const state = await authorizationFixture(page), dialog = await openAuthorization(page); await dialog.getByLabel(consentLabel).check();
  state.control.stateFailure = true; await page.evaluate(() => window.dispatchEvent(new Event('offline'))); await expect(page.getByRole('button', { name: '本地核心未连接', exact: true })).toBeVisible();
  await expect(dialog.getByLabel(consentLabel)).not.toBeChecked(); await expect(dialog.getByRole('button', { name: '保存 MCP 授权', exact: true })).toBeDisabled();
  state.control.stateFailure = false; await page.evaluate(() => window.dispatchEvent(new Event('online'))); await expect(page.getByRole('button', { name: '本地核心已连接', exact: true })).toBeVisible();
  await dialog.getByRole('button', { name: '关闭', exact: true }).click();
  await page.getByRole('button', { name: '本地核心已连接', exact: true }).click(); const settings = page.getByRole('dialog', { name: '连接本地核心', exact: true });
  await settings.getByLabel('本机核心地址', { exact: true }).fill('/chosen'); await settings.getByLabel('访问令牌', { exact: true }).fill('chosen-mcp-token');
  await settings.getByRole('button', { name: '连接并验证', exact: true }).click(); await expect(settings).toBeHidden(); await expect(page.getByRole('button', { name: '本地核心已连接', exact: true })).toBeVisible();
  state.task.mcpAuthorization.version = 11;
  await page.getByRole('button', { name: '研发任务', exact: true }).click(); await page.getByRole('button', { name: '重新确认固定动作的任务' }).click(); await page.getByRole('button', { name: '重新授权 MCP 动作', exact: true }).click();
  await expect(dialog.getByText(/当前授权版本 11/)).toBeVisible(); await expect(dialog.getByLabel(consentLabel)).not.toBeChecked();
  await dialog.getByLabel(consentLabel).check(); await dialog.getByRole('button', { name: '保存 MCP 授权', exact: true }).click(); await expect(dialog).toBeHidden();
  expect(state.requests.filter(request => request.method === 'POST')).toMatchObject([{ path: '/chosen/api/tasks/mcp-task/mcp-authorization', token: 'Bearer chosen-mcp-token', body: { expectedVersion: 11 } }]); expect(state.errors).toEqual([]);
});

test('撤回全部固定动作保留已登记预算', async ({ page }) => {
  const state = await authorizationFixture(page), dialog = await openAuthorization(page); await expect(dialog.getByLabel(consentLabel)).toBeEnabled();
  await dialog.getByRole('button', { name: '移除动作 1', exact: true }).click(); await dialog.getByLabel(consentLabel).check();
  await dialog.getByRole('button', { name: '保存 MCP 授权', exact: true }).click(); await expect(dialog).toBeHidden(); expect(state.posts[0].mcpBindings).toEqual([]);
  expect(state.task.mcpBudget).toMatchObject({ usedCalls: 2, committedDurationMs: 60000 }); expect(state.errors).toEqual([]);
});

for (const [state, engine] of [['RUNNING', 'API'], ['COMPLETED', 'API'], ['PAUSED', 'CODEX']] as const) {
  test(`${state}/${engine}任务不允许打开MCP重授权`, async ({ page }) => {
    const fixture = await authorizationFixture(page, { state, engine }); await page.goto('/'); await expect(page.getByRole('button', { name: '本地核心已连接', exact: true })).toBeVisible();
    await page.getByRole('button', { name: '研发任务', exact: true }).click();
    if (state === 'COMPLETED') await page.getByRole('button', { name: '已完成', exact: true }).click();
    await page.getByRole('button', { name: '重新确认固定动作的任务' }).click(); await expect(page.getByRole('button', { name: '重新授权 MCP 动作', exact: true })).toBeDisabled(); expect(fixture.posts).toEqual([]); expect(fixture.errors).toEqual([]);
  });
}
