import { expect, test } from '@playwright/test';
import type { Page } from '@playwright/test';
import { emptyModelRequestLeases } from './model-request-leases-fixture';
import { emptySharedModelCapacity } from './shared-model-capacity-fixture';

test('运行时配置切换同源 API 前缀，凭据不进入公开配置', async ({ page }) => {
  const requests: { url: string; authorization?: string }[] = [];
  await page.addInitScript(() => sessionStorage.setItem('workbench-token', 'runtime-session-fixture'));
  await page.route('**/workbench-config.json', route => route.fulfill({ json: { apiBaseUrl: '/service' } }));
  await page.route('**/api/state', route => {
    requests.push({ url: new URL(route.request().url()).pathname, authorization: route.request().headers().authorization });
    return route.fulfill({ json: { projects: [], tasks: [], routes: [], profiles: [], memories: [], system: {} } });
  });
  await page.goto('/');
  await expect(page.getByText('还没有研发任务')).toBeVisible();
  await page.getByRole('button', { name: '资源与设置', exact: true }).click();
  await page.getByRole('button', { name: '核心连接', exact: true }).click();
  await expect(page.getByLabel('本机核心地址', { exact: true })).toHaveValue('/service');
  await page.getByLabel('访问令牌', { exact: true }).fill('runtime-session-fixture');
  await page.getByRole('button', { name: '连接并验证', exact: true }).click();
  await expect(page.getByRole('dialog')).toBeHidden();
  await expect.poll(() => requests.at(-1)).toEqual({ url: '/service/api/state', authorization: 'Bearer runtime-session-fixture' });
});

test('运行时配置含凭据或外部地址时停止连接', async ({ page }) => {
  let apiRequests = 0;
  await page.route('**/api/**', route => { apiRequests++; return route.abort(); });
  await page.route('**/workbench-config.json', route => route.fulfill({ json: { apiBaseUrl: '', token: 'must-not-be-public' } }));
  await page.goto('/');
  await expect(page.getByText('运行时配置仅允许 apiBaseUrl，不能包含令牌或凭据。')).toBeVisible();
  expect(apiRequests).toBe(0);
  await page.route('**/workbench-config.json', route => route.fulfill({ json: { apiBaseUrl: 'https://other.example' } }));
  await page.reload();
  await expect(page.getByText('核心地址必须是本机回环地址或同源代理路径。')).toBeVisible();
  expect(apiRequests).toBe(0);
});

const project = { id: 'project-fixture', name: '交互验证项目', path: 'D:\\fixtures\\trusted-project', branch: 'main', head: '1234567890abcdef', fileCount: 12, files: [], modules: ['src', 'tests'], indexedAt: '2026-11-05T14:00:00Z' };
const runner = { id: 'route-fixture', name: '测试路由', engine: 'API', model: 'test-model', provider: 'fixture', baseUrl: 'http://127.0.0.1:9999/v1', enabled: true };
const cliRunner = { id: 'cli-route-fixture', name: '测试 CLI', engine: 'CODEX', model: '', enabled: true };

const orderedEdits = [{ tool: 'read_file', path: 'docs/规则.md' }, { tool: 'read_file', path: 'src/service.ts' }, { tool: 'write_file', path: 'src/service.ts' }];

async function fixture(page: Page, taskState = '', reviewFiles?: string[], withEdits = false) {
  const task = { id: 'task-fixture', projectId: project.id, title: '验证恢复流程', goal: '仅用于前端协议测试，不执行模型', mode: 'PIPELINE', state: taskState, acceptedAt: taskState === 'COMPLETED' ? '2026-12-28T07:00:00Z' : undefined, contract: { scope: ['src'], acceptance: ['验证行为正确'], commands: ['npm test'] }, budget: { maxCalls: 24, reserveCalls: 4, usedCalls: 2 }, routeId: runner.id, plan: [{ id: 'implement', title: '实现', role: 'developer', state: 'COMPLETED' }], workspace: 'D:\\fixtures\\isolated-workspace' };
  const receipts = orderedEdits.map((item, index) => ({ ...item, step: index + 1, modelRequestId: 'req-' + index,
    fileOperationId: 'file-action-' + index, toolCallId: 'tool-' + index, receiptDigest: 'f'.repeat(64) }));
  const writer = { kind: 'AGENT', status: 'PASSED', exitCode: 0, version: 'code-version-fixture' };
  const evidence = withEdits ? [
    { ...writer, id: 'writer-1', stage: 'implement', editStepReceipts: receipts },
    { ...writer, id: 'writer-2', stage: 'repair-1', editStepReceipts: [...receipts].reverse() },
  ] : [];
  const details = { ...task, contract: { ...task.contract, reviewFiles, editSteps: withEdits ? orderedEdits : undefined }, evidence: [...evidence, { id: 'evidence-fixture', command: 'npm test', kind: 'VERIFICATION', exitCode: 0, status: 'PASSED', output: 'Fixture result: one check', version: 'code-version-fixture' }], context: [{ kind: 'RULE', content: '独立的固定上下文', source: 'fixture' }] };
  const actions: { action: string; body: any }[] = [];
  const projects = [project];
  const tasks = taskState ? [task] : [];
  await page.route('**/api/**', async route => {
    const url = new URL(route.request().url());
    const path = url.pathname.replace('/api', '');
    if (path.endsWith('/agent-runs')) return route.fulfill({ json: { runs: [], cursor: 0, hasMore: false } });
    if (path.endsWith('/model-requests')) return route.fulfill({ json: { requests: [], cursor: 0, hasMore: false } });
    if (path.endsWith('/model-request-leases')) return route.fulfill({ json: emptyModelRequestLeases(path === '/resources/model-request-leases' ? '' : 'task-fixture') });
    if (path === '/resources/shared-model-capacity') return route.fulfill({ json: emptySharedModelCapacity() });
    if (path === '/state') return route.fulfill({ json: { projects, tasks, routes: [runner, cliRunner], memories: [], profiles: [], system: { modelCapacity: 2, activeModels: 0, version: 'ui-test', storageHealthy: true } } });
    if (path === '/mcp/task-tools') return route.fulfill({ json: { tools: [{ serverId: 'mcp-fixture', serverName: '测试服务', name: 'write_note', description: '写入笔记', configVersion: 3, definitionVersion: 'fixture-def', inputSchema: { type: 'object' }, available: true }] } });
    if (path.endsWith('/mcp-operations')) return route.fulfill({ json: [] });
    if (path === '/tasks/task-fixture' && route.request().method() === 'GET') return route.fulfill({ json: details });
    if (path.endsWith('/events')) return route.fulfill({ json: { events: [], cursor: 0, hasMore: false } });
    if (route.request().method() === 'POST') {
      actions.push({ action: path, body: route.request().postDataJSON() });
      if (path.endsWith('/reconcile')) { task.state = 'PAUSED'; details.state = 'PAUSED'; }
      return route.fulfill({ json: path === '/tasks' ? { ...task, ...route.request().postDataJSON(), state: 'DRAFT' } : details });
    }
    return route.fulfill({ json: {} });
  });
  return { actions, task, tasks, projects, details };
}

const partialNotes = {
  confirmedFacts: '已复现四公里计价偏差',
  failedAttempts: '修改条件后重新运行，差额仍在',
  openIssues: '起算点需要业务确认',
  artifacts: '本地测试结果与 <em>未验收补丁</em>',
  resumeConditions: '取得样例后复测四、五公里',
};

const deliveryLabels = ['已确认事实', '失败尝试', '未解决问题', '现有成果', '恢复条件'];

async function changedChecks(page: Page, approved: boolean) {
  const { task, details, actions } = await fixture(page, approved ? 'AWAITING_ACCEPTANCE' : 'WAITING_INPUT');
  const identity = { taskExecutionId: 'execution', dispatchActionId: 'dispatch', workspaceWriteLeaseId: 'lease' };
  const baselineVersion = '1'.repeat(64), version = '2'.repeat(64);
  const file = {
    path: 'qa/中文 目录/' + 'x'.repeat(90) + '.spec.ts', beforeExists: true, afterExists: true,
    beforeExecutable: false, afterExecutable: false, beforeSha256: 'a'.repeat(64), afterSha256: 'b'.repeat(64),
    reasons: ['COMMAND', 'TEST', 'ASSERTION'], textCompared: true, removedAssertions: approved ? 0 : 1, addedAssertions: approved ? 1 : 0,
  };
  const changes = { schemaVersion: 1, baselineCheckpointId: 'initial', reviewCheckpointId: 'reviewed', baselineVersion, version,
    unscannedFiles: 0, files: [file] };
  const decision = { path: file.path, preserved: true, reason: '原有里程断言仍在', evidence: '新增 <em>五公里</em> 期望值' };
  const output = JSON.stringify({ approved: true, issues: [], ...(approved ? { checkReviews: [decision] } : {}) });
  const review = { id: 'review', kind: 'REVIEW', stage: 'review', status: 'PASSED', exitCode: 0, independent: true, output,
    ...identity, inputVersion: version, version, resultVersion: version, verificationChanges: changes };
  Object.assign(task, identity, { version });
  const summary = { version, output, status: approved ? 'APPROVED' : 'CHANGES_REQUESTED' };
  const evidence = [review];
  Object.assign(details, task, { verificationBaselineCheckpointId: 'initial', baselineVersion, evidence, review: summary });
  async function open() {
    await page.goto('/');
    await page.getByRole('button', { name: new RegExp(task.title) }).click();
    await page.getByRole('button', { name: /验证与审查/ }).click();
    return page.getByRole('region', { name: '验收检查变更' });
  }
  return { open, review, file, changes, actions, summary, evidence };
}

