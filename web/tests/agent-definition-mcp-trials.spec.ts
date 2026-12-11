import { createHash, randomUUID } from 'node:crypto';
import { expect, test } from '@playwright/test';
import type { Locator, Page } from '@playwright/test';
import { requireCandidate, requireTrial, requireTrialMcpActions, requireTrialMcpOperationIdentities, requireTrialPreview } from '../src/agent-definition-candidates';
import type { DefinitionCandidate, DefinitionTrialPreview, TrialMcpBinding } from '../src/agent-definition-candidates';

const time = '2026-12-10T08:00:00Z';
const clone = <T>(value: T): T => JSON.parse(JSON.stringify(value));
function canonical(value: unknown): string {
  if (Array.isArray(value)) return `[${value.map(canonical).join(',')}]`;
  if (value && typeof value === 'object') return `{${Object.entries(value).sort(([left], [right]) => left.localeCompare(right)).map(([key, item]) => `${JSON.stringify(key)}:${canonical(item)}`).join(',')}}`;
  return JSON.stringify(value);
}
const hash = (value: unknown) => createHash('sha256').update(canonical(value)).digest('hex');

function mcpProtocol() {
  const project = { id: 'mcp-trial-project', name: 'MCP 候选试跑项目', path: 'fixture-local-files' };
  const route = { id: 'mcp-trial-route', name: 'MCP 试跑模型', engine: 'API', model: 'echo-tool-model', version: 2, enabled: true };
  const definition = { id: 'mcp-candidate-agent', version: 3, name: '固定 MCP 核查员', role: 'developer', instructions: '读取文件并写入试运行副本，再核对已选固定动作的原证据。', capabilities: ['mcp', 'read', 'write'], scope: ['**'], maxCalls: 6, enabled: true, projectId: project.id, routeId: route.id };
  const candidateId = randomUUID();
  const { id: _definitionId, version: _version, ...content } = definition;
  const candidate: DefinitionCandidate = { id: candidateId, requestId: candidateId, definitionId: definition.id, expectedBaseVersion: definition.version,
    protocolVersion: 4, source: 'EDIT', definition: clone(content), digest: hash(content), state: 'DRAFT', declaredCapabilities: definition.capabilities,
    unsupportedCapabilities: [], sequence: 1, createdAt: time };
  function binding(message: string): TrialMcpBinding {
    const fixedArguments = { message }, serverId = 'local-echo-server', name = 'echo';
    const actionKey = hash({ serverId, name, arguments: fixedArguments });
    return { serverId, serverName: '本机 echo 服务', name, actionKey, alias: `mcp_${actionKey.slice(0, 40)}`, fixedArguments,
      inputSchema: { type: 'object', properties: { message: { type: 'string' } }, required: ['message'], additionalProperties: false },
      identity: 'local-echo-identity', configVersion: 4, definitionVersion: 'echo-tools-v2', timeoutMs: 5000, allowedStageKinds: ['IMPLEMENT', 'REPAIR'] };
  }
  const bindings = [binding('完整固定参数 <script>literal echo</script>'), binding('第二项固定动作'), binding('已经登记的历史动作')];
  const samples = ['sample-mcp-a', 'sample-mcp-b'].map((id, index) => ({ id, title: `MCP 试跑样例 ${index + 1}`, state: 'PAUSED', projectId: project.id, version: 'a'.repeat(64), routeName: route.name, budget: { maxCalls: 30, usedCalls: 4, reserveCalls: 5 } }));
  const previews: Record<string, unknown>[] = [], starts: Record<string, unknown>[] = [], publications: Record<string, unknown>[] = [], optionReads: string[] = [];
  const trials = new Map<string, any>();
  const control = { authorizationVersion: 5, holdOptions: false, releaseOptions: null as (() => void) | null, loseStartOnce: false, conflictStartOnce: false,
    invalidOptions: null as ((value: any) => void) | null, invalidPreview: null as ((value: any) => void) | null, invalidDetail: null as ((value: any) => void) | null,
    businessError: false, unknown: false, stateFailure: false };
  const limits = { maxCalls: 8, maxDurationMs: 120000 }, before = { usedCalls: 2, committedDurationMs: 10000 };

  function options(taskId: string) {
    return { protocolVersion: 4, taskId, candidateId, candidateDigest: candidate.digest, mcpAuthorizationVersion: control.authorizationVersion,
      mcpBudgetLimits: clone(limits), mcpBudgetBefore: clone(before), actions: bindings.map((binding, index) => ({ ...clone(binding), selectable: index !== 2,
        disabledReason: index === 2 ? '固定 MCP 动作已在此根任务登记，请选择其他合法动作或样例' : '', operations: index === 2 ? [{ id: hash({ taskId, actionKey: binding.actionKey }), state: 'ACKNOWLEDGED', dispatchState: 'ACKNOWLEDGED', stopState: 'CONFIRMED' }] : [] })) };
  }
  function preview(taskId: string, body: any): DefinitionTrialPreview {
    const selected = [...(body.mcpActionKeys || [])].sort(), requested = body.permissions || ['read'];
    const inputs = { goal: '核查本地文件和固定 echo 回执', contract: { version: 3, confirmed: true, scope: ['**'], acceptance: ['原样例业务文件不受影响'], commands: ['node verify.mjs'], permissions: ['read', 'write', 'verify'] },
      baseline: 'b'.repeat(40), version: 'a'.repeat(64), workspace: 'fixture-local-files', context: [], workspaceSelection: null };
    return { protocolVersion: 4, candidateId, candidateDigest: candidate.digest, definitionId: definition.id, expectedBaseVersion: 3, taskId,
      inputs, inputVersion: inputs.version, inputDigest: hash(inputs), authorizationDigest: hash({ version: control.authorizationVersion }), previewDigest: hash({ taskId, body, auth: control.authorizationVersion }),
      route, permissions: { capabilities: requested, readScopeLayers: [['**'], ['**'], body.scope || ['**']], writeScopeLayers: [['**'], ['**'], body.scope || ['**']] },
      maxCalls: body.maxCalls || 1, declaredCapabilities: candidate.declaredCapabilities, unsupportedCapabilities: [], budget: clone(samples[0].budget), coverageNote: '只有原工具证据与完整成功的本次固定 MCP 动作覆盖能力。',
      rootAuthorizedCapabilities: ['read', 'write', 'verify', 'mcp'], mcpActionKeys: selected, mcpBindings: selected.map(key => clone(bindings.find(item => item.actionKey === key)!)),
      mcpAuthorizationVersion: control.authorizationVersion, mcpBudgetLimits: clone(limits), mcpBudgetBefore: clone(before) };
  }
  function trial(taskId: string, body: any) {
    const checked = preview(taskId, { candidateId, permissions: body.permissions, scope: body.scope, maxCalls: body.maxCalls, mcpActionKeys: body.mcpActionKeys });
    const trialId = `mcp-trial-${trials.size + 1}`, agentRunId = `run-${trialId}`, modelRequestId = `request-${trialId}`;
    const source = { taskId, projectId: project.id, rootTaskId: taskId, agentDefinitionTrialId: trialId, candidateId, candidateDigest: candidate.digest, agentRunId,
      taskExecutionId: `execution-${trialId}`, dispatchActionId: `dispatch-${trialId}`, workspaceWriteLeaseId: `write-${trialId}`,
      workerId: 'trial-worker', workerLeaseId: `worker-lease-${trialId}`, workerEpoch: 3, executionNodeId: 'local-node', deployment: 'LOCAL', executorPid: 1234,
      processStartedAt: time, corePid: 9876, repositoryBindingId: '', bindingVersion: 0, sessionId: '' };
    const operations = checked.mcpBindings!.map((binding, index) => ({ ...source, id: hash({ taskId, actionKey: binding.actionKey }), requestId: hash({ taskId, actionKey: binding.actionKey }),
      modelRequestId, toolCallId: `mcp-call-${index}`, stage: 'AGENT_DEFINITION_TRIAL', actorKind: 'AGENT_DEFINITION_TRIAL', depth: 0,
      serverId: binding.serverId, serverName: binding.serverName, tool: binding.name, alias: binding.alias, actionKey: binding.actionKey,
      identity: binding.identity, configVersion: binding.configVersion, definitionVersion: binding.definitionVersion, authorizationVersion: checked.mcpAuthorizationVersion,
      argumentHash: hash(binding.fixedArguments), toolArgumentsDigest: hash({}), timeoutMs: binding.timeoutMs,
      state: control.unknown ? 'UNKNOWN' : 'ACKNOWLEDGED', dispatchState: control.unknown ? 'UNKNOWN' : 'ACKNOWLEDGED', stopState: control.unknown ? 'UNCONFIRMED' : 'CONFIRMED',
      createdAt: time, completedAt: time, ...(control.unknown ? { error: '服务响应未确认' } : { localStoppedAt: time, result: { content: [{ type: 'text', text: binding.fixedArguments.message }], isError: control.businessError } }), transport: 'HTTP' }));
    const successful = !control.businessError && !control.unknown;
    const value: any = { ...checked, ...source, id: trialId, requestId: body.requestId || randomUUID(), state: control.unknown ? 'UNKNOWN' : control.businessError ? 'FAILED' : 'SUCCEEDED',
      createdAt: time, endedAt: time, routeSnapshot: route, budgetBefore: checked.budget, budgetAfter: { ...checked.budget, usedCalls: 6 },
      mcpOperations: operations, mcpBudgetAfter: { usedCalls: before.usedCalls + operations.length, committedDurationMs: before.committedDurationMs + operations.length * 5000 },
      coveredCapabilities: successful ? checked.permissions.capabilities : ['read', 'write'], publishable: successful && checked.permissions.capabilities.includes('mcp'),
      publishBlockedReason: successful ? '' : '固定 MCP 动作尚未全部成功收尾', sourceDigest: hash({ trialId }), cancelable: false, subtasks: [], collaborationSpawnedBefore: 0, collaborationSpawnedAfter: 0,
      evidenceId: `evidence-${trialId}`, evidence: { id: `evidence-${trialId}`, status: 'PASSED', kind: 'AGENT_DEFINITION_TRIAL', taskId, agentRunId, agentDefinitionTrialId: trialId,
        candidateId, candidateDigest: candidate.digest, inputVersion: checked.inputVersion, output: '原试跑文件与 echo 原结果', changedPaths: ['src/trial.txt'], workerId: source.workerId, workerLeaseId: source.workerLeaseId },
      requests: [{ ...source, id: modelRequestId, state: 'SUCCEEDED', createdAt: time, endedAt: time, sequence: 1, toolCallSources: operations.map(operation => ({ toolCallId: operation.toolCallId, toolName: operation.alias, argumentsDigest: hash({}) })), usage: { inputTokens: 13, outputTokens: 8 } }] };
    return value;
  }
  return { project, route, definition, candidate, bindings, samples, limits, before, previews, starts, publications, optionReads, trials, control, options, preview, trial };
}

