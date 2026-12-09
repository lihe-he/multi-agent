import { expect, test } from '@playwright/test';
import type { Page } from '@playwright/test';
import type { AgentDefinition, Route, Task } from '../src/types';
import type { StageResourceBinding, StageResourceDefinition, WorkflowResourceLease } from '../src/stage-resources';
import type { WorkflowAttempt, WorkflowDsl, WorkflowReadiness, WorkflowVersion } from '../src/workflow-types';
import { emptyExternalWaits } from './external-waits-fixture';
import { emptyModelRequestLeases } from './model-request-leases-fixture';
import { emptySharedModelCapacity } from './shared-model-capacity-fixture';

const createdAt = '2026-12-05T06:00:00Z';
const scope = 'LOCAL_CORE_LOGICAL_RESERVATIONS' as const;
const resourceId = '9ab24b69-d13b-4bc0-9c2e-a10000000001';
const project = { id: 'stage-project', name: '预约项目', path: 'D:/Projects/stage-fixture' };
const otherProject = { id: 'other-stage-project', name: '另一个项目', path: 'D:/Projects/other-stage-fixture' };
const rootRoute: Route = { id: 'stage-route', name: '预约模型', engine: 'API', version: 1, enabled: true, baseUrl: 'http://127.0.0.1:19999/v1', model: 'fixture', provider: '本地夹具' };
const actor: AgentDefinition = { id: 'stage-researcher', version: 1, name: '预约调查员', role: 'researcher', instructions: '检查原始依据', routeId: rootRoute.id, enabled: true, capabilities: ['read', 'search'], scope: ['**'], maxCalls: 4 };
const definition = (): StageResourceDefinition => ({ id: resourceId, version: 1, name: '测试环境预约', description: '同核心节点容量', capacity: 1, projectIds: [project.id], enabled: true, scope, createdAt, updatedAt: createdAt });
const binding = (): StageResourceBinding => { const { enabled: _enabled, createdAt: _createdAt, updatedAt: _updatedAt, ...value } = definition(); return value; };
const dsl = (withResource = true): WorkflowDsl => ({ dslVersion: 1, inputs: ['goal', 'contract', 'baseline'], maxParallel: 1, nodes: [{ id: 'inspect', kind: 'INVESTIGATE', title: '预约中的调查', role: actor.role,
  definitionId: actor.id, definitionVersion: actor.version, goal: '保留原始依据', dependencies: [], inputs: ['goal'], outputs: ['inspect:result'], scope: actor.scope, permissions: ['read', 'search'], maxCalls: 2,
  timeoutSeconds: 60, acceptance: ['保存来源'], termination: '完成或取消', ...(withResource ? { resources: [resourceId] } : {}) }] });
const permissions = { capabilities: ['read', 'search'], readScopeLayers: [['**']], writeScopeLayers: [] };
const snapshotDigest = 'a'.repeat(64), digest = 'b'.repeat(64);
const version = (withResource = true): WorkflowVersion => ({ id: 'stage-workflow:v1', definitionId: 'stage-workflow', version: 1, name: '预约流程', projectId: project.id, dsl: dsl(withResource), digest, agentDefinitions: [actor], source: 'USER', createdAt });
const readiness = (): WorkflowReadiness => {
  const identity = { id: rootRoute.id, version: 1, name: rootRoute.name, engine: rootRoute.engine, model: 'fixture', provider: '本地夹具', baseUrl: rootRoute.baseUrl || '' };
  return { rootRoute: identity, extraRoutes: [], blockers: [], nodes: [{ id: 'inspect', title: '预约中的调查', inputs: ['goal'], rootInputs: ['goal'], blockers: [], route: identity,
    resources: [binding()], resourceScope: 'WORKFLOW_NODE_ATTEMPT' }] };
};