for (const width of [1440, 430]) {
  for (const approved of [false, true]) {
    test('验收检查变更显示' + (approved ? '逐文件依据 ' : '缺少依据的提醒 ') + width + 'px', async ({ page }) => {
      await page.setViewportSize({ width, height: 860 });
      const { open, file, actions } = await changedChecks(page, approved);
      const panel = await open();
      await expect(panel).toContainText(file.path);
      await expect(panel).toContainText('必要命令');
      await expect(panel).toContainText('测试文件');
      await expect(panel).toContainText(approved ? '新增 1 行断言' : '移除 1 行断言');
      await expect(panel).toContainText(approved ? '原有里程断言仍在' : '尚未逐文件确认');
      if (approved) {
        await expect(panel).toContainText('新增 <em>五公里</em> 期望值');
        await expect(panel.locator('em')).toHaveCount(0);
      }
      expect(await panel.evaluate(element => element.scrollWidth <= element.clientWidth)).toBe(true);
      expect(actions).toEqual([]);
    });
  }
}

for (const broken of ['执行编号', '独立审查', '文件版本', '基线检查点', '重复路径', '摘要缺失', '未知类型', '不一致的断言数', '重复审查编号', '未比对文件数']) {
  test('验收检查变更拒绝错误的' + broken, async ({ page }) => {
    const { open, review, changes, file, evidence } = await changedChecks(page, true);
    if (broken === '执行编号') review.taskExecutionId = 'previous';
    if (broken === '独立审查') review.independent = false;
    if (broken === '文件版本') changes.version = '3'.repeat(64);
    if (broken === '基线检查点') changes.baselineCheckpointId = 'other';
    if (broken === '重复路径') changes.files.push(file);
    if (broken === '摘要缺失') file.beforeSha256 = '';
    if (broken === '未知类型') file.reasons.push('OTHER');
    if (broken === '不一致的断言数') file.addedAssertions = -1;
    if (broken === '重复审查编号') evidence.push({ ...review });
    if (broken === '未比对文件数') Object.assign(file, { textCompared: false, reasons: ['TEST'], addedAssertions: undefined, removedAssertions: undefined });
    const panel = await open();
    await expect(panel).toContainText('请核对原始审查证据');
    await expect(panel).not.toContainText(file.path);
  });
}

for (const problem of ['决定字段多余', '答复包含阻断意见']) {
  test('验收检查变更隐藏不一致的逐文件结论 ' + problem, async ({ page }) => {
    const { open, review, summary } = await changedChecks(page, true);
    const response = JSON.parse(review.output);
    if (problem === '决定字段多余') response.checkReviews[0].waived = true;
    if (problem === '答复包含阻断意见') response.issues.push({ severity: 'blocking', title: '缺少检查', evidence: 'verify' });
    review.output = JSON.stringify(response);
    summary.output = review.output;
    const panel = await open();
    await expect(panel).toContainText('尚未逐文件确认');
    await expect(panel).not.toContainText('原有里程断言仍在');
  });
}

test('验收检查变更区分收到答复与批准结论', async ({ page }) => {
  const { open } = await changedChecks(page, false);
  await open();
  await expect(page.locator('.evidence-toggle')).toContainText('已答复');
  await expect(page.locator('.evidence-toggle')).not.toContainText('通过');
});

async function replanFixture(page: Page, trigger = 'verify') {
  const { actions, task, details } = await fixture(page, 'WAITING_INPUT');
  const version = 'version-2';
  const taskExecutionId = 'current-attempt';
  const review = trigger === 'review';
  const ids = ['failed-1', 'failed-2', 'failed-3'];
  const evidence = ids.map(id => ({
    id, taskExecutionId, version, resultVersion: version, stage: trigger,
    dispatchActionId: 'current-dispatch', workspaceWriteLeaseId: 'current-workspace',
    environment: review ? undefined : { os: 'Windows 11', java: '21', workspace: task.workspace },
    independent: review, inputVersion: review ? version : undefined,
    kind: review ? 'REVIEW' : 'VERIFICATION', command: review ? '' : 'npm test',
    status: review ? 'PASSED' : 'FAILED', exitCode: review ? 0 : 1,
    output: review ? '{"approved":false,"issues":[]}' : 'expected 12, got 14',
  }));
  const proposal = {
    schemaVersion: 1, taskId: task.id, taskExecutionId, version, trigger, failureEvidenceIds: ids,
    createdAt: '2026-12-28T10:00:00Z', steps: ['对照原始结果', '核实四公里的计价条件', '取得新证据后再验证'],
  };
  Object.assign(task, { taskExecutionId, version, repairRounds: 2, dispatchActionId: 'current-dispatch', workspaceWriteLeaseId: 'current-workspace' });
  Object.assign(details, task, { evidence, repairReplan: proposal });
  return { task, details, proposal, evidence, actions };
}

for (const width of [1440, 430]) {
  test('重新规划显示三个原始失败并可定位第二轮证据 ' + width + 'px', async ({ page }) => {
    await page.setViewportSize({ width, height: 840 });
    const { task, actions } = await replanFixture(page);
    await page.goto('/');
    await page.getByRole('button', { name: new RegExp(task.title) }).click();
    const plan = page.getByRole('region', { name: '重新规划' });
    await expect(plan).toContainText('必要验证');
    await expect(plan).toContainText('npm test');
    await expect(plan.getByRole('listitem')).toHaveCount(3);
    await expect(plan).toContainText('核实四公里的计价条件');
    await expect(plan.getByRole('button')).toHaveCount(3);
    expect(await plan.evaluate(element => element.scrollWidth <= element.clientWidth)).toBe(true);
    await plan.getByRole('button', { name: '第 2 次' }).click();
    await expect(page.locator('.evidence-card').nth(1)).toBeFocused();
    await expect(page.locator('.evidence-card.expanded')).toHaveCount(1);
    await expect(page.locator('.evidence-card.expanded')).toContainText('expected 12, got 14');
    expect(actions).toEqual([]);
  });
}

for (const [trigger, change, name] of [
  ['verify', { dispatchActionId: 'other' }, '派发动作不同'],
  ['verify', { workspaceWriteLeaseId: 'other' }, '工作区租约不同'],
  ['verify', { environment: { java: '17' } }, '验证环境不同'],
  ['review', { independent: false }, '缺少独立审查'],
  ['review', { inputVersion: 'other-version' }, '审查输入版本不同'],
  ['review', { handoffRestricted: true }, '证据已限制交接'],
] as const) {
  test('重新规划拒绝' + name + '的记录', async ({ page }) => {
    const { task, evidence, actions } = await replanFixture(page, trigger);
    Object.assign(evidence[1], change);
    await page.goto('/');
    await page.getByRole('button', { name: new RegExp(task.title) }).click();
    const plan = page.getByRole('region', { name: '重新规划' });
    await expect(plan).toContainText('请核对原始证据');
    await expect(plan.getByRole('button')).toHaveCount(0);
    expect(actions).toEqual([]);
  });
}

test('重新规划只展示历史审查记录，拒绝其他轮次的证据', async ({ page }) => {
  const { task, details, evidence, actions } = await replanFixture(page, 'review');
  Object.assign(task, { taskExecutionId: 'next-attempt' });
  Object.assign(details, task);
  await page.goto('/');
  await page.getByRole('button', { name: new RegExp(task.title) }).click();
  const plan = page.getByRole('region', { name: '重新规划' });
  await expect(plan).toContainText('历史记录');
  await expect(plan).toContainText('独立审查');
  await expect(plan.getByRole('button')).toHaveCount(3);
  evidence[1].taskExecutionId = 'next-attempt';
  await expect(plan).toContainText('请核对原始证据');
  await expect(plan.getByRole('button')).toHaveCount(0);
  await expect(plan).not.toContainText('核实四公里的计价条件');
  expect(actions).toEqual([]);
});