async function fixture(page: Page) {
  const state = mcpProtocol(), errors: string[] = [];
  page.on('pageerror', error => errors.push(error.message));
  await page.route('**/workbench-config.json', intercepted => intercepted.fulfill({ json: { apiBaseUrl: '' } }));
  await page.route('**/api/**', async intercepted => {
    const request = intercepted.request(), url = new URL(request.url()), path = url.pathname;
    const send = (json: unknown, status = 200) => intercepted.fulfill({ json, status });
    if (path === '/api/state') return state.control.stateFailure ? send({ message: '核心状态暂不可读' }, 503)
      : send({ projects: [state.project], routes: [state.route], tasks: [], agentDefinitions: [state.definition], memories: [], profiles: [], system: { version: 'mcp-trial-fixture', storageHealthy: true } });
    if (path === '/api/agent-definition-candidates') return send({ candidates: [state.candidate], hasMore: false, next: 0 });
    if (path === `/api/agent-definition-candidates/${state.candidate.id}`) return send(state.candidate);
    if (path.endsWith('/samples')) return send({ tasks: state.samples });
    if (path.endsWith(`/agent-definition-candidates/${state.candidate.id}/trials`)) return send({ trials: [...state.trials.values()] });
    if (path.endsWith(`/agent-definition-candidates/${state.candidate.id}/publish`)) {
      const body = request.postDataJSON(); state.publications.push(body);
      const published = { ...state.candidate.definition, id: state.definition.id, version: 4 };
      Object.assign(state.definition, published);
      state.candidate.state = 'PUBLISHED'; state.candidate.publicationReceipt = { candidateId: state.candidate.id, trialId: body.trialId, definition: published };
      return send(state.candidate.publicationReceipt);
    }
    const taskMatch = path.match(/^\/api\/tasks\/([^/]+)\/agent-definition-trials(?:\/(mcp-actions|preview))?$/);
    if (taskMatch) {
      const taskId = taskMatch[1];
      if (taskMatch[2] === 'mcp-actions') {
        state.optionReads.push(taskId); const value = state.options(taskId); state.control.invalidOptions?.(value);
        if (state.control.holdOptions) { state.control.holdOptions = false; await new Promise<void>(resolve => { state.control.releaseOptions = resolve; }); }
        return send(value);
      }
      if (request.method() === 'GET') return send({ trials: [...state.trials.values()].filter(value => value.requestId === url.searchParams.get('requestId')) });
      const body = request.postDataJSON();
      if (taskMatch[2] === 'preview') {
        state.previews.push(body); const value = state.preview(taskId, body); state.control.invalidPreview?.(value); return send(value);
      }
      state.starts.push(body);
      if (state.control.conflictStartOnce) { state.control.conflictStartOnce = false; return send({ message: '原 MCP 授权版本或累计预算已变化' }, 409); }
      const value = state.trial(taskId, body); state.trials.set(value.id, value);
      if (state.control.loseStartOnce) { state.control.loseStartOnce = false; return intercepted.abort('connectionreset'); }
      return send(value);
    }
    const trialMatch = path.match(/^\/api\/agent-definition-trials\/([^/]+)$/);
    if (trialMatch) { const value = clone(state.trials.get(trialMatch[1])); state.control.invalidDetail?.(value); return send(value); }
    return send({});
  });
  return { ...state, errors };
}