function attemptRecord(withResource = true): WorkflowAttempt {
  return { id: 'original-node-attempt', taskId: 'resource-task', taskExecutionId: 'original-task-execution', dispatchActionId: 'original-dispatch', agentRunId: 'original-agent-run', workflowRunId: 'original-workflow-run', nodeId: 'inspect',
    node: dsl(withResource).nodes[0], attempt: 1, sequence: 1, state: 'UNKNOWN', integrationState: 'NOT_INTEGRATED', permissions, ancestorNodeIds: [], createdAt,
    ...(withResource ? { workflowResourceLeases: [{ protocolVersion: 1, scope: 'WORKFLOW_NODE_ATTEMPT', id: 'original-node-attempt', workflowNodeAttemptId: 'original-node-attempt', taskId: 'resource-task', taskExecutionId: 'original-task-execution', dispatchActionId: 'original-dispatch',
      agentRunId: 'original-agent-run', workflowRunId: 'original-workflow-run', nodeId: 'inspect', snapshotDigest, bindings: [binding()], state: 'UNKNOWN', createdAt, grantedAt: createdAt, reason: '原模型请求结果待核对',
      lease: { leaseId: 'original-resource-lease', requestId: 'original-resource-request', owner: { ownerId: 'agent:resource-task:original-agent-run', taskId: 'resource-task', taskExecutionId: 'original-task-execution', agentRunId: 'original-agent-run', operationId: '' },
        resources: { [`declared:${resourceId}`]: 1 }, sequence: 4, grantedAt: createdAt } } as WorkflowResourceLease] } : {}) };
}