for (const width of [1440, 430]) {
  test('需求失效时建议停止投入，保留草稿和恢复条件 ' + width + 'px', async ({ page }) => {
    await page.setViewportSize({ width, height: 840 });
    const { actions, task, details } = await fixture(page, 'DRAFT');
    const snapshot = { blockedDeliveryProtocolVersion: 1, updatedAt: '2026-12-28T11:22:35Z', version: '', taskExecutionId: '' };
    Object.assign(task, snapshot);
    Object.assign(details, snapshot);
    await page.route('**/api/tasks/task-fixture/blocked-delivery', async route => {
      const body = route.request().postDataJSON();
      actions.push({ action: 'blocked-delivery', body });
      const closed = {
        state: 'CLOSED', outcome: 'BLOCKED', updatedAt: '2026-12-28T11:26:40Z',
        blockedDelivery: { ...body, id: 'blocked-id', actor: 'USER', sourceState: 'DRAFT', version: '',
          sourceUpdatedAt: snapshot.updatedAt, taskExecutionId: '', createdAt: '2026-12-28T11:26:40Z' },
      };
      Object.assign(task, closed);
      Object.assign(details, closed);
      await route.fulfill({ json: details });
    });
    await page.goto('/');
    await page.getByRole('button', { name: new RegExp(task.title) }).click();
    await page.getByRole('button', { name: '停止投入', exact: true }).click();
    const dialog = page.getByRole('dialog', { name: '停止投入并保留现场' });
    const submit = dialog.getByRole('button', { name: '保存并结束任务' });
    await expect(submit).toBeDisabled();
    await dialog.getByLabel('停止原因').selectOption('GOAL_INVALID');
    await expect(dialog).toContainText('建议停止原计划');
    await dialog.getByLabel('已确认事实').fill('计价功能已下线');
    await dialog.getByLabel('未解决问题').fill('确认未来是否重开');
    await dialog.getByLabel('恢复条件').fill('取得新的计价规则');
    expect(await dialog.evaluate(element => element.scrollWidth - element.clientWidth)).toBeLessThanOrEqual(1);
    await submit.click();
    await expect(dialog).toBeHidden();
    const record = page.getByRole('region', { name: '停止投入记录' });
    await expect(record).toContainText('需求已失效');
    await expect(record).toContainText('取得新的计价规则');
    await expect(page.getByRole('button', { name: /^(确认并执行|部分交付|验收交付|取消任务|停止投入)$/ })).toHaveCount(0);
    expect(actions).toEqual([{ action: 'blocked-delivery', body: { reason: 'GOAL_INVALID', expectedState: 'DRAFT',
      expectedVersion: '', expectedUpdatedAt: snapshot.updatedAt, expectedTaskExecutionId: '', confirmedFacts: '计价功能已下线',
      failedAttempts: '尚未执行', openIssues: '确认未来是否重开', artifacts: '任务计划和完成约定', resumeConditions: '取得新的计价规则' } }]);
    await page.reload();
    await expect(page.locator('.stat-card').filter({ hasText: '已验收交付' }).locator('strong')).toHaveText('00');
    await expect(page.getByRole('row').filter({ hasText: task.title })).toContainText('已停止投入');
    await page.getByRole('button', { name: '新建任务', exact: true }).click();
    const create = page.getByRole('dialog', { name: '创建研发任务' });
    await create.getByLabel('你希望完成什么？').fill(task.goal);
    await expect(create.getByRole('region', { name: '相同目标任务' })).toContainText('停止原因');
    await expect(create.getByRole('button', { name: '生成任务计划' })).toBeEnabled();
  });
}

test('停止投入时保留原执行和说明，拒绝原因不一致的回执', async ({ page }) => {
  const { task, details } = await fixture(page, 'WAITING_INPUT');
  const snapshot = { blockedDeliveryProtocolVersion: 1, partialDeliveryProtocolVersion: 1, taskExecutionId: 'execution-2',
    version: 'version-2', updatedAt: '2026-12-28T11:22:35Z' };
  Object.assign(task, snapshot);
  Object.assign(details, snapshot);
  const requests: unknown[] = [];
  await page.route('**/api/tasks/task-fixture/blocked-delivery', route => {
    requests.push(route.request().postDataJSON());
    return route.fulfill({ json: {
      ...details, state: 'CLOSED', outcome: 'BLOCKED', updatedAt: '2026-12-28T11:26:40Z',
      blockedDelivery: { ...partialNotes, reason: 'GOAL_INVALID', id: 'blocked-id', actor: 'USER', sourceState: 'WAITING_INPUT',
        version: snapshot.version, taskExecutionId: snapshot.taskExecutionId, sourceUpdatedAt: snapshot.updatedAt, createdAt: '2026-12-28T11:26:40Z' },
    } });
  });
  await page.goto('/');
  await page.getByRole('button', { name: new RegExp(task.title) }).click();
  await page.getByRole('button', { name: '停止投入', exact: true }).click();
  const dialog = page.getByRole('dialog', { name: '停止投入并保留现场' });
  for (const [index, text] of Object.values(partialNotes).entries()) await dialog.getByLabel(deliveryLabels[index]).fill(text);
  const submit = dialog.getByRole('button', { name: '保存并结束任务' });
  await expect(submit).toBeDisabled();
  await dialog.getByLabel('停止原因').selectOption('NO_NEW_EVIDENCE');
  await expect(dialog).toContainText('建议停止重复尝试');
  await submit.click();
  await expect(dialog.getByRole('alert')).toContainText('交付回执与原任务不符');
  await expect(dialog.getByLabel('已确认事实')).toHaveValue(partialNotes.confirmedFacts);
  expect(requests).toEqual([{ ...partialNotes, reason: 'NO_NEW_EVIDENCE', expectedState: 'WAITING_INPUT',
    expectedTaskExecutionId: snapshot.taskExecutionId, expectedUpdatedAt: snapshot.updatedAt, expectedVersion: snapshot.version }]);
  const latest = { taskExecutionId: 'execution-3', updatedAt: '2026-12-28T11:27:40Z' };
  Object.assign(task, latest);
  Object.assign(details, latest);
  await expect(dialog).toContainText('任务已变化');
  await expect(submit).toBeDisabled();
});

test('停止投入先核对执行轮次，暂停后由用户决定是否保存', async ({ page }) => {
  const { task, details, actions } = await fixture(page, 'RUNNING');
  const snapshot = { blockedDeliveryProtocolVersion: 1, taskExecutionId: 'attempt-1', updatedAt: '2026-12-28T11:22:35Z' };
  Object.assign(task, snapshot);
  Object.assign(details, snapshot);
  await page.route('**/api/tasks/task-fixture/pause', route => {
    actions.push({ action: 'pause', body: route.request().postDataJSON() });
    const paused = { state: 'PAUSED', taskExecutionId: 'attempt-2', updatedAt: '2026-12-28T11:24:35Z' };
    Object.assign(task, paused);
    Object.assign(details, paused);
    return route.fulfill({ json: details });
  });
  await page.goto('/');
  await page.getByRole('button', { name: new RegExp(task.title) }).click();
  const stop = page.getByRole('button', { name: '停止投入', exact: true });
  const prompt = page.getByRole('dialog', { name: '先暂停当前执行' });
  const pause = prompt.getByRole('button', { name: '暂停任务' });
  await stop.click();
  await expect(pause).toBeEnabled();
  Object.assign(details, { taskExecutionId: 'attempt-2', updatedAt: '2026-12-28T11:23:35Z' });
  await expect(pause).toBeDisabled();
  await expect(prompt.getByRole('alert')).toContainText('执行已变化');
  await prompt.getByRole('button', { name: '返回任务' }).click();
  await stop.click();
  await pause.click();
  await expect(page.getByRole('button', { name: '核验并继续', exact: true })).toBeVisible();
  await stop.click();
  const dialog = page.getByRole('dialog', { name: '停止投入并保留现场' });
  await dialog.getByLabel('停止原因').selectOption('PREREQUISITE_CHANGED');
  await expect(dialog).toContainText('确认替代条件');
  await dialog.getByLabel('停止原因').selectOption('APPROACH_INVALID');
  await expect(dialog).toContainText('停止当前方案');
  await dialog.getByRole('button', { name: '返回任务' }).click();
  expect(actions).toEqual([{ action: 'pause', body: { expectedTaskExecutionId: 'attempt-2' } }]);
});