async function openCandidate(page: Page, id: string) {
  await page.goto('/'); await expect(page.getByRole('button', { name: '本地核心已连接', exact: true })).toBeVisible();
  await page.getByRole('button', { name: '资源与设置', exact: true }).click(); await page.getByRole('button', { name: '动态副 Agent', exact: true }).click();
  await page.locator('.definition-candidate-row').filter({ hasText: id }).getByRole('button', { name: '查看候选与试运行' }).click();
  const dialog = page.getByRole('dialog', { name: '职责候选、试运行与发布' }); await expect(dialog.getByRole('region', { name: '不可变职责候选' })).toBeVisible(); return dialog;
}
async function selectMcp(dialog: Locator) {
  await dialog.getByLabel('试运行样例', { exact: true }).selectOption('sample-mcp-a');
  await dialog.getByRole('checkbox', { name: '修改（仅独立副本内）', exact: true }).check();
  await dialog.getByRole('checkbox', { name: '已确认的 MCP（真实外部固定动作）', exact: true }).check();
  await dialog.getByRole('button', { name: '读取当前固定 MCP 动作' }).click();
  const choices = dialog.getByRole('region', { name: '本次固定 MCP 动作选择' });
  await expect(choices.getByRole('checkbox', { name: '选择 本机 echo 服务 / echo', exact: true }).first()).toBeVisible(); return choices;
}
async function previewSelected(dialog: Locator) {
  const choices = await selectMcp(dialog); await choices.getByRole('checkbox', { name: '选择 本机 echo 服务 / echo', exact: true }).first().check();
  await dialog.getByRole('button', { name: '核对试运行输入与权限' }).click();
  await expect(dialog.getByRole('region', { name: '实际试运行预览' })).toBeVisible();
}
async function approveStart(dialog: Locator) {
  await dialog.getByRole('checkbox', { name: /^确认向上述路由发送样例/ }).check(); await dialog.getByRole('button', { name: '确认并开始真实试运行' }).click();
}