async function fixture(page: Page, withResource = true) {
  const definitions = [definition()], writes: { path: string; body: any; token: string }[] = [], reads: string[] = [], errors: string[] = [];
  const control = { registry: null as unknown, loseCreate: false, createReplyId: '', toggleConflict: false, holdNext: false, release: () => {}, returned: 0, stateFailure: false,
    diagnosticsAdmission: undefined as unknown,
    readiness: null as WorkflowReadiness | null, attempt: attemptRecord(withResource), holdReadiness: false, releaseReadiness: () => {}, readinessReturned: 0 };
  const workflow = version(withResource);
  const task: Task = { id: 'resource-task', projectId: project.id, title: '原资源流程任务', goal: '保留原预约', state: 'UNKNOWN', mode: 'LEAD', routeId: rootRoute.id, routeSnapshot: rootRoute, createdAt, updatedAt: createdAt,
    workspace: 'D:/fixture/work', version: 'c'.repeat(64), workflowProtocolVersion: 1, workflowRunId: 'original-workflow-run', workflow: { ...workflow, protocolVersion: 1, snapshotDigest,
      bindings: [{ nodeId: 'inspect', actor, routeSnapshot: rootRoute, permissions, ...(withResource ? { resources: [binding()], resourceScope: 'WORKFLOW_NODE_ATTEMPT' as const } : {}) }] },
    contract: { scope: ['**'], commands: ['node verify.mjs'], acceptance: ['保留依据'] }, plan: [], evidence: [], budget: { maxCalls: 20, reserveCalls: 4, usedCalls: 1, developmentAvailable: 15 } };
  const workflowDefinition = { id: workflow.definitionId, name: workflow.name, projectId: project.id, version: 1, enabled: true, createdAt, updatedAt: createdAt };
  await page.addInitScript(() => sessionStorage.setItem('workbench-token', 'stage-fixture-token'));
  page.on('pageerror', error => errors.push(error.message));
  await page.route('**/workbench-config.json', route => route.fulfill({ json: { apiBaseUrl: '' } }));
  await page.route('**/api/**', async route => {
    const request = route.request(), url = new URL(request.url()), path = url.pathname.replace(/^\/chosen/, '');
    const send = (json: unknown) => route.fulfill({ json });
    if (path === '/api/state') return route.fulfill({ status: control.stateFailure ? 503 : 200, json: control.stateFailure ? { message: '核心暂不可达' } : {
      projects: [project, otherProject], tasks: [task], routes: [rootRoute], profiles: [], memories: [], agentDefinitions: [actor], system: { storageHealthy: true, version: 'stage-fixture' } } });
    if (request.method() === 'POST') {
      const body = request.postDataJSON(); writes.push({ path, body, token: request.headers().authorization || '' });
      if (path === '/api/stage-resources') {
        const value = { ...body, version: 1, enabled: true, scope, createdAt, updatedAt: createdAt };
        definitions.push(value);
        if (control.loseCreate) return route.abort('connectionreset');
        return send(control.createReplyId ? { ...value, id: control.createReplyId } : value);
      }
      if (path.endsWith('/enabled')) {
        if (control.toggleConflict) { definitions[0] = { ...definitions[0], version: 3 }; return route.fulfill({ status: 409, json: { message: '资源已有待申请或持有记录，或版本已变化' } }); }
        const id = path.split('/').at(-2), index = definitions.findIndex(item => item.id === id), old = definitions[index];
        definitions[index] = { ...old, enabled: body.enabled, version: old.version + (old.enabled === body.enabled ? 0 : 1) }; return send(definitions[index]);
      }
      if (path === '/api/workflows/readiness') {
        const identity = { ...rootRoute, model: rootRoute.model || '', provider: rootRoute.provider || '', baseUrl: rootRoute.baseUrl || '' };
        const result = control.readiness || { rootRoute: identity, extraRoutes: [], blockers: [], nodes: [{ id: 'inspect', title: '预约中的调查', inputs: ['goal'], rootInputs: ['goal'], blockers: [], route: identity,
          ...(withResource ? { resources: [binding()], resourceScope: 'WORKFLOW_NODE_ATTEMPT' as const } : {}) }] };
        if (control.holdReadiness) { control.holdReadiness = false; await new Promise<void>(resolve => { control.releaseReadiness = resolve; }); }
        await send(result).catch(() => {}); control.readinessReturned++; return;
      }
      if (path === '/api/workflows/validate') return send({ valid: true, errors: [], order: ['inspect'], dsl: body.dsl });
      return route.fulfill({ status: 409, json: { message: 'Unexpected write' } });
    }
    if (path === '/api/stage-resources') {
      reads.push(url.pathname + url.search); const result = structuredClone(control.registry || { protocolVersion: 1, scope, definitions });
      if (control.holdNext) { control.holdNext = false; await new Promise<void>(resolve => { control.release = resolve; }); }
      await send(result).catch(() => {}); control.returned++; return;
    }
    if (path === '/api/resources/external-waits') return send(emptyExternalWaits());
    if (path === '/api/resources/model-request-leases') return send(emptyModelRequestLeases());
    if (path === '/api/resources/shared-model-capacity') return send(emptySharedModelCapacity());
    if (path === '/api/resources') return send({ protocolVersion: 1, scope: 'LOCAL_LEASES_AND_TEAM_DEPENDENCIES', capturedAt: createdAt, capacities: { model: 2, tool: 2, process: 4 }, used: {},
      holders: { total: 0, items: [] }, waiters: { total: 0, items: [] }, dependencyWaits: { total: 0, items: [] }, blocked: { total: 0, items: [] }, rejectedCycles: { total: 0, items: [] },
      ...(control.diagnosticsAdmission !== undefined ? { admission: control.diagnosticsAdmission } : {}) });
    if (path === '/api/tasks/resource-task') return send(task);
    if (path === '/api/workflows') return send([workflowDefinition]);
    if (path === '/api/workflows/stage-workflow/versions') return send({ versions: [workflow], hasMore: false, next: 1 });
    if (path === '/api/workflows/stage-workflow/versions/1') return send(workflow);
    if (path === '/api/agent-definitions') return send([actor]);
    if (path.endsWith('/workflow-runs')) return send({ runs: [{ id: 'original-workflow-run', taskId: task.id, generation: 1, state: 'UNKNOWN', definitionVersion: 1, snapshotDigest,
      createdAt, baselineVersion: task.version, rootVersion: task.version, nodes: { inspect: { state: 'UNKNOWN', attempt: 1 } } }], hasMore: false, next: 1 });
    if (path.endsWith('/attempts')) return send({ attempts: [control.attempt], hasMore: false, next: 1 });
    if (path.endsWith('/workflow-proposals')) return send({ proposals: [], hasMore: false, next: 1 });
    if (path.endsWith('/workflow-generations') || path.endsWith('/mcp-operations')) return send([]);
    if (path.endsWith('/events')) return send({ events: [], cursor: 0, hasMore: false });
    if (path === '/api/mcp/task-tools') return send({ tools: [] });
    return send({});
  });
  return { definitions, writes, reads, errors, control, task, workflow };
}

async function openRegistry(page: Page) {
  await page.goto('/'); await expect(page.getByRole('button', { name: '本地核心已连接', exact: true })).toBeVisible();
  await page.getByRole('button', { name: '资源与设置', exact: true }).click(); await page.getByRole('button', { name: '资源与运行状态', exact: true }).click();
  const panel = page.getByRole('region', { name: 'Workflow 阶段资源登记', exact: true });
  await expect(panel.getByRole('heading', { name: '测试环境预约', exact: true })).toBeVisible(); return panel;
}

