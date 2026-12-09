import { expect } from '@playwright/test';
import type { Page } from '@playwright/test';
import { emptyExternalWaits } from './external-waits-fixture';
import { originalModelRequestLeases } from './model-request-leases-fixture';
import { emptySharedModelCapacity } from './shared-model-capacity-fixture';

export async function modelRequestLeasesBrowserFixture(page: Page) {
  const project = { id: 'model-project', name: '原模型预约项目', path: 'D:/Projects/model-fixture' };
  const runner = { id: 'original-route-0', name: '原请求路由', engine: 'API', version: 3, model: 'fixture', enabled: true };
  const task = { id: 'model-task', projectId: project.id, title: '保留原模型调用的任务', goal: '逐请求核对原始身份', mode: 'LEAD', state: 'UNKNOWN', routeId: runner.id,
    routeSnapshot: runner, workspace: 'D:/Projects/原任务现场', contract: { scope: ['src'], acceptance: ['保留原始请求'], commands: ['node verify.mjs'] },
    budget: { maxCalls: 20, reserveCalls: 3, usedCalls: 2 }, plan: [], evidence: [] };
  const control = { global: originalModelRequestLeases() as unknown, task: originalModelRequestLeases(task.id, 2) as unknown, globalStatus: 200, taskStatus: 200, postStatus: 200,
    taskDetailStatus: 200,
    rawGlobal: false, stateFailure: false, holdGlobal: false, holdTask: false, releaseGlobal: () => {}, releaseTask: () => {}, globalReturned: 0, taskReturned: 0 };
  const requests: { path: string; method: string; token: string; body?: unknown }[] = [], posts: any[] = [], errors: string[] = [];
  await page.addInitScript(() => sessionStorage.setItem('workbench-token', 'model-request-fixture-token'));
  page.on('pageerror', error => errors.push(error.message));
  await page.route('**/workbench-config.json', route => route.fulfill({ json: { apiBaseUrl: '' } }));
  await page.route('**/api/**', async route => {
    const request = route.request(), url = new URL(request.url()), path = url.pathname.slice(url.pathname.indexOf('/api'));
    if (path === '/api/state') return route.fulfill({ status: control.stateFailure ? 503 : 200, json: control.stateFailure ? { message: '核心当前不可达' } : { projects: [project], tasks: [task], routes: [runner], profiles: [], memories: [], system: { storageHealthy: true, version: 'model-request-fixture' } } });
    if (path === '/api/resources/model-request-leases' || path === '/api/tasks/model-task/model-request-leases') {
      requests.push({ path: url.pathname + url.search, method: request.method(), token: request.headers().authorization || '' });
      const global = path === '/api/resources/model-request-leases', value = structuredClone(global ? control.global : control.task), status = global ? control.globalStatus : control.taskStatus, raw = global && control.rawGlobal;
      if (global && control.holdGlobal) { control.holdGlobal = false; await new Promise<void>(resolve => { control.releaseGlobal = resolve; }); }
      if (!global && control.holdTask) { control.holdTask = false; await new Promise<void>(resolve => { control.releaseTask = resolve; }); }
      if (raw) await route.fulfill({ status, contentType: 'application/json', body: '{"protocolVersion":' }).catch(() => {});
      else await route.fulfill({ status, json: status === 200 ? value : { message: '原模型预约当前不可读' } }).catch(() => {});
      if (global) control.globalReturned++; else control.taskReturned++;
      return;
    }
    if (path === '/api/tasks/model-task/reconcile' && request.method() === 'POST') {
      const body = request.postDataJSON(); posts.push(body); requests.push({ path: url.pathname, method: request.method(), token: request.headers().authorization || '', body });
      if (control.postStatus !== 200) return route.fulfill({ status: control.postStatus, json: { message: '原预约版本已变化' } });
      task.state = 'PAUSED'; return route.fulfill({ json: task });
    }
    if (path === '/api/resources') return route.fulfill({ json: { protocolVersion: 1, scope: 'LOCAL_LEASES_AND_TEAM_DEPENDENCIES', capturedAt: '2026-12-05T12:00:00Z', capacities: { model: 2, tool: 2, process: 4 }, used: {},
      holders: { total: 0, items: [] }, waiters: { total: 0, items: [] }, dependencyWaits: { total: 0, items: [] }, blocked: { total: 0, items: [] }, rejectedCycles: { total: 0, items: [] } } });
    if (path === '/api/resources/external-waits') return route.fulfill({ json: emptyExternalWaits() });
    if (path === '/api/resources/shared-model-capacity') return route.fulfill({ json: emptySharedModelCapacity() });
    if (path === '/api/stage-resources') return route.fulfill({ json: { protocolVersion: 1, scope: 'LOCAL_CORE_LOGICAL_RESERVATIONS', definitions: [] } });
    if (path === '/api/tasks/model-task') return route.fulfill({ status: control.taskDetailStatus, json: control.taskDetailStatus === 200 ? task : { message: '任务状态当前不可读' } });
    if (path === '/api/tasks/model-task/model-requests') return route.fulfill({ json: { requests: [{ id: 'original-model-request-0', modelRequestLeaseId: 'original-remote-lease-0', taskId: task.id, agentRunId: 'original-run-0', stage: 'IMPLEMENT', sequence: 1, attempt: 1, engine: 'API', state: 'UNKNOWN', unit: 'API_REQUEST', createdAt: '2026-12-05T10:00:00Z', remoteOutcome: 'UNKNOWN' }], cursor: 1, hasMore: false } });
    if (path.endsWith('/events')) return route.fulfill({ json: { events: [], cursor: 0, hasMore: false } });
    if (path.endsWith('/mcp-operations')) return route.fulfill({ json: [] });
    return route.fulfill({ json: {} });
  });
  return { control, requests, posts, task, errors, globalRequests: () => requests.filter(item => item.path.includes('/resources/model-request-leases')), taskReads: () => requests.filter(item => item.path.includes('/tasks/model-task/model-request-leases')) };
}