for (const width of [1440, 430]) {
  test(`v4 固定 MCP 显式选择、外部调用确认和原证据发布 ${width}px`, async ({ page }, info) => {
    await page.setViewportSize({ width, height: 1100 }); const state = await fixture(page), dialog = await openCandidate(page, state.candidate.id);
    const choices = await selectMcp(dialog), checkboxes = choices.getByRole('checkbox', { name: '选择 本机 echo 服务 / echo', exact: true });
    await expect(checkboxes).toHaveCount(3); for (let index = 0; index < 3; index++) await expect(checkboxes.nth(index)).not.toBeChecked();
    await expect(checkboxes.nth(2)).toBeDisabled(); await expect(choices).toContainText('不可选择：固定 MCP 动作已在此根任务登记');
    await expect(dialog.getByRole('button', { name: '核对试运行输入与权限' })).toBeDisabled();
    await expect(choices).toContainText('完整固定参数 <script>literal echo</script>'); await expect(choices.locator('script')).toHaveCount(0);
    await expect(choices).toContainText('配置 / 定义版本'); await expect(choices).toContainText('2 / 8 次'); await expect(choices).toContainText('10000 / 120000 毫秒');
    await checkboxes.first().check(); await checkboxes.nth(1).check(); await dialog.getByRole('button', { name: '核对试运行输入与权限' }).click();
    const preview = dialog.getByRole('region', { name: '实际试运行预览' }); await expect(preview).toContainText('真实外部调用'); await expect(preview).toContainText('已选 2 项');
    await expect(dialog.getByRole('button', { name: '确认并开始真实试运行' })).toBeDisabled(); expect(state.starts).toHaveLength(0);
    await approveStart(dialog); const result = dialog.getByRole('region', { name: '原固定 MCP 操作与累计预算' });
    await expect(result).toContainText('本试运行原登记 2 项'); await expect(result).toContainText('2 → 4 / 8 次'); await expect(result).toContainText('10000 → 20000 / 120000 毫秒');
    await expect(result).toContainText('ACKNOWLEDGED / CONFIRMED'); await expect(result).toContainText('trial-worker'); await expect(result).toContainText('原 MCP 服务结果');
    await expect.poll(() => page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true); await page.screenshot({ path: info.outputPath(`mcp-trial-${width}.png`) });
    await dialog.getByRole('checkbox', { name: /^已核对原结果、变化文件和能力覆盖/ }).check(); await dialog.getByRole('button', { name: '明确批准并发布职责' }).click();
    await expect(dialog.getByRole('region', { name: '原发布记录' })).toContainText('已发布职责 v4');
    expect(state.starts).toHaveLength(1); expect(state.publications).toHaveLength(1); expect(state.starts[0].mcpActionKeys).toEqual(state.bindings.slice(0, 2).map(binding => binding.actionKey).sort());
    expect(Object.keys(state.starts[0]).sort()).toEqual(['candidateId', 'confirmed', 'expectedPreviewDigest', 'maxCalls', 'mcpActionKeys', 'permissions', 'requestId', 'scope']); expect(state.errors).toEqual([]);
  });
}