test('停止投入先提示暂停，运行中不可直接结束，旧核心沿用原协议', async ({ page }) => {
  const { task, details, actions } = await fixture(page, 'RUNNING');
  const snapshot = { blockedDeliveryProtocolVersion: 1, updatedAt: '2026-12-28T11:22:35Z' };
  Object.assign(task, snapshot);
  Object.assign(details, snapshot);
  await page.goto('/');
  await page.getByRole('button', { name: new RegExp(task.title) }).click();
  await page.getByRole('button', { name: '停止投入', exact: true }).click();
  const prompt = page.getByRole('dialog', { name: '先暂停当前执行' });
  await expect(prompt).toContainText('确认任务已暂停');
  await expect(prompt.getByRole('button', { name: '保存并结束任务' })).toHaveCount(0);
  await prompt.getByRole('button', { name: '返回任务' }).click();
  Object.assign(details, { state: 'PAUSED', updatedAt: '2026-12-28T11:23:35Z', blockedDeliveryProtocolVersion: undefined, partialDeliveryProtocolVersion: 1 });
  await expect(page.getByRole('button', { name: '部分交付', exact: true })).toBeVisible();
  await expect(page.getByRole('button', { name: '停止投入', exact: true })).toHaveCount(0);
  expect(actions).toEqual([]);
});

for (const width of [1440, 430]) {
  test('部分交付保留说明并从验收统计中排除 ' + width + 'px', async ({ page }) => {
    await page.setViewportSize({ width, height: 840 });
    const { actions, task, details, tasks } = await fixture(page, 'WAITING_INPUT');
    const snapshot = { partialDeliveryProtocolVersion: 1, taskExecutionId: 'execution-fixture', updatedAt: '2026-12-28T09:02:35.123456789Z', version: 'fixture-version' };
    Object.assign(task, snapshot);
    Object.assign(details, snapshot);
    tasks.push({ ...task, id: 'accepted', goal: '其他目标', title: '原已验收任务', state: 'COMPLETED', acceptedAt: '2026-12-27T08:00:00Z' });
    tasks.push({ ...task, id: 'internal', goal: '另一个目标', title: '仅结束的组合验证', state: 'COMPLETED' });
    await page.route('**/api/tasks/task-fixture/partial-delivery', async route => {
      const body = route.request().postDataJSON();
      actions.push({ action: 'partial-delivery', body });
      const closed = {
        state: 'CLOSED', outcome: 'PARTIAL', updatedAt: '2026-12-28T09:02:40Z',
        partialDelivery: { ...partialNotes, id: 'receipt-id', actor: 'USER', sourceState: 'WAITING_INPUT',
          version: snapshot.version, sourceUpdatedAt: snapshot.updatedAt, taskExecutionId: snapshot.taskExecutionId, createdAt: '2026-12-28T09:02:40Z' },
      };
      Object.assign(task, closed);
      Object.assign(details, closed);
      await route.fulfill({ json: details });
    });
    await page.goto('/');
    await page.getByRole('button', { name: new RegExp(task.title) }).click();
    await page.getByRole('button', { name: '部分交付', exact: true }).click();
    const dialog = page.getByRole('dialog', { name: '以部分交付结束任务' });
    await expect(dialog).toContainText('不计入已验收交付');
    const submit = dialog.getByRole('button', { name: '保存并结束任务' });
    await expect(submit).toBeDisabled();
    for (const [index, text] of Object.values(partialNotes).entries()) await dialog.getByLabel(deliveryLabels[index]).fill(text);
    expect(await dialog.evaluate(element => element.scrollWidth - element.clientWidth)).toBeLessThanOrEqual(1);
    await submit.click();
    await expect(dialog).toBeHidden();
    const receipt = page.getByRole('region', { name: '部分交付记录' });
    for (const note of Object.values(partialNotes)) await expect(receipt).toContainText(note);
    await expect(receipt.locator('em')).toHaveCount(0);
    await expect(page.getByRole('button', { name: /^(核验并继续|验收交付|取消任务|部分交付)$/ })).toHaveCount(0);
    await expect(page.getByRole('button', { name: '导出', exact: true })).toBeVisible();
    expect(actions).toEqual([{ action: 'partial-delivery', body: { ...partialNotes, expectedState: 'WAITING_INPUT',
      expectedVersion: snapshot.version, expectedUpdatedAt: snapshot.updatedAt } }]);
    await page.reload();
    await expect(page.locator('.stat-card').filter({ hasText: '已验收交付' }).locator('strong')).toHaveText('01');
    await expect(page.getByRole('row').filter({ hasText: task.title })).toContainText('部分交付');
    await page.getByRole('button', { name: '新建任务', exact: true }).click();
    const create = page.getByRole('dialog', { name: '创建研发任务' });
    await create.getByLabel('你希望完成什么？').fill(task.goal);
    const match = create.getByRole('region', { name: '相同目标任务' });
    await expect(match).toContainText('部分交付');
    await expect(create.getByRole('button', { name: '生成任务计划' })).toBeEnabled();
  });
}

test('部分交付拒绝其他执行的回执，保留说明供人工核对', async ({ page }) => {
  const { task, details } = await fixture(page, 'AWAITING_ACCEPTANCE');
  const snapshot = { partialDeliveryProtocolVersion: 1, taskExecutionId: 'execution-current', updatedAt: '2026-12-28T09:02:35Z', version: 'fixture-version' };
  Object.assign(task, snapshot);
  Object.assign(details, snapshot);
  let submissions = 0;
  await page.route('**/api/tasks/task-fixture/partial-delivery', route => {
    submissions++;
    return route.fulfill({ json: {
      ...details, state: 'CLOSED', outcome: 'PARTIAL', updatedAt: '2026-12-28T09:02:40Z',
      partialDelivery: { ...partialNotes, id: 'previous-receipt', actor: 'USER', sourceState: 'AWAITING_ACCEPTANCE',
        taskExecutionId: 'execution-previous', version: snapshot.version, sourceUpdatedAt: snapshot.updatedAt, createdAt: '2026-12-28T09:02:40Z' },
    } });
  });
  await page.goto('/');
  await page.getByRole('button', { name: new RegExp(task.title) }).click();
  await page.getByRole('button', { name: '部分交付', exact: true }).click();
  const dialog = page.getByRole('dialog', { name: '以部分交付结束任务' });
  for (const [index, text] of Object.values(partialNotes).entries()) await dialog.getByLabel(deliveryLabels[index]).fill(text);
  await dialog.getByRole('button', { name: '保存并结束任务' }).click();
  await expect(dialog.getByRole('alert')).toContainText('交付回执与原任务不符');
  await expect(dialog.getByLabel('恢复条件')).toHaveValue(partialNotes.resumeConditions);
  await expect(page.getByRole('region', { name: '部分交付记录' })).toHaveCount(0);
  expect(submissions).toBe(1);
});

test('部分交付核对打开时的任务快照，轮询变化保留说明并阻止提交', async ({ page }) => {
  const { task, details, actions } = await fixture(page, 'FAILED');
  const snapshot = { partialDeliveryProtocolVersion: 1, updatedAt: '2026-12-28T09:02:35Z', version: '' };
  Object.assign(task, snapshot);
  Object.assign(details, snapshot);
  await page.goto('/');
  await page.getByRole('button', { name: new RegExp(task.title) }).click();
  await page.getByRole('button', { name: '部分交付', exact: true }).click();
  const dialog = page.getByRole('dialog', { name: '以部分交付结束任务' });
  for (const [index, text] of Object.values(partialNotes).entries()) await dialog.getByLabel(deliveryLabels[index]).fill(text);
  const submit = dialog.getByRole('button', { name: '保存并结束任务' });
  await expect(submit).toBeEnabled();
  Object.assign(details, { updatedAt: '2026-12-28T09:02:36Z', state: 'UNKNOWN' });
  await expect(dialog).toContainText('任务已变化');
  await expect(submit).toBeDisabled();
  await expect(dialog.getByLabel('现有成果')).toHaveValue(partialNotes.artifacts);
  await dialog.getByRole('button', { name: '返回任务' }).click();
  await expect(page.getByRole('button', { name: '部分交付', exact: true })).toHaveCount(0);
  expect(actions).toEqual([]);
});