async function fillCreation(page: Page, name = '第二个逻辑预约') {
  const form = page.getByRole('form', { name: '登记阶段资源', exact: true });
  await form.getByLabel('资源名称', { exact: true }).fill(name); await form.getByLabel('资源说明', { exact: true }).fill('不提供外部访问权限');
  await form.getByLabel('预约容量', { exact: true }).fill('2'); await form.getByRole('checkbox', { name: project.name, exact: true }).check();
  return form;
}

for (const width of [1440, 430]) {
  test(`登记逻辑资源显示范围、稳定编号和原版本启停 ${width}px`, async ({ page }) => {
    await page.setViewportSize({ width, height: 1000 }); const state = await fixture(page), panel = await openRegistry(page);
    await expect(panel).toContainText('不取得数据库、端口或操作系统锁'); await expect(panel).toContainText('持续到输入准备');
    await expect(panel.getByText(resourceId, { exact: true })).toBeVisible();
    const form = await fillCreation(page); await form.getByRole('button', { name: '创建固定资源', exact: true }).click();
    const card = panel.getByRole('article', { name: '第二个逻辑预约', exact: true }); await expect(card).toBeVisible();
    const created = state.writes.find(item => item.path === '/api/stage-resources')!;
    expect(created.body).toEqual({ id: expect.stringMatching(/^[0-9a-f-]{36}$/), name: '第二个逻辑预约', description: '不提供外部访问权限', capacity: 2, projectIds: [project.id] });
    expect(created.token).toBe('Bearer stage-fixture-token');
    await card.getByRole('button', { name: '停用资源', exact: true }).click(); await expect(card).toContainText('已停用');
    expect(state.writes.at(-1)?.body).toEqual({ expectedVersion: 1, enabled: false });
    await card.getByRole('button', { name: '启用资源', exact: true }).click(); await expect(card).toContainText('v3');
    expect(state.writes.at(-1)?.body).toEqual({ expectedVersion: 2, enabled: true });
    expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true); expect(state.errors).toEqual([]);
  });
}

test('丢失创建回执后仅按原UUID查询，离开面板回来仍不再次创建', async ({ page }) => {
  const state = await fixture(page), panel = await openRegistry(page); state.control.loseCreate = true;
  const form = await fillCreation(page); await form.getByRole('button', { name: '创建固定资源', exact: true }).click();
  await expect(panel.getByRole('heading', { name: '原创建回执待核对', exact: true })).toBeVisible();
  const original = state.writes[0].body.id;
  await expect(form.getByRole('button', { name: '创建固定资源', exact: true })).toBeDisabled();
  await page.getByRole('button', { name: '运行器与模型', exact: true }).click(); await page.getByRole('button', { name: '资源与运行状态', exact: true }).click();
  await expect(panel.locator('[aria-label="原创建回执核对"]')).toContainText(original);
  await panel.getByRole('button', { name: '按原编号查询创建结果', exact: true }).click();
  await expect(panel.getByRole('heading', { name: '原创建回执待核对', exact: true })).toHaveCount(0);
  expect(state.writes.filter(item => item.path === '/api/stage-resources')).toHaveLength(1); expect(state.definitions.at(-1)?.id).toBe(original); expect(state.errors).toEqual([]);
});

test('错误编号回执保留原创建编号，同配置重连后仍只核对原请求', async ({ page }) => {
  const state = await fixture(page), panel = await openRegistry(page); state.control.createReplyId = '9ab24b69-d13b-4bc0-9c2e-a10000000099';
  const form = await fillCreation(page); await form.getByRole('button', { name: '创建固定资源', exact: true }).click();
  await expect(panel.getByRole('alert')).toContainText('原编号或内容不一致'); const original = state.writes[0].body.id;
  await page.getByRole('button', { name: '核心连接', exact: true }).click(); await page.getByLabel('本机核心地址', { exact: true }).fill('');
  await page.getByLabel('访问令牌', { exact: true }).fill('stage-fixture-token'); await page.getByRole('button', { name: '连接并验证', exact: true }).click();
  await expect(page.getByRole('dialog')).toBeHidden(); await expect(panel.locator('[aria-label="原创建回执核对"]')).toContainText(original);
  await expect(form.getByRole('button', { name: '创建固定资源', exact: true })).toBeDisabled();
  await panel.getByRole('button', { name: '按原编号查询创建结果', exact: true }).click();
  await expect(panel.locator('[aria-label="原创建回执核对"]')).toHaveCount(0); expect(state.writes.filter(item => item.path === '/api/stage-resources')).toHaveLength(1);
  expect(state.errors).toEqual([]);
});