test('v4 未请求 MCP 仍显式传空动作数组，且不自动读取授权', async ({ page }) => {
  const state = await fixture(page), dialog = await openCandidate(page, state.candidate.id);
  await dialog.getByLabel('试运行样例', { exact: true }).selectOption('sample-mcp-a'); await dialog.getByRole('button', { name: '核对试运行输入与权限' }).click();
  await expect(dialog.getByRole('region', { name: '冻结固定 MCP 预览' })).toContainText('已选 0 项'); await approveStart(dialog);
  await expect(dialog.getByRole('region', { name: '原固定 MCP 操作与累计预算' })).toContainText('本试运行原登记 0 项');
  expect(state.optionReads).toEqual([]); expect(state.previews[0].mcpActionKeys).toEqual([]); expect(state.starts[0].mcpActionKeys).toEqual([]);
  await expect(dialog.getByRole('button', { name: '明确批准并发布职责' })).toHaveCount(0);
});

test('动作、调用上限、文件范围和能力变化使原确认失效', async ({ page }) => {
  const state = await fixture(page), dialog = await openCandidate(page, state.candidate.id); await previewSelected(dialog);
  await dialog.getByRole('checkbox', { name: /^确认向上述路由发送样例/ }).check(); await dialog.getByLabel('本次最多调用', { exact: true }).fill('2');
  await expect(dialog.getByRole('region', { name: '实际试运行预览' })).toHaveCount(0);
  await dialog.getByRole('button', { name: '核对试运行输入与权限' }).click(); await expect(dialog.getByRole('checkbox', { name: /^确认向上述路由发送样例/ })).not.toBeChecked();
  await dialog.getByRole('region', { name: '本次固定 MCP 动作选择' }).getByRole('checkbox', { name: '选择 本机 echo 服务 / echo', exact: true }).nth(1).check();
  await expect(dialog.getByRole('region', { name: '实际试运行预览' })).toHaveCount(0);
  await dialog.getByLabel('试运行文件范围', { exact: true }).fill('src/**'); await expect(dialog.getByRole('checkbox', { name: '选择 本机 echo 服务 / echo', exact: true })).toHaveCount(0);
  await dialog.getByRole('checkbox', { name: '已确认的 MCP（真实外部固定动作）', exact: true }).uncheck(); await expect(dialog.getByRole('region', { name: '本次固定 MCP 动作选择' })).toHaveCount(0);
  expect(state.starts).toEqual([]);
});