for (const width of [1440, 430]) {
  test('创建时可核对同项目的相同目标，打开原任务只读取进度 ' + width + 'px', async ({ page }) => {
    await page.setViewportSize({ width, height: 900 });
    const { actions, task } = await fixture(page, 'UNKNOWN');
    await page.goto('/');
    await page.getByRole('button', { name: '新建任务', exact: true }).click();
    const dialog = page.getByRole('dialog', { name: '创建研发任务' });
    const goal = dialog.getByLabel('你希望完成什么？');
    const match = dialog.getByRole('region', { name: '相同目标任务' });
    const submit = dialog.getByRole('button', { name: '生成任务计划' });
    await goal.fill(' \n' + task.goal + ' ');
    await expect(match).toContainText(task.title);
    await expect(match).toContainText('结果待核对');
    await expect(submit).toBeDisabled();
    await goal.fill(task.goal + '，另验空参数');
    await expect(match).toBeHidden();
    await expect(submit).toBeEnabled();
    await goal.fill('　' + task.goal);
    await expect(match).toBeHidden();
    await goal.fill(task.goal);
    await expect(match).toBeVisible();
    expect(await match.evaluate(element => element.scrollWidth - element.clientWidth)).toBeLessThanOrEqual(1);
    await match.getByRole('button', { name: '打开原任务' }).click();
    await expect(dialog).toBeHidden();
    await expect(page.getByRole('heading', { name: task.title, exact: true })).toBeVisible();
    await expect(page.getByRole('button', { name: '核对未知操作' })).toBeVisible();
    expect(actions).toEqual([]);
  });
}

test('同目标任务以所选项目为准，较新的失败记录不能遮住已验收成果', async ({ page }) => {
  const { actions, task, tasks, projects } = await fixture(page, 'COMPLETED');
  projects.push({ ...project, id: 'other', name: '另一个项目' });
  tasks.unshift({ ...task, id: 'later', title: '同项目后续失败', state: 'FAILED', acceptedAt: undefined });
  tasks.unshift({ ...task, id: 'other-task', projectId: 'other', title: '已完成的组合验证', acceptedAt: undefined });
  await page.goto('/');
  await page.getByRole('button', { name: '新建任务', exact: true }).click();
  const dialog = page.getByRole('dialog', { name: '创建研发任务' });
  const match = dialog.getByRole('region', { name: '相同目标任务' });
  const submit = dialog.getByRole('button', { name: '生成任务计划' });
  await dialog.getByLabel('你希望完成什么？').fill(task.goal);
  await expect(match).toContainText(task.title);
  await expect(match).toContainText('已验收');
  await expect(match).not.toContainText('同项目后续失败');
  await expect(submit).toBeDisabled();
  await dialog.getByLabel('所属项目').selectOption('other');
  await expect(match).toContainText('已完成的组合验证');
  await expect(match).not.toContainText('已验收');
  await expect(submit).toBeDisabled();
  expect(actions).toEqual([]);
});

test('同目标任务取消后可在保留输入的情况下重新建计划', async ({ page }) => {
  const { actions, task } = await fixture(page, 'DRAFT');
  await page.goto('/');
  await page.getByRole('button', { name: '新建任务', exact: true }).click();
  const dialog = page.getByRole('dialog', { name: '创建研发任务' });
  const match = dialog.getByRole('region', { name: '相同目标任务' });
  const submit = dialog.getByRole('button', { name: '生成任务计划' });
  await dialog.getByLabel('任务名称').fill('新计划');
  await dialog.getByLabel('你希望完成什么？').fill(task.goal);
  await expect(match).toContainText('待确认计划');
  await expect(submit).toBeDisabled();
  task.state = 'CANCELLED';
  await expect(match).toContainText('已取消', { timeout: 10000 });
  await expect(submit).toBeEnabled();
  await dialog.getByLabel('验收条件', { exact: true }).fill('检查边界');
  await dialog.getByLabel('必要验证命令', { exact: true }).fill('npm test');
  await submit.click();
  await expect(dialog).toBeHidden();
  expect(actions.map(item => item.action)).toEqual(['/tasks']);
  expect(actions[0].body.goal).toBe(task.goal);
  expect(actions[0].body.title).toBe('新计划');
});

test('完成约定、锁定和预留随任务提交，创建不会自动批准', async ({ page }) => {
  const { actions } = await fixture(page);
  await page.goto('/');
  await page.getByRole('button', { name: '新建任务', exact: true }).click();
  await page.getByLabel('任务名称', { exact: true }).fill('接口边界修复');
  await page.getByLabel('你希望完成什么？').fill('处理空参数并保留现有行为');
  await page.getByLabel('验收条件', { exact: true }).fill('空参数返回明确提示\n已有测试通过');
  await page.getByLabel('必要验证命令', { exact: true }).fill('npm test\nnpm run build');
  await page.getByLabel('独立审查必读文件', { exact: true }).fill('docs/requirements.md\nsrc/service.ts\nverify.mjs');
  await page.getByLabel('锁定此路由', { exact: true }).check();
  await page.getByRole('checkbox', { name: /测试服务 \/ write_note/ }).check();
  await page.getByLabel('固定 JSON 参数', { exact: true }).fill('{"query":"confirmed value"}');
  await page.getByRole('button', { name: '生成任务计划', exact: true }).click();
  await expect.poll(() => actions.length).toBe(1);
  expect(actions[0].action).toBe('/tasks');
  expect(actions[0].body.contract.acceptance).toEqual(['空参数返回明确提示', '已有测试通过']);
  expect(actions[0].body.contract.commands).toEqual(['npm test', 'npm run build']);
  expect(actions[0].body.contract.reviewFiles).toEqual(['docs/requirements.md', 'src/service.ts', 'verify.mjs']);
  expect(actions[0].body.locks.routeId).toBe('route-fixture');
  expect(actions[0].body.budget).toEqual({ maxCalls: 128, reserveCalls: 6 });
  expect(actions[0].body.mcpBindings).toEqual([{ serverId: 'mcp-fixture', name: 'write_note', configVersion: 3, definitionVersion: 'fixture-def', fixedArguments: { query: 'confirmed value' }, timeoutMs: 30000 }]);
  expect(actions[0].body.mcpBudget).toEqual({ maxCalls: 8, maxDurationMs: 240000 });
});

test('文件步骤按确认顺序提交，调整路由与固定动作时保留草稿', async ({ page }) => {
  await page.setViewportSize({ width: 430, height: 900 });
  const { actions } = await fixture(page);
  await page.goto('/');
  await page.getByRole('button', { name: '新建任务', exact: true }).click();
  await page.getByLabel('任务名称', { exact: true }).fill('读规则后修复');
  await page.getByLabel('你希望完成什么？').fill('按照规则调整服务');
  await page.getByLabel('验收条件', { exact: true }).fill('验证正确');
  await page.getByLabel('必要验证命令', { exact: true }).fill('npm test');
  const add = page.getByRole('button', { name: '添加读取' });
  const submit = page.getByRole('button', { name: '生成任务计划' });
  const error = page.getByRole('dialog').getByRole('alert');
  await add.click();
  await page.getByLabel('第 1 步文件路径').fill('.env');
  await expect(error).toContainText('敏感文件');
  await page.getByLabel('第 1 步文件路径').fill('docs/规则.md');
  await expect(submit).toBeDisabled();
  await add.click();
  await page.getByLabel('第 2 步文件路径').fill('src/service.ts');
  await page.getByRole('button', { name: '添加写入' }).click();
  await expect(page.getByLabel('第 3 步文件路径')).toHaveValue('src/service.ts');
  await page.getByRole('button', { name: '上移第 3 步' }).click();
  await expect(error).toContainText('需要先读取');
  await expect(submit).toBeDisabled();
  await page.getByRole('button', { name: '下移第 2 步' }).click();
  await page.getByLabel('首选运行路由').selectOption(cliRunner.id);
  await expect(error).toContainText('需要 API 路由');
  await page.getByLabel('首选运行路由').selectOption(runner.id);
  const fixedAction = page.getByRole('checkbox', { name: /测试服务 \/ write_note/ });
  await fixedAction.check();
  await expect(error).toContainText('MCP 固定动作');
  await expect(submit).toBeDisabled();
  await fixedAction.uncheck();
  await expect(error).toHaveCount(0);
  expect(await page.getByRole('dialog').evaluate(el => el.scrollWidth <= el.clientWidth)).toBe(true);
  await submit.click();
  await expect.poll(() => actions.length).toBe(1);
  expect(actions[0].body.contract.editSteps).toEqual(orderedEdits);
});

test('文件步骤回执逐项显示请求与操作标识，乱序回执提示核对', async ({ page }) => {
  await fixture(page, 'AWAITING_ACCEPTANCE', undefined, true);
  await page.goto('/');
  await page.getByRole('button', { name: /验证恢复流程/ }).click();
  await expect(page.getByRole('heading', { name: '实施与修复的文件步骤' })).toBeVisible();
  await expect(page.locator('.edit-step-list li')).toHaveText(['读取 docs/规则.md', '读取 src/service.ts', '写入 src/service.ts']);
  await page.getByRole('button', { name: /验证与审查/ }).click();
  await page.getByRole('button', { name: /实施答复/ }).click();
  await page.getByText('文件步骤回执 · 3 项').click();
  await expect(page.getByText('file-action-2', { exact: true })).toBeVisible();
  await expect(page.getByText('req-0', { exact: true })).toBeVisible();
  await page.getByRole('button', { name: /首次修复答复/ }).click();
  await expect(page.getByText(/文件步骤回执缺失/)).toBeVisible();
  await expect(page.locator('.edit-receipts')).toHaveCount(1);
});