test('启停冲突清除旧版本，手动刷新后才使用新CAS版本', async ({ page }) => {
  const state = await fixture(page), panel = await openRegistry(page); state.control.toggleConflict = true;
  await panel.getByRole('button', { name: '停用资源', exact: true }).click(); await expect(panel.getByRole('alert')).toContainText('未自动重试');
  await expect(panel.getByRole('article')).toHaveCount(0); expect(state.writes).toHaveLength(1);
  state.control.toggleConflict = false; await panel.getByRole('button', { name: '刷新资源清单', exact: true }).click();
  await expect(panel.getByText(/v3/)).toBeVisible(); await panel.getByRole('button', { name: '停用资源', exact: true }).click();
  expect(state.writes.at(-1)?.body).toEqual({ expectedVersion: 3, enabled: false }); expect(state.errors).toEqual([]);
});

for (const [name, modify] of [
  ['协议版本', (value: any) => { value.protocolVersion = 2; }],
  ['跨核心范围', (value: any) => { value.scope = 'GLOBAL_EXTERNAL_LOCKS'; }],
  ['重复编号', (value: any) => { value.definitions.push(value.definitions[0]); }],
  ['非法容量', (value: any) => { value.definitions[0].capacity = 65; }],
  ['任意RM键', (value: any) => { value.definitions[0].id = 'model'; }],
] as const) {
  test(`资源登记拒绝${name}异常清单`, async ({ page }) => {
    const state = await fixture(page); const invalid = { protocolVersion: 1, scope, definitions: [definition()] }; modify(invalid); state.control.registry = invalid;
    await page.goto('/'); await page.getByRole('button', { name: '资源与设置', exact: true }).click(); await page.getByRole('button', { name: '资源与运行状态', exact: true }).click();
    const panel = page.getByRole('region', { name: 'Workflow 阶段资源登记', exact: true }); await expect(panel.getByRole('alert')).toContainText('无效');
    await expect(panel.getByRole('form')).toHaveCount(0); expect(state.writes).toEqual([]); expect(state.errors).toEqual([]);
  });
}

test('页面暂停及切换连接后丢弃旧资源读取', async ({ page }) => {
  const state = await fixture(page), panel = await openRegistry(page); state.control.holdNext = true;
  await panel.getByRole('button', { name: '刷新资源清单', exact: true }).click(); await expect.poll(() => state.reads.length).toBe(2);
  await page.evaluate(() => window.dispatchEvent(new PageTransitionEvent('pagehide', { persisted: true })));
  state.control.release(); await expect.poll(() => state.control.returned).toBe(2); await expect(panel.getByRole('article')).toHaveCount(0);
  await panel.getByRole('button', { name: '刷新资源清单', exact: true }).click(); await expect(panel.getByRole('article')).toHaveCount(1);
  state.control.holdNext = true; await panel.getByRole('button', { name: '刷新资源清单', exact: true }).click(); await expect.poll(() => state.reads.length).toBe(4);
  await page.getByRole('button', { name: '核心连接', exact: true }).click(); await page.getByLabel('本机核心地址', { exact: true }).fill('/chosen');
  await page.getByLabel('访问令牌', { exact: true }).fill('chosen-stage-token'); await page.getByRole('button', { name: '连接并验证', exact: true }).click();
  await expect.poll(() => state.reads.some(path => path.startsWith('/chosen/'))).toBe(true);
  state.control.release(); await expect(panel.getByRole('article')).toHaveCount(1); expect(state.errors).toEqual([]);
});

async function openTaskResources(page: Page) {
  await page.goto('/'); await page.getByRole('button', { name: '研发任务', exact: true }).click(); await page.getByRole('button', { name: /^原资源流程任务 预约项目 · resource$/ }).click();
  await page.getByRole('button', { name: '流程协作', exact: true }).click(); await page.locator('summary').filter({ hasText: '预约中的调查 · 第 1 次' }).click();
}