test('切换样例丢弃迟到的 MCP 选项，不预选或发起试跑', async ({ page }) => {
  const state = await fixture(page), dialog = await openCandidate(page, state.candidate.id);
  await dialog.getByLabel('试运行样例', { exact: true }).selectOption('sample-mcp-a'); await dialog.getByRole('checkbox', { name: '已确认的 MCP（真实外部固定动作）', exact: true }).check();
  state.control.holdOptions = true; await dialog.getByRole('button', { name: '读取当前固定 MCP 动作' }).click(); await expect.poll(() => !!state.control.releaseOptions).toBe(true);
  await dialog.getByLabel('试运行样例', { exact: true }).selectOption('sample-mcp-b'); state.control.releaseOptions!();
  await expect(dialog.getByRole('checkbox', { name: '选择 本机 echo 服务 / echo', exact: true })).toHaveCount(0); await dialog.getByRole('button', { name: '读取当前固定 MCP 动作' }).click();
  await expect(dialog.getByRole('checkbox', { name: '选择 本机 echo 服务 / echo', exact: true }).first()).not.toBeChecked();
  expect(state.optionReads).toEqual(['sample-mcp-a', 'sample-mcp-b']); expect(state.starts).toEqual([]); expect(state.previews).toEqual([]);
});

test('启动 409 清除固定动作与确认，必须重新读取当前授权', async ({ page }) => {
  const state = await fixture(page), dialog = await openCandidate(page, state.candidate.id); await previewSelected(dialog); state.control.conflictStartOnce = true;
  await approveStart(dialog); await expect(dialog.getByRole('alert')).toContainText('原 MCP 授权版本或累计预算已变化');
  await expect(dialog.getByRole('region', { name: '实际试运行预览' })).toHaveCount(0); await expect(dialog.getByRole('checkbox', { name: '选择 本机 echo 服务 / echo', exact: true })).toHaveCount(0);
  expect(state.starts).toHaveLength(1); expect(state.trials.size).toBe(0); expect(state.publications).toEqual([]);
});

test('启动回执丢失只查原请求，关闭重开也不重发 MCP 试跑', async ({ page }) => {
  const state = await fixture(page); let dialog = await openCandidate(page, state.candidate.id); await previewSelected(dialog); state.control.loseStartOnce = true;
  await approveStart(dialog); await expect(dialog.getByRole('alert')).toContainText('启动回执未确认'); await expect(dialog.getByRole('button', { name: '查找原试运行' })).toBeVisible();
  await dialog.getByRole('button', { name: '查找原试运行' }).click(); await expect(dialog.getByRole('region', { name: '原固定 MCP 操作与累计预算' })).toContainText('本试运行原登记 1 项');
  await dialog.getByRole('button', { name: '关闭', exact: true }).click();
  await page.locator('.definition-candidate-row').filter({ hasText: state.candidate.id }).getByRole('button', { name: '查看候选与试运行' }).click(); dialog = page.getByRole('dialog', { name: '职责候选、试运行与发布' });
  await expect(dialog.getByRole('region', { name: '原固定 MCP 操作与累计预算' })).toContainText('本试运行原登记 1 项');
  expect(state.starts).toHaveLength(1); expect(state.publications).toEqual([]);
});

for (const stateKind of ['business-error', 'unknown'] as const) {
  test(`原 MCP ${stateKind} 展示业务结果与停止状态并阻止发布`, async ({ page }) => {
    const state = await fixture(page), dialog = await openCandidate(page, state.candidate.id); await previewSelected(dialog);
    state.control.businessError = stateKind === 'business-error'; state.control.unknown = stateKind === 'unknown'; await approveStart(dialog);
    const result = dialog.getByRole('region', { name: '原固定 MCP 操作与累计预算' }); await expect(result).toContainText(stateKind === 'business-error' ? '服务业务失败' : '结果待核对，不自动重放');
    await expect(result).toContainText(stateKind === 'business-error' ? 'CONFIRMED' : 'UNCONFIRMED'); await expect(dialog.getByRole('button', { name: '明确批准并发布职责' })).toHaveCount(0);
    expect(state.starts).toHaveLength(1); expect(state.publications).toEqual([]);
  });
}