test('审查必读文件拒绝非法路径、越界和重复项', async ({ page }) => {
  const { actions } = await fixture(page);
  await page.goto('/');
  await page.getByRole('button', { name: '新建任务', exact: true }).click();
  await page.getByLabel('任务名称', { exact: true }).fill('独立审查路径校验');
  await page.getByLabel('你希望完成什么？').fill('保留实际审查输入');
  await page.getByLabel('验收条件', { exact: true }).fill('可检查的结果');
  await page.getByLabel('必要验证命令', { exact: true }).fill('npm test');
  const reviewFiles = page.getByLabel('独立审查必读文件', { exact: true });
  const submit = page.getByRole('button', { name: '生成任务计划', exact: true });
  for (const [value, message] of [
    ['../outside.md', '项目内的相对文件路径'], ['/etc/passwd', '项目内的相对文件路径'],
    ['src\\service.ts', '项目内的相对文件路径'], ['src/**/*.ts', '项目内的相对文件路径'],
    ['src//service.ts', '项目内的相对文件路径'], ['src/./service.ts', '项目内的相对文件路径'],
    ['C:/service.ts', '项目内的相对文件路径'], ['src/service.ts ', '首尾不能有空白'],
    ['.git/config', '敏感文件或目录'], ['src/.ENV.local', '敏感文件或目录'], ['keys/private.pem', '敏感文件或目录'],
    ['src/service.ts\nsrc/service.ts', '路径重复'],
    [Array.from({ length: 13 }, (_, index) => `src/file-${index}.ts`).join('\n'), '最多填写 12 项'],
    ['a'.repeat(301), '不能超过 300 个字符'], ['src/\tservice.ts', '控制字符'],
  ]) {
    await reviewFiles.fill(value);
    await expect(page.getByRole('dialog').getByRole('alert')).toContainText(message);
    await expect(submit).toBeDisabled();
    expect(actions).toHaveLength(0);
  }
  const valid = ['a'.repeat(300), '中文 文档/.env.example', 'src/[id].ts', ...Array.from({ length: 9 }, (_, index) => `src/file-${index}.ts`)];
  await reviewFiles.fill(`${valid.join('\n')}\n`);
  await expect(page.getByRole('dialog').getByRole('alert')).toHaveCount(0);
  await submit.click();
  await expect.poll(() => actions.length).toBe(1);
  expect(actions[0].body.contract.reviewFiles).toEqual(valid);
});

test('CLI 路由保留审查路径且要求用户清空后才能创建', async ({ page }) => {
  const { actions } = await fixture(page);
  await page.goto('/');
  await page.getByRole('button', { name: '新建任务', exact: true }).click();
  await page.getByLabel('任务名称', { exact: true }).fill('CLI 独立审查配置');
  await page.getByLabel('你希望完成什么？').fill('保留已输入路径');
  await page.getByLabel('验收条件', { exact: true }).fill('可检查的结果');
  await page.getByLabel('必要验证命令', { exact: true }).fill('npm test');
  const reviewFiles = page.getByLabel('独立审查必读文件', { exact: true });
  await reviewFiles.fill('docs/requirements.md');
  await page.getByLabel('首选运行路由').selectOption(cliRunner.id);
  await expect(page.getByRole('dialog').getByRole('alert')).toContainText('已输入的路径会保留');
  await expect(page.getByRole('button', { name: '生成任务计划', exact: true })).toBeDisabled();
  expect(actions).toHaveLength(0);
  await expect(reviewFiles).toHaveValue('docs/requirements.md');
  await reviewFiles.fill('');
  await page.getByRole('button', { name: '生成任务计划', exact: true }).click();
  await expect.poll(() => actions.length).toBe(1);
  expect(actions[0].body.contract).not.toHaveProperty('reviewFiles');
});

test('首页按需加载任务详情，模块失败时仍能导航并重新加载', async ({ page }) => {
  const { actions } = await fixture(page, 'AWAITING_ACCEPTANCE');
  const errors: string[] = [];
  page.on('pageerror', error => errors.push(error.message));
  const detailModule = (url: URL) => /\/(assets\/TaskDetail-[^/]+\.js|src\/TaskDetail\.tsx)$/.test(url.pathname);
  let offline = true;
  let requests = 0;
  await page.route(detailModule, route => {
    requests++;
    return offline ? route.abort() : route.continue();
  });
  await page.goto('/');
  const task = page.getByRole('button', { name: /验证恢复流程/ });
  await expect(task).toBeVisible();
  expect(requests).toBe(0);
  await task.click();
  await expect(page.getByRole('alert')).toContainText('任务详情加载失败');
  const blocked = requests;
  expect(blocked).toBeGreaterThan(0);
  await page.getByRole('button', { name: '项目总览', exact: true }).click();
  await expect(task).toBeVisible();
  await task.click();
  offline = false;
  await page.getByRole('button', { name: '重新加载工作台' }).click();
  await task.click();
  await expect(page.getByRole('button', { name: /验证与审查/ })).toBeVisible();
  expect(requests).toBeGreaterThan(blocked);
  expect(actions).toEqual([]);
  expect(errors).toEqual([]);
});

test('摘要刷新后仍显示详情证据，页面没有运行时异常', async ({ page }) => {
  const errors: string[] = []; page.on('pageerror', error => errors.push(error.message));
  await fixture(page, 'AWAITING_ACCEPTANCE');
  await page.goto('/');
  await page.getByRole('button', { name: /验证恢复流程/ }).click();
  await page.getByRole('button', { name: /验证与审查/ }).click();
  await expect(page.getByRole('heading', { name: 'npm test', exact: true })).toBeVisible();
  await page.waitForTimeout(3500);
  await expect(page.getByRole('heading', { name: 'npm test', exact: true })).toBeVisible();
  await page.getByRole('button', { name: /npm test/ }).click();
  await expect(page.getByText('Fixture result: one check')).toBeVisible();
  expect(errors).toEqual([]);
});

test('任务完成约定展示固定的独立审查必读文件', async ({ page }) => {
  await fixture(page, 'AWAITING_ACCEPTANCE', ['docs/requirements.md', 'src/service.ts']);
  await page.goto('/');
  await page.getByRole('button', { name: /验证恢复流程/ }).click();
  await expect(page.getByText('独立审查必读文件', { exact: true })).toBeVisible();
  await expect(page.getByText('docs/requirements.md', { exact: true })).toBeVisible();
  await expect(page.getByText('src/service.ts', { exact: true })).toBeVisible();
});

test('结果未知只能经明确现场核对恢复，不能自动重放', async ({ page }) => {
  const { actions } = await fixture(page, 'UNKNOWN');
  await page.goto('/');
  await page.getByRole('button', { name: /验证恢复流程/ }).click();
  await page.getByRole('button', { name: '核对未知操作', exact: true }).click();
  expect(actions).toHaveLength(0);
  await page.getByLabel('我已确认相关执行与子进程停止').check();
  await page.getByLabel('我已核对未确认操作的实际副作用').check();
  await page.getByLabel('核对依据', { exact: true }).fill('检查了本机进程树与工作目录，已确认没有残留写入。');
  const saved = page.waitForResponse(response => new URL(response.url()).pathname === '/api/tasks/task-fixture/reconcile' && response.request().method() === 'POST');
  await page.getByRole('button', { name: '记录人工核对', exact: true }).click();
  expect((await saved).ok()).toBe(true);
  expect(actions).toHaveLength(1);
  expect(actions[0]).toEqual({ action: '/tasks/task-fixture/reconcile', body: { processesStopped: true, sideEffectsChecked: true, note: '检查了本机进程树与工作目录，已确认没有残留写入。', modelRequestReconciliations: [] } });
  await expect(page.getByRole('button', { name: '核验并继续', exact: true })).toBeVisible();
});

test('桌面和窄窗口均可浏览，空状态不显示虚假成果', async ({ page }) => {
  await fixture(page);
  await page.goto('/');
  await expect(page.getByText('还没有研发任务')).toBeVisible();
  await page.screenshot({ path: 'qa/dashboard-desktop.png', fullPage: true });
  await page.setViewportSize({ width: 430, height: 932 });
  await expect(page.getByText('还没有研发任务')).toBeVisible();
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth)).toBe(true);
  await page.screenshot({ path: 'qa/dashboard-narrow.png', fullPage: true });
  await page.getByRole('button', { name: '资源与设置', exact: true }).click();
  await expect(page.getByRole('heading', { name: '让合适的 Agent，做合适的事' })).toBeVisible();
});