test('原节点展示UNKNOWN预约和固定绑定，不提供释放入口', async ({ page }) => {
  const state = await fixture(page); await openTaskResources(page); const records = page.getByRole('region', { name: '原节点资源预约', exact: true });
  await expect(records).toContainText('原预约待核对'); await expect(records).toContainText('original-task-execution');
  await records.getByText('原 RM 租约与申请', { exact: true }).click(); await expect(records).toContainText('original-resource-lease');
  await expect(records).toContainText('不能证明外部动作结束'); expect(await records.getByRole('button').count()).toBe(0);
  await page.getByText('实际节点授权与路由', { exact: true }).click(); await expect(page.getByRole('region', { name: '节点固定资源绑定', exact: true })).toHaveCount(2);
  expect(state.errors).toEqual([]);
});

test('从未授予的原节点预约显示结算事实，不制造原租约', async ({ page }) => {
  const state = await fixture(page), record = state.control.attempt.workflowResourceLeases![0];
  record.state = 'RELEASED'; record.neverGranted = true; record.releasedAt = createdAt; record.reason = '等待预约时取消'; delete record.lease; delete record.grantedAt;
  state.control.attempt.state = 'CANCELLED'; await openTaskResources(page);
  const records = page.getByRole('region', { name: '原节点资源预约', exact: true });
  await expect(records).toContainText('从未授予，无原持有租约'); await expect(records).toContainText('不代表远端供应商停止计费');
  await expect(records.getByText('原 RM 租约与申请', { exact: true })).toHaveCount(0); expect(await records.getByRole('button').count()).toBe(0); expect(state.errors).toEqual([]);
});

for (const [name, modify] of [
  ['其他尝试', (value: WorkflowResourceLease) => { value.workflowNodeAttemptId = 'another-attempt'; }],
  ['其他主体', (value: WorkflowResourceLease) => { value.lease!.owner.agentRunId = 'another-run'; }],
  ['伪造数量', (value: WorkflowResourceLease) => { value.lease!.resources[`declared:${resourceId}`] = 2; }],
  ['已有操作主体', (value: WorkflowResourceLease) => { value.lease!.owner.operationId = 'later-operation'; }],
  ['未知协议', (value: any) => { value.protocolVersion = 2; }],
  ['错误生命周期', (value: any) => { value.scope = 'PER_MODEL_REQUEST'; }],
] as const) {
  test(`节点预约拒绝${name}来源`, async ({ page }) => {
    const state = await fixture(page); modify(state.control.attempt.workflowResourceLeases![0]); await openTaskResources(page);
    await expect(page.getByRole('alert').filter({ hasText: /来源不一致|执行主体不一致/ })).toBeVisible();
    await expect(page.getByRole('region', { name: '原节点资源预约', exact: true })).toHaveCount(0); expect(state.errors).toEqual([]);
  });
}

test('无资源的旧固定流程与节点仍可查看，不显示伪造预约', async ({ page }) => {
  const state = await fixture(page, false); await openTaskResources(page);
  await expect(page.getByText('声明资源编号', { exact: true })).toHaveCount(0); await expect(page.getByRole('region', { name: '原节点资源预约', exact: true })).toHaveCount(0);
  expect(state.errors).toEqual([]);
});

test('Workflow JSON编辑保留可选资源声明并送入原校验入口', async ({ page }) => {
  const state = await fixture(page); await page.goto('/'); await page.getByRole('button', { name: '资源与设置', exact: true }).click();
  await page.getByRole('button', { name: '流程模板', exact: true }).click(); await page.getByRole('button', { name: '新建流程', exact: true }).click();
  const dialog = page.getByRole('dialog', { name: '新建流程', exact: true }); await dialog.getByLabel('流程名称', { exact: true }).fill('显式资源流程');
  await dialog.getByLabel('流程归属', { exact: true }).selectOption(project.id); await dialog.getByLabel('流程 DSL（JSON）', { exact: true }).fill(JSON.stringify(dsl()));
  await dialog.getByRole('button', { name: '校验流程', exact: true }).click(); await expect(dialog.getByText('声明资源编号', { exact: true })).toBeVisible();
  expect(state.writes.at(-1)?.body.dsl.nodes[0].resources).toEqual([resourceId]); await expect(dialog).toContainText('不可与 delegate 或 mcp'); expect(state.errors).toEqual([]);
});