test('详情轮询出现损坏原操作立即清除已可发布结果和确认', async ({ page }) => {
  const state = await fixture(page), dialog = await openCandidate(page, state.candidate.id); await previewSelected(dialog); await approveStart(dialog);
  await dialog.getByRole('checkbox', { name: /^已核对原结果、变化文件和能力覆盖/ }).check();
  state.control.invalidDetail = value => { value.mcpOperations[0].candidateDigest = 'f'.repeat(64); };
  await expect(dialog.getByRole('alert')).toContainText('固定 MCP 原操作与本次选定动作'); await expect(dialog.getByRole('region', { name: '原试运行结果' })).toHaveCount(0);
  await expect(dialog.getByRole('button', { name: '明确批准并发布职责' })).toHaveCount(0); expect(state.publications).toEqual([]);
});

test('页面隐藏与断连清除固定动作和试跑同意，不自动恢复确认', async ({ page }) => {
  const state = await fixture(page), dialog = await openCandidate(page, state.candidate.id); await previewSelected(dialog);
  await dialog.getByRole('checkbox', { name: /^确认向上述路由发送样例/ }).check();
  await page.evaluate(() => { window.dispatchEvent(new PageTransitionEvent('pagehide', { persisted: true })); window.dispatchEvent(new PageTransitionEvent('pageshow', { persisted: true })); window.dispatchEvent(new Event('offline')); window.dispatchEvent(new Event('online')); });
  await expect(dialog.getByRole('region', { name: '实际试运行预览' })).toHaveCount(0); await expect(dialog.getByRole('checkbox', { name: '选择 本机 echo 服务 / echo', exact: true })).toHaveCount(0);
  expect(state.starts).toEqual([]); expect(state.optionReads).toHaveLength(1);
});

test('核心状态读取失败时撤销已确认试跑，重连后需重新读取固定动作', async ({ page }) => {
  const state = await fixture(page), dialog = await openCandidate(page, state.candidate.id); await previewSelected(dialog);
  await dialog.getByRole('checkbox', { name: /^确认向上述路由发送样例/ }).check();
  state.control.stateFailure = true;
  await expect(page.getByRole('button', { name: '本地核心未连接', exact: true })).toBeVisible({ timeout: 10000 });
  await expect(dialog.getByRole('region', { name: '实际试运行预览' })).toHaveCount(0);
  await expect(dialog.getByRole('checkbox', { name: '选择 本机 echo 服务 / echo', exact: true })).toHaveCount(0);
  await expect(dialog.getByRole('button', { name: '读取当前固定 MCP 动作' })).toBeDisabled();
  state.control.stateFailure = false;
  await expect(page.getByRole('button', { name: '本地核心已连接', exact: true })).toBeVisible({ timeout: 10000 });
  await expect(dialog.getByRole('button', { name: '读取当前固定 MCP 动作' })).toBeEnabled();
  await expect(dialog.getByRole('button', { name: '核对试运行输入与权限' })).toBeDisabled();
  expect(state.starts).toEqual([]); expect(state.optionReads).toHaveLength(1); expect(state.errors).toEqual([]);
});

test('v4 严格解析接受根 mcp 派生而不要求篡改完成约定', async () => {
  const state = mcpProtocol(), candidate = requireCandidate(state.candidate), body = { permissions: ['read', 'write', 'mcp'], scope: ['**'], maxCalls: 2, mcpActionKeys: [state.bindings[0].actionKey] };
  const preview = requireTrialPreview(state.preview(state.samples[0].id, body), candidate, state.samples[0].id);
  expect(preview.inputs.contract.permissions).not.toContain('mcp'); expect(preview.rootAuthorizedCapabilities).toContain('mcp');
  const trial = requireTrial(state.trial(state.samples[0].id, body), candidate); await expect(requireTrialMcpOperationIdentities(trial)).resolves.toBe(trial);
});