test('MCP 探测只发现工具，保存空清单不会扩大工具授权', async ({ page }) => {
  await fixture(page);
  const requests: { path: string; body: any }[] = [];
  let servers: any[] = [];
  await page.route('**/api/mcp/**', async route => {
    const path = new URL(route.request().url()).pathname;
    if (route.request().method() === 'GET') return route.fulfill({ json: servers });
    const body = route.request().postDataJSON(); requests.push({ path, body });
    if (path.endsWith('/probe')) {
      servers[0].discovery = { available: true, definitionVersion: 'fixture-def', tools: [{ name: 'read_notes', authorized: false }] };
      return route.fulfill({ json: servers[0].discovery });
    }
    servers = [{ ...body, id: 'mcp-fixture' }];
    return route.fulfill({ json: servers[0] });
  });
  await page.goto('/');
  await page.getByRole('button', { name: '资源与设置', exact: true }).click();
  await page.getByRole('button', { name: 'MCP 工具', exact: true }).click();
  await page.getByRole('button', { name: '添加服务', exact: true }).click();
  await page.getByLabel('服务名称', { exact: true }).fill('资料检索服务');
  await page.getByLabel('MCP 服务地址', { exact: true }).fill('http://127.0.0.1:9876/mcp');
  await page.getByRole('button', { name: '保存服务配置', exact: true }).click();
  await expect.poll(() => requests.length).toBe(1);
  expect(requests[0].body.allowedTools).toEqual([]);
  expect(requests[0].body.projectIds).toEqual([]);
  await page.getByRole('button', { name: '发现工具', exact: true }).click();
  await expect(page.getByText('read_notes', { exact: true })).toBeVisible();
  expect(requests.map(request => request.path)).toEqual(['/api/mcp/servers', '/api/mcp/servers/mcp-fixture/probe']);
});

test('职责模板包导入先预览，剥离原 ID 后逐项创建', async ({ page }) => {
  const { actions } = await fixture(page);
  await page.goto('/');
  await page.getByRole('button', { name: '资源与设置', exact: true }).click();
  await page.getByRole('button', { name: '职责模板', exact: true }).click();
  await page.locator('input[type=file]').setInputFiles({ name: 'profiles.json', mimeType: 'application/json', buffer: Buffer.from(JSON.stringify({ version: 1, profiles: [{ id: 'old-one', name: '接口审查者', role: 'reviewer', instructions: '核验接口约定', capabilities: ['read'] }, { id: 'old-two', name: '测试工程师', role: 'tester', instructions: '核验必要检查', capabilities: ['read', 'verify'] }] })) });
  await expect(page.getByRole('dialog', { name: '检查并导入职责模板' })).toBeVisible();
  expect(actions).toHaveLength(0);
  await page.getByRole('button', { name: '导入选中的 2 个模板', exact: true }).click();
  await expect.poll(() => actions.length).toBe(2);
  expect(actions.map(action => action.action)).toEqual(['/profiles', '/profiles']);
  expect(actions.every(action => action.body.id === undefined)).toBe(true);
  expect(actions.map(action => action.body.name)).toEqual(['接口审查者', '测试工程师']);
});