export async function openModelDiagnostics(page: Page) {
  await page.goto('/'); await expect(page.getByRole('button', { name: '本地核心已连接', exact: true })).toBeVisible();
  await page.getByRole('button', { name: '资源与设置', exact: true }).click();
  await page.getByRole('button', { name: '资源与运行状态', exact: true }).click();
  const panel = page.getByRole('region', { name: '资源持有与等待', exact: true });
  return { panel, models: panel.getByRole('region', { name: '未决模型调用', exact: true }), refresh: panel.getByRole('button', { name: '刷新资源快照', exact: true }) };
}

export async function openModelTaskReconciliation(page: Page) {
  await page.goto('/'); await expect(page.getByRole('button', { name: '本地核心已连接', exact: true })).toBeVisible();
  await page.getByRole('button', { name: '研发任务', exact: true }).click();
  await page.getByRole('button', { name: '保留原模型调用的任务' }).click();
  await page.getByRole('button', { name: '核对未知操作', exact: true }).click();
  return page.getByRole('dialog', { name: '核对结果未知的操作', exact: true });
}

export async function confirmAllModelTaskRequests(page: Page, count = 2) {
  const dialog = page.getByRole('dialog', { name: '核对结果未知的操作', exact: true });
  for (let index = 0; index < count; index++) {
    await dialog.getByRole('checkbox', { name: new RegExp(`我已逐项核对原模型请求 original-model-request-${index}、租约 original-remote-lease-${index}、版本`) }).check();
    await dialog.getByLabel(`请求核对依据 · original-remote-lease-${index}`, { exact: true }).fill(`原请求 ${index} 的远端结果及副作用已经人工检查，记录原始依据。`);
  }
  await dialog.getByLabel('我已确认相关执行与子进程停止').check();
  await dialog.getByLabel('我已核对未确认操作的实际副作用').check();
  await dialog.getByLabel('核对依据', { exact: true }).fill('已核对原任务的进程树、工作目录与外部操作。');
}