const corruptPreview: [string, (value: any) => void][] = [
  ['缺动作数组', value => { delete value.mcpActionKeys; }], ['重复动作', value => { value.mcpActionKeys.push(value.mcpActionKeys[0]); }],
  ['别名代替动作', value => { value.mcpActionKeys[0] = value.mcpBindings[0].alias; }], ['绑定缺Schema', value => { delete value.mcpBindings[0].inputSchema; }],
  ['绑定别名冲突', value => { value.mcpBindings[0].alias = 'mcp_other'; }], ['授权版本无效', value => { value.mcpAuthorizationVersion = 0; }],
  ['预算字段缺失', value => { delete value.mcpBudgetBefore.committedDurationMs; }], ['累计超限', value => { value.mcpBudgetBefore.usedCalls = 9; }],
  ['能力缺write', value => { value.permissions.capabilities = ['read', 'mcp']; }], ['读写范围不全', value => { value.permissions.writeScopeLayers = [['src/**']]; }],
  ['未知协议', value => { value.protocolVersion = 5; }],
];
for (const [name, corrupt] of corruptPreview) {
  test(`v4 预览拒绝${name}`, async () => {
    const state = mcpProtocol(), value = state.preview(state.samples[0].id, { permissions: ['read', 'write', 'mcp'], scope: ['**'], mcpActionKeys: [state.bindings[0].actionKey] });
    corrupt(value); expect(() => requireTrialPreview(value, state.candidate, state.samples[0].id)).toThrow();
  });
}
const corruptOperation: [string, (value: any) => void][] = [
  ['缺操作数组', value => { delete value.mcpOperations; }], ['其他试跑', value => { value.mcpOperations[0].agentDefinitionTrialId = 'other-trial'; }],
  ['其他Worker代次', value => { value.mcpOperations[0].workerEpoch++; }], ['错误原模型请求', value => { value.mcpOperations[0].modelRequestId = 'missing-request'; }],
  ['非空原模型参数', value => { value.requests[0].toolCallSources[0].argumentsDigest = 'f'.repeat(64); }], ['错误原别名', value => { value.requests[0].toolCallSources[0].toolName = 'other_alias'; }],
  ['未选动作', value => { value.mcpOperations[0].actionKey = 'f'.repeat(64); }], ['重复操作', value => { value.mcpOperations.push(clone(value.mcpOperations[0])); }],
  ['错误工具版本', value => { value.mcpOperations[0].definitionVersion = 'other-definition'; }], ['停止未确认却覆盖', value => { value.mcpOperations[0].stopState = 'UNCONFIRMED'; }],
  ['业务失败却覆盖', value => { value.mcpOperations[0].result.isError = true; }], ['人工对账却覆盖', value => { value.mcpOperations[0].state = 'RECONCILED'; }],
  ['缺最终预算', value => { delete value.mcpBudgetAfter; }], ['错误预算增量', value => { value.mcpBudgetAfter.committedDurationMs++; }],
  ['错误结果数组', value => { value.mcpOperations[0].result.content = {}; }], ['字符串业务失败', value => { value.mcpOperations[0].result.isError = 'false'; }],
];
for (const [name, corrupt] of corruptOperation) {
  test(`v4 原操作拒绝${name}`, async () => {
    const state = mcpProtocol(), value = state.trial(state.samples[0].id, { permissions: ['read', 'write', 'mcp'], scope: ['**'], mcpActionKeys: [state.bindings[0].actionKey] });
    corrupt(value); expect(() => requireTrial(value, state.candidate)).toThrow();
  });
}

test('v4 校验根动作派生身份，拒绝格式合法但不属于原动作的操作编号', async () => {
  const state = mcpProtocol(), value = state.trial(state.samples[0].id, { permissions: ['read', 'write', 'mcp'], scope: ['**'], mcpActionKeys: [state.bindings[0].actionKey] });
  value.mcpOperations[0].id = 'f'.repeat(64); value.mcpOperations[0].requestId = value.mcpOperations[0].id;
  await expect(requireTrialMcpOperationIdentities(requireTrial(value, state.candidate))).rejects.toThrow('原操作身份');
});

for (const [name, corrupt] of [
  ['其他候选', (value: any) => { value.candidateId = randomUUID(); }], ['缺动作列表', (value: any) => { value.actions = null; }],
  ['已登记动作可选', (value: any) => { value.actions[2].selectable = true; value.actions[2].disabledReason = ''; }],
  ['损坏原停止状态', (value: any) => { value.actions[2].operations[0].stopState = true; }],
  ['重复动作', (value: any) => { value.actions.push(clone(value.actions[0])); }],
] as [string, (value: any) => void][]) {
  test(`v4 只读动作选项拒绝${name}`, async () => {
    const state = mcpProtocol(), value = state.options(state.samples[0].id); corrupt(value);
    expect(() => requireTrialMcpActions(value, state.candidate, state.samples[0].id)).toThrow();
  });
}