test('项目 MCP 令牌独立创建复制撤销，离开页面后不保留明文', async ({ page }) => {
  await fixture(page);
  await page.addInitScript(() => {
    sessionStorage.setItem('workbench-token', 'desktop-admin-fixture');
    Object.defineProperty(navigator, 'clipboard', { configurable: true, value: { writeText: async (text: string) => { (window as any).__copiedText = text; } } });
  });
  const requests: { method: string; body?: any; authorization?: string }[] = [];
  const secret = 'project-read-fixture-secret';
  const metadata = { id: 'access-fixture', projectId: project.id, endpoint: `/api/mcp/rpc/${project.id}`, createdAt: '2026-11-05T14:00:00Z', scope: 'PROJECT_READ_ONLY', credentialStorage: 'SESSION_ONLY' };
  let active = false;
  await page.route('**/api/mcp/access**', async route => {
    const request = route.request();
    if (request.method() === 'GET') return route.fulfill({ json: active ? [metadata] : [] });
    requests.push({ method: request.method(), body: request.method() === 'POST' ? request.postDataJSON() : undefined, authorization: request.headers().authorization });
    if (request.method() === 'POST') { active = true; return route.fulfill({ json: { ...metadata, token: secret } }); }
    active = false; return route.fulfill({ json: { revoked: true } });
  });
  await page.goto('/');
  await page.getByRole('button', { name: '资源与设置', exact: true }).click();
  await page.getByRole('button', { name: 'MCP 工具', exact: true }).click();
  await page.getByRole('button', { name: '创建项目只读令牌', exact: true }).click();
  await expect(page.getByLabel('项目只读令牌 access-fix', { exact: true })).toHaveValue(secret);
  expect(requests[0]).toEqual({ method: 'POST', body: { projectId: project.id }, authorization: 'Bearer desktop-admin-fixture' });
  await page.getByRole('button', { name: '复制只读令牌', exact: true }).click();
  expect(await page.evaluate(() => (window as any).__copiedText)).toBe(secret);
  expect(await page.evaluate(() => JSON.stringify([Object.entries(localStorage), Object.entries(sessionStorage)]))).not.toContain(secret);
  await page.getByRole('button', { name: '运行器与模型', exact: true }).click();
  await page.getByRole('button', { name: 'MCP 工具', exact: true }).click();
  await expect(page.getByText('令牌仍有效，值只在创建时返回。需要再次取得令牌时，可撤销此项并重新创建。')).toBeVisible();
  await expect(page.getByRole('button', { name: '复制只读令牌', exact: true })).toHaveCount(0);
  await expect(page.getByText('desktop-admin-fixture', { exact: true })).toHaveCount(0);
  await page.getByRole('button', { name: '撤销令牌 access-fix', exact: true }).click();
  await expect(page.getByText('尚未创建项目只读令牌。')).toBeVisible();
  expect(requests.map(request => request.method)).toEqual(['POST', 'DELETE']);
});
for (const width of [1440, 430]) {
  test(`模型请求追踪保留未知用量、筛选和历史位置 ${width}px`, async ({ page }) => {
    await page.setViewportSize({ width, height: 1100 });
    await fixture(page, 'AWAITING_ACCEPTANCE');
    const queries: string[] = [];
    const request = { id: 'request-current', agentRunId: 'run-current', taskId: 'task-fixture', stage: 'implement', sequence: 3, attempt: 1, state: 'SUCCEEDED', engine: 'API', model: 'fixture-model', unit: 'API_REQUEST', createdAt: '2026-11-07T09:00:00Z', elapsedMs: 1250, httpStatus: 200, providerRequestId: 'provider-abc', responseId: 'response-abc', finishReason: 'stop', inputPreview: '<script>请求输入 [REDACTED]</script>', inputTruncated: true, inputBytes: 3200, inputDigest: 'a'.repeat(64), messageCount: 5, toolCount: 3, usage: { inputTokens: 0, outputTokens: 'UNKNOWN', cachedInputTokens: 0 }, outputPreview: '<script>仅显示的输出 [REDACTED]</script>' };
    await page.route('**/api/tasks/task-fixture/model-requests*', route => {
      const url = new URL(route.request().url()); queries.push(url.search);
      const failed = url.searchParams.get('state') === 'FAILED'; const older = Number(url.searchParams.get('before')) > 0;
      if (url.searchParams.get('state') === 'UNKNOWN') return route.fulfill({ json: { requests: [{ ...request, state: 'UNKNOWN', httpStatus: undefined, errorType: 'ExecutionException', errorChain: 'java.util.concurrent.ExecutionException -> <script>java.net.ConnectException</script>', remoteOutcome: 'UNKNOWN' }], cursor: 30, hasMore: false } });
      if (url.searchParams.get('q') === 'compaction-fixture') return route.fulfill({ json: { requests: [{
        ...request, id: 'compaction-request', sequence: 100, state: 'SUCCEEDED', requestKind: 'CONTEXT_COMPACTION', errorType: 'COMPACTION_VALIDATION',
        contextCompaction: {
          status: 'FAILED', trigger: 'TURN_LIMIT', turnStart: 1, turnEnd: 99, turnsSincePrevious: 99,
          sourceDigest: 'b'.repeat(64), sourceMessageCount: 198, sourceRequestIds: ['request-source-1', 'request-source-2'],
          summaryDigest: 'c'.repeat(64), summary: '{"objective":"保留原始任务目标","requirements":[],"decisions":[],"completed":[],"active":[],"blocked":[],"failures":[],"unknowns":[],"unresolved":[],"nextSteps":[]}',
          reason: '压缩摘要结构校验失败',
        },
      }], cursor: 30, hasMore: false } });
      return route.fulfill({ json: { requests: [{ ...request, id: older ? 'request-older' : request.id, sequence: older ? 1 : 3, ...(failed ? { state: 'FAILED', httpStatus: 429, errorType: 'HTTP_429', reason: '未自动重试' } : {}) }], cursor: older ? 1 : 30, hasMore: !older && !failed } });
    });
    await page.goto('/'); await page.getByRole('button', { name: /验证恢复流程/ }).click();
    await page.getByRole('button', { name: '模型请求', exact: true }).click();
    const panel = page.getByRole('region', { name: '模型请求追踪' });
    await expect(panel.getByText('implement · 第 3 次 API 请求')).toBeVisible();
    await expect(panel.locator('.badge')).toHaveText('已收到结果');
    await expect(panel.getByText(/输入 0 · 输出 未知 · 缓存读取 0 · 推理 未知/)).toBeVisible();
    await panel.getByRole('button', { name: '加载更早请求' }).click();
    await expect(panel.getByText('implement · 第 1 次 API 请求')).toBeVisible();
    await page.waitForTimeout(3200); expect(queries.at(-1)).toContain('before=30');
    await panel.getByRole('button', { name: '返回最新请求' }).click();
    await panel.getByLabel('请求状态').selectOption('UNKNOWN');
    await expect(panel.locator('.badge')).toHaveText('结果待核对');
    await panel.getByText('查看异常类型链', { exact: true }).click();
    await expect(panel.getByText('java.util.concurrent.ExecutionException -> <script>java.net.ConnectException</script>', { exact: true })).toBeVisible();
    await expect(panel.getByText('远端执行和费用仍未知，本地停止等待不能证明远端停止。', { exact: true })).toBeVisible();
    expect(await panel.locator('script').count()).toBe(0);
    expect(await page.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth)).toBe(true);
    await panel.getByLabel('请求状态').selectOption('FAILED');
    await expect(panel.getByText('HTTP_429', { exact: true })).toBeVisible();
    await expect(panel.locator('.badge')).toHaveText('请求失败');
    await panel.getByLabel('检索请求记录').fill('中文 HTTP_429'); await panel.getByRole('button', { name: '检索', exact: true }).click();
    await expect.poll(() => queries.at(-1)).toContain('q=%E4%B8%AD%E6%96%87%20HTTP_429');
    await panel.getByText('查看脱敏输入片段（已截断）', { exact: true }).click();
    await expect(panel.getByText('<script>请求输入 [REDACTED]</script>', { exact: true })).toBeVisible();
    await panel.getByText('查看脱敏输出片段', { exact: true }).click();
    await expect(panel.getByText('<script>仅显示的输出 [REDACTED]</script>', { exact: true })).toBeVisible();
    expect(await panel.locator('script').count()).toBe(0);
    await panel.getByLabel('检索请求记录').fill('compaction-fixture'); await panel.getByRole('button', { name: '检索', exact: true }).click();
    await expect(panel.getByText('上下文压缩 · 第 100 次 API 请求')).toBeVisible();
    await expect(panel.locator('.badge')).toHaveText('压缩失败');
    await expect(panel.getByText('SUCCEEDED', { exact: true })).toBeVisible();
    await expect(panel.locator('dd').filter({ hasText: /^SUCCEEDED · 已收到结果$/ })).toBeVisible();
    await expect(panel.getByText(/第 1–99 轮 · 距上次压缩 99 轮/)).toBeVisible();
    await expect(panel.getByText('TURN_LIMIT', { exact: true })).toBeVisible();
    await expect(panel.getByText('198 条', { exact: false })).toBeVisible();
    await expect(panel.getByText('request-source-1', { exact: true })).toBeVisible();
    await expect(panel.getByText('request-source-2', { exact: true })).toBeVisible();
    await expect(panel.getByText('b'.repeat(64), { exact: true })).toBeVisible();
    await expect(panel.getByText('c'.repeat(64), { exact: true })).toBeVisible();
    await expect(panel.locator('.agent-run-reason')).toContainText('压缩摘要结构校验失败');
    await panel.getByText('查看压缩摘要', { exact: true }).click();
    await expect(panel.getByText('{"objective":"保留原始任务目标","requirements":[],"decisions":[],"completed":[],"active":[],"blocked":[],"failures":[],"unknowns":[],"unresolved":[],"nextSteps":[]}', { exact: true })).toBeVisible();
    expect(await page.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth)).toBe(true);
    await page.screenshot({ path: `qa/model-requests-${width === 430 ? 'narrow' : 'desktop'}.png`, fullPage: true });
  });

  test(`Agent 运行按状态筛选、稳定翻页并定位证据 ${width}px`, async ({ page }) => {
    await page.setViewportSize({ width, height: 1000 });
    await fixture(page, 'AWAITING_ACCEPTANCE');
    const requests: string[] = [];
    const modelRequests: string[] = [];
    await page.route('**/api/tasks/task-fixture/model-requests*', route => {
      modelRequests.push(new URL(route.request().url()).search);
      return route.fulfill({ json: { requests: [], cursor: 0, hasMore: false } });
    });
    const current = { id: 'run-current', taskId: 'task-fixture', sessionId: 'session-fixture', stage: 'implement', kind: 'IMPLEMENT', title: '完成接口实现', role: 'developer', attempt: 2, state: 'SUCCEEDED', createdAt: '2026-11-07T09:00:00Z', endedAt: '2026-11-07T09:00:02Z', elapsedMs: 2000, routeName: '测试路由', engine: 'API', model: 'fixture', readOnly: false, calls: 3, callUnit: 'API_REQUEST', inputVersion: 'input-version', resultVersion: 'result-version', evidenceId: 'evidence-fixture', reason: '执行已返回；人工验收独立记录。' };
    await page.route('**/api/tasks/task-fixture/agent-runs*', route => {
      const url = new URL(route.request().url()); requests.push(url.search);
      const failed = url.searchParams.get('state') === 'FAILED'; const older = Number(url.searchParams.get('before')) > 0;
      return route.fulfill({ json: { runs: [failed ? { ...current, id: 'failed-run', state: 'FAILED', reason: '<script>不能执行的纯文本</script>' } : older ? { ...current, id: 'run-old', title: '较早执行尝试', attempt: 1 } : current], cursor: older ? 1 : 30, hasMore: !older && !failed } });
    });
    await page.goto('/');
    await page.getByRole('button', { name: /验证恢复流程/ }).click();
    await page.getByRole('button', { name: 'Agent 运行', exact: true }).click();
    const panel = page.getByRole('region', { name: 'Agent 运行记录' });
    await expect(panel.getByText('完成接口实现', { exact: true })).toBeVisible();
    await expect(panel.getByText(/3 次 API 请求/)).toBeVisible();
    await panel.getByRole('button', { name: '加载更早运行' }).click();
    await expect(panel.getByText('较早执行尝试')).toBeVisible();
    await page.waitForTimeout(3200);
    await expect(panel.getByText('较早执行尝试')).toBeVisible();
    expect(requests.at(-1)).toContain('before=30');
    await panel.getByRole('button', { name: '返回最新运行' }).click();
    await expect(panel.getByText('完成接口实现', { exact: true })).toBeVisible();
    await panel.getByLabel('运行状态').selectOption('FAILED');
    await expect(panel.getByText('<script>不能执行的纯文本</script>')).toBeVisible();
    expect(await panel.locator('script').count()).toBe(0);
    await panel.getByLabel('运行状态').selectOption('');
    await expect(panel.getByText('完成接口实现', { exact: true })).toBeVisible();
    await panel.getByRole('button', { name: '查看模型请求', exact: true }).click();
    await expect(panel.getByRole('region', { name: '模型请求追踪' })).toBeVisible();
    await expect.poll(() => modelRequests.at(-1)).toContain('runId=run-current');
    await panel.getByRole('button', { name: '收起模型请求', exact: true }).click();
    await expect(panel.getByRole('region', { name: '模型请求追踪' })).toHaveCount(0);
    expect(await page.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth)).toBe(true);
    await page.screenshot({ path: `qa/agent-runs-${width === 430 ? 'narrow' : 'desktop'}.png`, fullPage: true });
    await panel.getByRole('button', { name: '查看关联证据' }).click();
    await expect(page.getByText('Fixture result: one check')).toBeVisible();
  });
}