test('Workflow执行检查展示固定资源生命周期且预览不创建预约', async ({ page }) => {
  const state = await fixture(page), dialog = await openReadiness(page);
  const resource = dialog.getByRole('region', { name: '节点固定资源绑定', exact: true }); await expect(resource).toContainText('测试环境预约');
  await expect(resource).toContainText('全节点尝试预约'); await expect(resource).toContainText(project.id);
  expect(state.writes.every(item => item.path === '/api/workflows/readiness')).toBe(true); expect(state.errors).toEqual([]);
});

async function openReadiness(page: Page) {
  await page.goto('/'); await page.getByRole('button', { name: '新建任务', exact: true }).click();
  const dialog = page.getByRole('dialog', { name: '创建研发任务', exact: true }); await dialog.getByRole('checkbox', { name: /使用版本化流程/ }).check();
  await dialog.getByLabel('流程定义', { exact: true }).selectOption('stage-workflow'); return dialog;
}

for (const [name, modify] of [
  ['遗漏资源绑定', (value: WorkflowReadiness) => { value.nodes[0].resources = []; }],
  ['其他项目', (value: WorkflowReadiness) => { value.nodes[0].resources![0].projectIds = [otherProject.id]; }],
  ['错误生命周期', (value: any) => { value.nodes[0].resourceScope = 'MODEL_REQUEST'; }],
] as const) {
  test(`资源执行检查拒绝${name}回执`, async ({ page }) => {
    const state = await fixture(page), result = readiness(); modify(result); state.control.readiness = result;
    const dialog = await openReadiness(page); await expect(dialog.getByRole('alert')).toContainText(/资源绑定|生命周期/);
    await expect(dialog.getByRole('button', { name: '生成任务计划', exact: true })).toBeDisabled();
    await expect(dialog.getByRole('region', { name: '节点固定资源绑定', exact: true })).toHaveCount(0); expect(state.errors).toEqual([]);
  });
}

test('资源失效的执行检查保留原阻塞原因，不当作已绑定资源', async ({ page }) => {
  const state = await fixture(page), result = readiness(); result.nodes[0].resources = []; result.nodes[0].blockers = ['阶段资源已停用']; state.control.readiness = result;
  const dialog = await openReadiness(page); await expect(dialog.getByRole('alert')).toContainText('阶段资源已停用');
  await expect(dialog.getByRole('button', { name: '生成任务计划', exact: true })).toBeDisabled();
  await expect(dialog.getByRole('region', { name: '节点固定资源绑定', exact: true })).toHaveCount(0); expect(state.errors).toEqual([]);
});

test('页面暂停后的迟到资源检查不能恢复已确认选择', async ({ page }) => {
  const state = await fixture(page); state.control.holdReadiness = true; const dialog = await openReadiness(page);
  await expect.poll(() => state.writes.filter(item => item.path === '/api/workflows/readiness').length).toBe(1);
  await page.evaluate(() => window.dispatchEvent(new PageTransitionEvent('pagehide', { persisted: true })));
  state.control.releaseReadiness(); await expect.poll(() => state.control.readinessReturned).toBe(1);
  await expect(dialog.getByRole('button', { name: '生成任务计划', exact: true })).toBeDisabled();
  await expect(dialog.getByRole('region', { name: '节点固定资源绑定', exact: true })).toHaveCount(0); expect(state.errors).toEqual([]);
});

test('恢复原预约失败时显示新申请阻塞原因，不把空清单当作健康事实', async ({ page }) => {
  const state = await fixture(page); state.control.diagnosticsAdmission = { blocked: true, reason: '原租约恢复来源不一致' }; await openRegistry(page);
  const panel = page.getByRole('region', { name: '资源持有与等待', exact: true }); await expect(panel.getByRole('alert')).toContainText('新资源申请已阻塞：原租约恢复来源不一致');
  await expect(panel.getByRole('alert')).toContainText('不能证明原持有记录已清空'); expect(await panel.getByRole('button').count()).toBe(1); expect(state.errors).toEqual([]);
});

test('异常恢复准入字段不显示为有效资源快照', async ({ page }) => {
  const state = await fixture(page); state.control.diagnosticsAdmission = { blocked: 'false', reason: '错误类型' }; await openRegistry(page);
  const panel = page.getByRole('region', { name: '资源持有与等待', exact: true }); await expect(panel.getByRole('alert')).toContainText('资源诊断回执无效');
  await expect(panel.getByRole('region', { name: '已持有租约', exact: true })).toHaveCount(0); expect(state.errors).toEqual([]);
});
