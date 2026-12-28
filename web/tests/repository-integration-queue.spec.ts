import { expect, test, type Locator, type Page } from '@playwright/test';
import { openWorkspaceTask, workspaceFixture } from './fixtures/workspaces';

const version = 'a'.repeat(64), queueKey = 'repository-identity-fixture';
const literalPath = `src/${'目录 和空格_'.repeat(25)}/<script>literal</script>.tsx`;
const changes = [{ path: literalPath, beforeExists: true, afterExists: true }, { path: ' 删除\t文件\n.txt ', beforeExists: true, afterExists: false }];

function selectionDigest(paths: string[]) {
  return (paths.length === 2 ? 'b' : paths.includes(literalPath) ? 'c' : 'e').repeat(64);
}
function validationReceipt(paths: string[], status: string) {
  const common = { selectionDigest: selectionDigest(paths), remainingCalls: 4, commandCount: 2, routeName: '测试复审模型', status };
  if (status === 'NOT_RUN') return common;
  return { ...common, taskId: 'validation-1', paths, version: 'd'.repeat(64), usedCalls: 1,
    verification: status === 'APPROVED' ? 'PASSED' : 'NOT_RUN', review: status === 'APPROVED' ? 'APPROVED' : 'NOT_RUN' };
}

async function fixture(page: Page) {
  const original = await workspaceFixture(page);
  original.task.integrationQueueProtocolVersion = 1; original.task.state = 'COMPLETED';
  const target = { sourcePath: original.task.execution.sourcePath, source: { ...original.task.workspaceSelection.source } };
  const recoveryBindings = [
    { id: 'binding-a', name: '当前项目绑定', path: target.sourcePath, version: 1 },
    { id: 'alias-binding', name: '同仓库别名绑定', path: target.sourcePath, version: 3 },
  ];
  const candidate = (index: number): any => ({ id: `candidate-${index}`, queuePosition: index, queueKey, repositoryBindingId: index === 1 ? 'binding-a' : 'alias-binding',
    taskId: index === 1 ? original.task.id : 'another-task', state: 'PENDING', reason: '', sourcePath: target.sourcePath, targetSnapshot: structuredClone(target), changedPaths: structuredClone(changes), adoptedPaths: [], recoveryBindings: structuredClone(recoveryBindings) });
  const recoveryTarget = { ...structuredClone(target), sourcePath: 'D:/repositories/rebound-original', source: { ...target.source, version: 'c'.repeat(64) } };
  const settings: any = { candidates: [candidate(1), candidate(2)], blockingCandidates: [], recoveryBindings, currentTarget: target,
    reconciliationTargets: { 'alias-binding': recoveryTarget }, listStatus: 200, adoptStatus: 200, skipStatus: 200, reconcileStatus: 200 };
  const requests: { path: string; method: string; body?: any }[] = [], gates = new Map<string, Promise<void>>(), returned: string[] = [];
  async function respond(route: any, key: string, value: unknown, status = 200) {
    const captured = structuredClone(value);
    if (gates.has(key)) await gates.get(key);
    await route.fulfill({ status, json: captured }).catch(() => {}); returned.push(key);
  }
  await page.route('**/api/**', async route => {
    const request = route.request(), url = new URL(request.url()), prefix = url.pathname.slice(0, url.pathname.indexOf('/api'));
    const path = url.pathname.slice(url.pathname.indexOf('/api'));
    if (prefix && path === '/api/state') return route.fulfill({ json: { projects: [original.bindings[0] && { id: original.task.projectId, name: '新连接同名项目', path: target.sourcePath }],
      tasks: [original.task], routes: [original.task.routeSnapshot], profiles: [], memories: [], system: { storageHealthy: true } } });
    if (path === '/api/tasks/validation-1/cancel') {
      requests.push({ path, method: request.method(), body: request.postDataJSON() });
      settings.validationStatus = 'CANCELLED';
      return respond(route, ':CANCEL', { state: 'CANCELLING' });
    }
    if (!path.startsWith('/api/repository-integration-queue')) return route.fallback();
    const body = request.method() === 'POST' ? request.postDataJSON() : undefined;
    requests.push({ path: url.pathname + url.search, method: request.method(), ...(body ? { body } : {}) });
    if (path === '/api/repository-integration-queue') {
      const after = Number(url.searchParams.get('after') || 0), matching = settings.candidates.filter((item: any) => item.queuePosition > after), candidates = matching.slice(0, settings.pageSize || 50);
      const value = { queueKey, bindingId: url.searchParams.get('bindingId'), candidates, blockingCandidates: settings.blockingCandidates,
        recoveryBindings: settings.recoveryBindings, hasMore: matching.length > candidates.length, total: settings.candidates.length, nextPosition: candidates.at(-1)?.queuePosition || after };
      return respond(route, `${prefix}:LIST`, settings.listStatus === 200 ? settings.malformedList ? settings.malformedList(structuredClone(value)) : value : { message: '整合队列暂不可读' }, settings.listStatus);
    }
    const id = decodeURIComponent(path.split('/')[3]), item = [...settings.candidates, ...settings.blockingCandidates].find((item: any) => item.id === id);
    if (path.endsWith('/reconciliation-preview')) {
      const bindingId = url.searchParams.get('bindingId'), binding = (item?.recoveryBindings || settings.recoveryBindings).find((candidateBinding: any) => candidateBinding.id === bindingId);
      const value = { candidateId: id, state: 'ADOPTION_UNKNOWN', resolution: 'CLOSE_REMAINING_WITHOUT_WRITING', binding, currentTarget: settings.reconciliationTargets?.[bindingId] || settings.currentTarget,
        attempt: { id: 'original-unknown-attempt', candidateId: id, state: 'UNKNOWN', paths: changes.map(item => item.path), attemptedPaths: [literalPath], writtenPaths: [literalPath] } };
      return respond(route, `${prefix}:RECONCILIATION`, settings.malformedReconciliation ? settings.malformedReconciliation(structuredClone(value)) : value);
    }
    if (path.endsWith('/reconcile')) {
      if (settings.reconcileStatus !== 200) return respond(route, `${prefix}:RECONCILE`, { message: '目标仓库在人工核对后已变化，请刷新原现场' }, settings.reconcileStatus);
      item.state = 'SKIPPED'; return respond(route, `${prefix}:RECONCILE`, { candidate: item, state: 'SKIPPED', filesWritten: false });
    }
    if (path.endsWith('/files')) {
      const beforeText = 'const original = "<script>原样文本</script>";\n', afterText = 'const result = "<img src=x>";\n' + 'very-long-literal-'.repeat(100);
      const content = (text: string) => ({ exists: true, sha256: 'e'.repeat(64), bytes: Buffer.byteLength(text), format: 'UTF8_TEXT', text });
      const value = { candidateId: id, path: url.searchParams.get('path'), before: content(beforeText), after: content(afterText) };
      return respond(route, `${prefix}:FILE`, settings.malformedFile ? settings.malformedFile(value) : value);
    }
    if (path.endsWith('/validate') || path.endsWith('/validation')) {
      const start = path.endsWith('/validate');
      if (start) settings.activePaths = body.paths;
      const status = start ? settings.startStatus || 'QUEUED' : settings.validationStatus || 'APPROVED';
      const value = validationReceipt(settings.activePaths, status);
      return respond(route, start ? ':START' : ':POLL', settings.alterValidation?.(value, start) ?? value);
    }
    if (path.endsWith('/preview') || path.endsWith('/selection-preview')) {
      const head = settings.candidates.find((item: any) => !['ADOPTED', 'SKIPPED', 'NO_CHANGES'].includes(item.state));
      const eligible = ['PENDING', 'READY', 'PARTIALLY_ADOPTED'].includes(item.state), blocked = eligible && head?.id !== id;
      const result = { candidate: item, state: blocked ? 'BLOCKED' : eligible ? 'READY' : item.state, canAdopt: eligible && !blocked,
        conflicts: [], fileConflicts: [], adoptablePaths: eligible ? item.changedPaths.map((change: any) => change.path) : [],
        currentTarget: settings.currentTarget, blockerCandidateId: blocked ? head.id : '', codeBlockAdoption: 'UNSUPPORTED' };
      const selection = path.endsWith('/selection-preview');
      if (settings.requireValidation) {
        const selectedPaths = selection ? body.paths : result.adoptablePaths;
        const validation = validationReceipt(selectedPaths, settings.previewStatus || 'NOT_RUN');
        const semanticWarnings = selectedPaths.length === 1 ? [{ resource: '子项目', reason: '目标锁文件与本次所选依赖不一致' }] : [];
        Object.assign(result, { canSelect: result.canAdopt, canAdopt: result.canAdopt && validation.status === 'APPROVED',
          selectedPaths, combinationValidation: 'REQUIRED', selectionDigest: validation.selectionDigest, validation, semanticWarnings });
        if (!selection) settings.activePaths = selectedPaths;
      }
      const key = selection ? `:SELECTION-${body.paths.length}` : `${prefix}:PREVIEW`;
      return respond(route, key, settings.malformedPreview ? settings.malformedPreview(structuredClone(result), selection) : result);
    }
    if (path.endsWith('/adopt')) {
      if (settings.adoptStatus !== 200) {
        if (settings.adoptionUnknown) item.state = 'ADOPTION_UNKNOWN';
        return respond(route, `${prefix}:ADOPT`, { message: settings.adoptionUnknown ? '写入结果未知，保留现场供核对' : '目标仓库已变化，请重新预览' }, settings.adoptStatus);
      }
      item.adoptedPaths.push(...body.paths);
      item.changedPaths = item.changedPaths.filter((change: any) => !body.paths.includes(change.path));
      item.state = item.changedPaths.length ? 'PARTIALLY_ADOPTED' : 'ADOPTED';
      settings.currentTarget = { ...target, source: { ...target.source, version: 'd'.repeat(64) } }; item.targetSnapshot = structuredClone(settings.currentTarget);
      const result = { candidate: item, state: item.state };
      if (settings.requireValidation) {
        const receipt = { version: settings.currentTarget.source.version, selectionDigest: body.selectionDigest,
          validationTaskId: body.validationTaskId, taskExecutionId: 'execution-1', preparationOperationId: 'prepare-1', verificationEvidenceIds: ['check-1', 'check-2'],
          reviewEvidenceId: 'review-1', reviewAgentRunId: 'reviewer-1' };
        Object.assign(result, { target: { version: receipt.version, snapshot: settings.currentTarget, writtenPaths: body.paths }, combinationEvidence: receipt,
          selectionDigest: receipt.selectionDigest, revalidation: 'PASSED' });
      }
      return respond(route, `${prefix}:ADOPT`, settings.alterAdoption?.(result) ?? result);
    }
    if (path.endsWith('/skip')) {
      if (settings.skipStatus !== 200) return respond(route, `${prefix}:SKIP`, { message: '候选状态已变化，请先刷新' }, settings.skipStatus);
      item.state = 'SKIPPED'; return respond(route, `${prefix}:SKIP`, item);
    }
    return route.fulfill({ status: 404, json: {} });
  });
  return { ...original, settings, requests, queueGates: gates, returned };
}
async function open(page: Page) {
  await openWorkspaceTask(page); await page.getByRole('button', { name: '仓库整合', exact: true }).click();
  return page.getByRole('region', { name: '仓库整合队列', exact: true });
}
async function inspect(panel: Locator, id = 'candidate-1') {
  await panel.getByRole('region', { name: '整合候选列表', exact: true }).getByRole('button').filter({ has: panel.page().getByText(id, { exact: true }) }).click();
  await expect(panel.getByRole('region', { name: '整合候选预览', exact: true }).getByRole('heading', { name: /^候选 #/ })).toBeVisible();
}
function confirm(panel: Locator, count: number) { return panel.getByRole('checkbox', { name: new RegExp(`确认将所选 ${count} 个文件采纳到原项目`) }); }
function posts(source: Awaited<ReturnType<typeof fixture>>) { return source.requests.filter(item => item.method === 'POST'); }

async function validationPanel(page: Page, settings: Record<string, unknown> = {}) {
  const source = await fixture(page);
  Object.assign(source.settings, { requireValidation: true }, settings);
  const panel = await open(page);
  await inspect(panel);
  return { source, panel, files: panel.locator('.integration-paths input'),
    validate: panel.getByRole('button', { name: '验证所选组合并独立复审' }),
    adopt: panel.getByRole('button', { name: '采纳选中文件', exact: true }) };
}

for (const width of [1440, 430]) test(`局部采纳按所选组合重算预警、独立复审与绑定写入 ${width}px`, async ({ page }, info) => {
  await page.setViewportSize({ width, height: 1100 });
  const { source, panel, files, validate, adopt } = await validationPanel(page);
  await expect(confirm(panel, 2)).toBeDisabled(); await expect(adopt).toBeDisabled();
  await expect(panel).toContainText('2 条必要命令'); await expect(panel).toContainText('测试复审模型');
  await files.last().uncheck();
  await expect(panel).toContainText('目标锁文件与本次所选依赖不一致');
  await expect(confirm(panel, 1)).toBeDisabled();
  await validate.click();
  await expect(panel).toContainText('验证排队中'); await expect(files.last()).toBeDisabled();
  await expect(panel).toContainText('验证与独立复审通过');
  await expect(confirm(panel, 1)).not.toBeChecked(); await expect(adopt).toBeDisabled();
  await confirm(panel, 1).check(); await expect(adopt).toBeEnabled();
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true);
  await page.screenshot({ path: info.outputPath(`integration-approved-${width}.png`), fullPage: true });
  await adopt.click(); await expect(panel.locator('.checkpoint-choice').first()).toContainText('部分采纳');
  const candidatePath = '/api/repository-integration-queue/candidate-1';
  const selection = { paths: [literalPath], expectedTargetVersion: version };
  const validation = { ...selection, selectionDigest: selectionDigest(selection.paths) };
  expect(posts(source)).toEqual([
    { method: 'POST', path: `${candidatePath}/selection-preview`, body: selection },
    { method: 'POST', path: `${candidatePath}/validate`, body: validation },
    { method: 'POST', path: `${candidatePath}/adopt`, body: { ...validation, confirmReview: true, validationTaskId: 'validation-1' } },
  ]);
  expect(source.requests.some(item => item.path === `${candidatePath}/validation?selectionDigest=${validation.selectionDigest}`)).toBe(true);
  expect(source.errors).toEqual([]);
});

test('改变已批准的选择立即清除确认，迟到的单选预览不能覆盖新组合', async ({ page }) => {
  const { source, panel, files, validate, adopt } = await validationPanel(page, { previewStatus: 'APPROVED' });
  await confirm(panel, 2).check(); await expect(adopt).toBeEnabled();
  source.settings.previewStatus = 'NOT_RUN';
  let release!: () => void;
  source.queueGates.set(':SELECTION-1', new Promise<void>(resolve => { release = resolve; }));
  await files.last().uncheck(); await expect(panel).toContainText('正在核对所选文件');
  await expect(confirm(panel, 1)).toBeDisabled(); await expect(adopt).toBeDisabled();
  await files.last().check(); await expect(validate).toBeEnabled();
  release(); await expect.poll(() => source.returned).toContain(':SELECTION-1');
  await expect(panel).not.toContainText('目标锁文件与本次所选依赖不一致');
  await expect(confirm(panel, 2)).not.toBeChecked(); await expect(confirm(panel, 2)).toBeDisabled();
  expect(posts(source).map(item => item.body.paths.length)).toEqual([1, 2]);
});

test('空选择清除旧验证，组合预览不一致后可重新选择', async ({ page }) => {
  const { source, panel, files, validate, adopt } = await validationPanel(page);
  source.settings.malformedPreview = (value: any) => ({ ...value, selectedPaths: [changes[1].path] });
  await files.last().uncheck(); await expect(panel).toContainText('组合预览与当前选择不一致');
  await expect(adopt).toBeDisabled(); await expect(validate).toHaveCount(0);
  await files.first().uncheck(); await expect(confirm(panel, 0)).toBeDisabled();
  source.settings.malformedPreview = undefined;
  await files.last().check(); await expect(validate).toBeEnabled();
  await expect(panel).not.toContainText('组合预览与当前选择不一致');
  expect(posts(source).map(item => item.body.paths)).toEqual([[literalPath], [changes[1].path]]);
});

for (const status of ['FAILED', 'CANCELLED', 'UNKNOWN', 'INVALIDATED']) test(`组合验证 ${status} 时禁止写入并保留人工处理入口`, async ({ page }) => {
  const { source, panel, files, validate, adopt } = await validationPanel(page, { validationStatus: status });
  await validate.click();
  if (status === 'CANCELLED') await panel.getByRole('button', { name: '取消组合验证' }).click();
  const labels: Record<string, string> = { FAILED: '验证或复审未通过', CANCELLED: '已取消', UNKNOWN: '结果待核对', INVALIDATED: '证据已失效' };
  await expect(panel.getByRole('region', { name: '组合验证与复审' })).toContainText(labels[status]);
  await expect(confirm(panel, 2)).toBeDisabled(); await expect(adopt).toBeDisabled();
  if (status === 'UNKNOWN') await expect(validate).toHaveCount(0);
  else { await expect(files.first()).toBeEnabled(); await expect(validate).toBeEnabled(); }
  expect(posts(source).map(item => item.path)).toEqual(['/api/repository-integration-queue/candidate-1/validate',
    ...(status === 'CANCELLED' ? ['/api/tasks/validation-1/cancel'] : [])]);
});

test('原任务预算耗尽不可启动复审', async ({ page }) => {
  const { source, panel, validate, adopt } = await validationPanel(page, {
    malformedPreview: (value: any) => ({ ...value, validation: { ...value.validation, remainingCalls: 0 } }),
  });
  await expect(panel).toContainText('原任务预算已用完'); await expect(validate).toBeDisabled();
  await expect(adopt).toBeDisabled(); expect(posts(source)).toEqual([]);
});

for (const invalid of ['selectionDigest', 'version', 'paths', 'review', 'taskId', 'commandCount']) test(`组合复审返回错误 ${invalid} 禁止采纳，轮询不重复派发`, async ({ page }) => {
  const { source, panel, validate } = await validationPanel(page, {
    alterValidation: (value: any, start: boolean) => start ? value : { ...value, [invalid]: invalid === 'selectionDigest' ? 'f'.repeat(64) : 'wrong' },
  });
  await validate.click(); await expect(panel).toContainText('组合验证回执与当前选择不一致');
  await expect(confirm(panel, 2)).toHaveCount(0);
  expect(posts(source).map(item => item.path)).toEqual(['/api/repository-integration-queue/candidate-1/validate']);
});

for (const invalid of ['selectionDigest', 'validationTaskId', 'version', 'verificationEvidenceIds', 'reviewEvidenceId', 'reviewAgentRunId', 'taskExecutionId', 'preparationOperationId']) test(`采纳结果的 ${invalid} 无效则清除确认并提示核对`, async ({ page }) => {
  const { source, panel, adopt } = await validationPanel(page, { previewStatus: 'APPROVED',
    alterAdoption: (value: any) => ({ ...value, combinationEvidence: { ...value.combinationEvidence, [invalid]: undefined } }),
  });
  await confirm(panel, 2).check(); await adopt.click();
  await expect(panel).toContainText('采纳结果与已复审的组合版本不一致');
  await expect(confirm(panel, 2)).toHaveCount(0);
  expect(posts(source).map(item => item.path)).toEqual(['/api/repository-integration-queue/candidate-1/adopt']);
});

for (const width of [1440, 430]) test(`文件前态冲突保留诊断并允许采纳其他文件 ${width}px`, async ({ page }, info) => {
  await page.setViewportSize({ width, height: 1100 }); const source = await fixture(page);
  source.settings.malformedPreview = (value: any) => ({ ...value, adoptablePaths: [changes[1].path],
    fileConflicts: [{ path: literalPath, reason: '原项目文件与任务起始分支的内容不同' }] });
  const panel = await open(page); await inspect(panel);
  const paths = panel.locator('.integration-paths input');
  await expect(paths.nth(0)).toBeDisabled(); await expect(paths.nth(0)).not.toBeChecked();
  await expect(paths.nth(1)).toBeEnabled(); await expect(paths.nth(1)).toBeChecked();
  await expect(panel).toContainText('原项目文件与任务起始分支的内容不同');
  await expect(panel).toContainText('可先采纳其余通过预检的文件');
  await confirm(panel, 1).check(); await expect(panel.getByRole('button', { name: '采纳选中文件', exact: true })).toBeEnabled();
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true);
  await page.screenshot({ path: info.outputPath(`integration-file-conflict-${width}.png`), fullPage: true });
  await panel.getByRole('button', { name: '采纳选中文件', exact: true }).click();
  await expect(panel.locator('.checkpoint-choice').first()).toContainText('部分采纳');
  expect(posts(source)[0].body.paths).toEqual([changes[1].path]); expect(source.errors).toEqual([]);
});

for (const bad of ['foreign-path', 'duplicate-path', 'conflicted-path', 'empty-adoptable']) test(`文件预检响应 ${bad} 不一致时禁止采纳`, async ({ page }) => {
  const source = await fixture(page);
  source.settings.malformedPreview = (value: any) => ({ ...value,
    adoptablePaths: bad === 'foreign-path' ? ['foreign.txt'] : bad === 'duplicate-path' ? [literalPath, literalPath] : bad === 'empty-adoptable' ? [] : [literalPath],
    fileConflicts: bad === 'conflicted-path' ? [{ path: literalPath, reason: '原文件已变化' }] : [] });
  const panel = await open(page);
  await panel.locator('.checkpoint-choice').first().click();
  await expect(panel.getByRole('alert')).toContainText('预览与所选队列项不一致');
  await expect(panel.getByRole('button', { name: '采纳选中文件', exact: true })).toHaveCount(0);
  expect(posts(source)).toEqual([]); expect(source.errors).toEqual([]);
});

test('旧核心没有协议时不提供整合入口或调用新路由', async ({ page }) => {
  const source = await fixture(page); delete source.task.integrationQueueProtocolVersion;
  await openWorkspaceTask(page); await expect(page.getByRole('button', { name: '仓库整合', exact: true })).toHaveCount(0);
  expect(source.requests).toEqual([]); expect(source.errors).toEqual([]);
});

for (const width of [1440, 430]) {
  test(`按文件确认、部分采纳和剩余队首结果 ${width}px`, async ({ page }, info) => {
    await page.setViewportSize({ width, height: 1100 }); const source = await fixture(page), panel = await open(page);
    await expect(panel.locator('.checkpoint-choice')).toHaveCount(2); await expect(panel).toContainText('来自同仓库其他绑定');
    await inspect(panel); await expect(panel.locator('.integration-paths code').first()).toHaveText(literalPath);
    expect(await panel.locator('script,img').count()).toBe(0); await expect(panel.getByRole('button', { name: '采纳选中文件', exact: true })).toBeDisabled();
    await confirm(panel, 2).check(); await expect(panel.getByRole('button', { name: '采纳选中文件', exact: true })).toBeEnabled();
    await panel.locator('.integration-paths input').nth(1).uncheck(); await expect(confirm(panel, 1)).not.toBeChecked();
    await expect(panel.getByRole('button', { name: '采纳选中文件', exact: true })).toBeDisabled(); await confirm(panel, 1).check();
    expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true);
    await page.screenshot({ path: info.outputPath(`integration-before-adopt-${width}.png`), fullPage: true });
    await panel.getByRole('button', { name: '采纳选中文件', exact: true }).click();
    await expect(panel.locator('.checkpoint-choice').first()).toContainText('部分采纳');
    expect(posts(source)).toEqual([{ method: 'POST', path: '/api/repository-integration-queue/candidate-1/adopt', body: { expectedTargetVersion: version, paths: [literalPath], confirmReview: true } }]);
    await inspect(panel, 'candidate-2'); await expect(panel).toContainText('请先处理前序候选'); await expect(panel.getByRole('button', { name: '采纳选中文件', exact: true })).toBeDisabled();
    await inspect(panel); await expect(panel).toContainText('此前已采纳 1 个文件'); await expect(panel.locator('.integration-paths code')).toHaveText([changes[1].path]);
    await confirm(panel, 1).check(); await panel.getByRole('button', { name: '采纳选中文件', exact: true }).click();
    await expect(panel.locator('.checkpoint-choice').first()).toContainText('已采纳'); expect(posts(source)).toHaveLength(2);
    expect(posts(source)[1].body).toEqual({ expectedTargetVersion: 'd'.repeat(64), paths: [changes[1].path], confirmReview: true }); expect(source.errors).toEqual([]);
  });

  test(`前序候选与跳过原因需要分别确认 ${width}px`, async ({ page }) => {
    await page.setViewportSize({ width, height: 1100 }); const source = await fixture(page), panel = await open(page); await inspect(panel, 'candidate-2');
    await expect(panel.getByRole('button', { name: '采纳选中文件', exact: true })).toBeDisabled();
    await expect(panel.getByRole('checkbox', { name: /确认跳过此候选/ })).toBeDisabled();
    await panel.getByLabel('跳过原因', { exact: true }).fill('由用户保留另一份实现 <script>literal</script>');
    await expect(panel.getByRole('button', { name: '确认跳过', exact: true })).toBeDisabled();
    await panel.getByRole('checkbox', { name: /确认跳过此候选/ }).check(); await panel.getByLabel('跳过原因', { exact: true }).fill('经人工核对后保留另一份实现');
    await expect(panel.getByRole('checkbox', { name: /确认跳过此候选/ })).not.toBeChecked();
    await panel.getByRole('checkbox', { name: /确认跳过此候选/ }).check(); await panel.getByRole('button', { name: '确认跳过', exact: true }).click();
    await expect(panel.locator('.checkpoint-choice').nth(1)).toContainText('已跳过');
    expect(posts(source)).toEqual([{ method: 'POST', path: '/api/repository-integration-queue/candidate-2/skip', body: { note: '经人工核对后保留另一份实现' } }]);
    expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true); expect(source.errors).toEqual([]);
  });
}

for (const state of ['ADOPTING', 'ADOPTION_UNKNOWN', 'ADOPTED', 'NO_CHANGES']) test(`采纳状态 ${state} 禁止重复写入或跳过`, async ({ page }) => {
  const source = await fixture(page); source.settings.candidates[0].state = state;
  if (state === 'NO_CHANGES') source.settings.candidates[0].changedPaths = [];
  const panel = await open(page); await inspect(panel); await expect(panel.getByRole('button', { name: '采纳选中文件', exact: true })).toBeDisabled();
  await expect(panel.getByRole('button', { name: '确认跳过', exact: true })).toHaveCount(0); expect(posts(source)).toEqual([]); expect(source.errors).toEqual([]);
});

test('HEAD或暂存区变化即使内容指纹相同也禁止采纳', async ({ page }) => {
  const source = await fixture(page); source.settings.currentTarget = { ...source.settings.currentTarget, source: { ...source.settings.currentTarget.source, index: 'f'.repeat(64) } };
  const panel = await open(page); await inspect(panel); await expect(panel.getByRole('alert')).toContainText('提交、暂存区或工作树已变化');
  await expect(confirm(panel, 2)).toBeDisabled(); await expect(panel.getByRole('button', { name: '采纳选中文件', exact: true })).toBeDisabled(); expect(posts(source)).toEqual([]);
});

for (const width of [1440, 430]) test(`前后文件内容原样展示与重新确认 ${width}px`, async ({ page }, info) => {
  await page.setViewportSize({ width, height: 1100 }); const source = await fixture(page), panel = await open(page); await inspect(panel); await confirm(panel, 2).check();
  await panel.getByRole('button', { name: `查看内容 · ${literalPath}`, exact: true }).click();
  const file = panel.getByRole('region', { name: '候选文件内容', exact: true });
  await expect(file.getByRole('region', { name: '任务开始时', exact: true }).locator('pre')).toHaveText('const original = "<script>原样文本</script>";\n');
  await expect(file.getByRole('region', { name: '任务完成后', exact: true }).locator('pre')).toContainText('const result = "<img src=x>";');
  await expect(confirm(panel, 2)).not.toBeChecked(); expect(await file.locator('script,img').count()).toBe(0);
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true);
  await page.screenshot({ path: info.outputPath(`integration-content-${width}.png`), fullPage: true });
  expect(source.requests.find(item => item.path.includes('/files?'))?.path).toBe(`/api/repository-integration-queue/candidate-1/files?path=${encodeURIComponent(literalPath)}`);
  await panel.getByRole('button', { name: '关闭文件内容', exact: true }).click(); await expect(file).toHaveCount(0); expect(posts(source)).toEqual([]); expect(source.errors).toEqual([]);
});

for (const format of ['BINARY', 'TOO_LARGE', 'ABSENT']) test(`文件预览 ${format} 显示保存范围与摘要`, async ({ page }) => {
  const source = await fixture(page); source.settings.malformedFile = (value: any) => ({ ...value, after: { exists: format !== 'ABSENT', sha256: format === 'ABSENT' ? '' : 'f'.repeat(64), bytes: format === 'ABSENT' ? 0 : 70_000, format } });
  const panel = await open(page); await inspect(panel); await panel.getByRole('button', { name: `查看内容 · ${literalPath}`, exact: true }).click();
  const after = panel.getByRole('region', { name: '任务完成后', exact: true });
  await expect(after).toContainText(format === 'ABSENT' ? '此时文件不存在' : format === 'BINARY' ? '二进制文件' : '文件超过 64 KiB');
  await expect(after.locator('pre')).toHaveCount(0); expect(posts(source)).toEqual([]); expect(source.errors).toEqual([]);
});

test('文件预览候选不匹配时清除原确认并显示错误', async ({ page }) => {
  const source = await fixture(page); source.settings.malformedFile = (value: any) => ({ ...value, candidateId: 'other-candidate' });
  const panel = await open(page); await inspect(panel); await confirm(panel, 2).check(); await panel.getByRole('button', { name: `查看内容 · ${literalPath}`, exact: true }).click();
  await expect(panel.getByRole('alert')).toContainText('文件预览与所选整合候选不一致'); await expect(confirm(panel, 2)).not.toBeChecked();
  await expect(panel.locator('.integration-file-grid')).toHaveCount(0); expect(posts(source)).toEqual([]); expect(source.errors).toEqual([]);
});

for (const width of [1440, 430]) test(`未知采纳需读取原现场、记录依据并确认关闭剩余成果 ${width}px`, async ({ page }, info) => {
  await page.setViewportSize({ width, height: 1100 }); const source = await fixture(page); source.settings.candidates[0].state = 'ADOPTION_UNKNOWN';
  const panel = await open(page); await inspect(panel); const reconciliation = panel.getByRole('region', { name: '核对未知采纳', exact: true });
  await expect(panel.getByRole('button', { name: '确认跳过', exact: true })).toHaveCount(0);
  await expect(reconciliation.getByRole('button', { name: '核对并关闭剩余成果', exact: true })).toHaveCount(0);
  await reconciliation.getByRole('button', { name: '读取当前现场', exact: true }).click();
  await expect(reconciliation).toContainText(source.settings.currentTarget.sourcePath); await expect(reconciliation).toContainText(source.settings.currentTarget.source.index);
  await expect(reconciliation.getByRole('region', { name: '已尝试写入', exact: true }).locator('code')).toHaveText([literalPath]);
  await expect(reconciliation.getByRole('region', { name: '已记录写入', exact: true }).locator('code')).toHaveText([literalPath]);
  const close = reconciliation.getByRole('button', { name: '核对并关闭剩余成果', exact: true }), checked = reconciliation.getByRole('checkbox', { name: /我已核对原项目目录/ });
  await expect(close).toBeDisabled(); await expect(checked).toBeDisabled();
  await reconciliation.getByLabel('现场核对依据', { exact: true }).fill('已检查原目录与原索引、文件内容，保留部分写入并关闭剩余成果。');
  await expect(close).toBeDisabled(); await checked.check(); await expect(close).toBeEnabled();
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true); await page.screenshot({ path: info.outputPath(`integration-unknown-${width}.png`), fullPage: true });
  await close.click(); await expect(panel.locator('.checkpoint-choice').first()).toContainText('已跳过');
  expect(posts(source)).toEqual([{ method: 'POST', path: '/api/repository-integration-queue/candidate-1/reconcile', body: {
    bindingId: 'binding-a', expectedBindingVersion: 1, expectedAttemptId: 'original-unknown-attempt', expectedTargetSnapshot: source.settings.currentTarget, filesChecked: true,
    note: '已检查原目录与原索引、文件内容，保留部分写入并关闭剩余成果。',
  } }]); expect(source.errors).toEqual([]);
});

for (const invalid of ['candidate', 'attempt', 'paths', 'snapshot', 'resolution']) test(`未知现场预览 ${invalid} 不匹配禁止核对`, async ({ page }) => {
  const source = await fixture(page); source.settings.candidates[0].state = 'ADOPTION_UNKNOWN'; source.settings.malformedReconciliation = (value: any) => {
    if (invalid === 'candidate') value.candidateId = 'another-candidate'; if (invalid === 'attempt') value.attempt.candidateId = 'another-candidate';
    if (invalid === 'paths') value.attempt.writtenPaths = ['unselected-file']; if (invalid === 'snapshot') delete value.currentTarget.source;
    if (invalid === 'resolution') value.resolution = 'REPLAY_WRITES'; return value;
  };
  const panel = await open(page); await inspect(panel); await panel.getByRole('button', { name: '读取当前现场', exact: true }).click();
  await expect(panel.locator('.form-error')).toContainText('现场核对预览与原未知采纳尝试不一致');
  await expect(panel.getByRole('button', { name: '核对并关闭剩余成果', exact: true })).toHaveCount(0); expect(posts(source)).toEqual([]); expect(source.errors).toEqual([]);
});

test('未知采纳核对后目录变化拒绝回执并清除确认，必须重读现场', async ({ page }) => {
  const source = await fixture(page); source.settings.candidates[0].state = 'ADOPTION_UNKNOWN'; source.settings.reconcileStatus = 409;
  const panel = await open(page); await inspect(panel); await panel.getByRole('button', { name: '读取当前现场', exact: true }).click();
  await panel.getByLabel('现场核对依据', { exact: true }).fill('核对原目录和文件后关闭剩余成果。'); await panel.getByRole('checkbox', { name: /我已核对原项目目录/ }).check();
  await panel.getByRole('button', { name: '核对并关闭剩余成果', exact: true }).click();
  await expect(panel.locator('.form-error')).toContainText('请重新读取现场并核对后继续');
  await expect(panel.getByRole('button', { name: '核对并关闭剩余成果', exact: true })).toHaveCount(0); expect(posts(source)).toHaveLength(1);
  await panel.getByRole('button', { name: '读取当前现场', exact: true }).click(); await expect(panel.getByLabel('现场核对依据', { exact: true })).toHaveValue('');
  await expect(panel.getByRole('checkbox', { name: /我已核对原项目目录/ })).not.toBeChecked(); expect(posts(source)).toHaveLength(1); expect(source.errors).toEqual([]);
});

test('切换任务后迟到未知现场不进入新预览', async ({ page }) => {
  const source = await fixture(page); source.settings.candidates[0].state = 'ADOPTION_UNKNOWN'; const panel = await open(page); let release!: () => void;
  source.queueGates.set(':RECONCILIATION', new Promise<void>(resolve => { release = resolve; }));
  try {
    await inspect(panel); await panel.getByRole('button', { name: '读取当前现场', exact: true }).click();
    await expect.poll(() => source.requests.some(item => item.path.includes('/reconciliation-preview?bindingId='))).toBe(true);
    await page.getByRole('button', { name: '全部任务', exact: true }).click(); release(); await expect.poll(() => source.returned.includes(':RECONCILIATION')).toBe(true);
    await page.getByRole('button', { name: '固定启动现场的任务' }).click(); await page.getByRole('button', { name: '仓库整合', exact: true }).click(); await inspect(panel);
    await expect(panel.getByRole('button', { name: '核对并关闭剩余成果', exact: true })).toHaveCount(0); expect(posts(source)).toEqual([]); expect(source.errors).toEqual([]);
  } finally { release(); source.queueGates.clear(); }
});

for (const bad of ['duplicate-position', 'foreign-queue', 'unknown-state', 'duplicate-path', 'missing-flags']) test(`无效队列记录 ${bad} 不显示可操作候选`, async ({ page }) => {
  const source = await fixture(page); source.settings.malformedList = (value: any) => {
    if (bad === 'duplicate-position') value.candidates[1].queuePosition = value.candidates[0].queuePosition;
    if (bad === 'foreign-queue') value.candidates[0].queueKey = 'another-repository';
    if (bad === 'unknown-state') value.candidates[0].state = 'toString';
    if (bad === 'duplicate-path') value.candidates[0].changedPaths.push(value.candidates[0].changedPaths[0]);
    if (bad === 'missing-flags') delete value.candidates[0].changedPaths[0].beforeExists;
    return value;
  };
  const panel = await open(page); await expect(panel.getByRole('alert')).toContainText('队列响应格式无效'); await expect(panel.locator('.checkpoint-choice')).toHaveCount(0);
  expect(posts(source)).toEqual([]); expect(source.errors).toEqual([]);
});

for (const bad of ['candidate', 'task', 'position', 'binding', 'conflict', 'blocker', 'no-current']) test(`不一致预览 ${bad} 不能用于采纳`, async ({ page }) => {
  const source = await fixture(page); source.settings.malformedPreview = (value: any) => {
    if (bad === 'candidate') value.candidate.id = 'another-id'; if (bad === 'task') value.candidate.taskId = 'another-task';
    if (bad === 'position') value.candidate.queuePosition++; if (bad === 'binding') value.candidate.repositoryBindingId = 'unrelated-binding';
    if (bad === 'conflict') value.conflicts = [{ path: literalPath, reason: '源内容已变化' }];
    if (bad === 'blocker') value.blockerCandidateId = 'previous-candidate'; if (bad === 'no-current') delete value.currentTarget;
    return value;
  };
  const panel = await open(page); await panel.locator('.checkpoint-choice').first().click(); await expect(panel.getByRole('alert')).toContainText('预览与所选队列项不一致');
  await expect(panel.getByRole('button', { name: '采纳选中文件', exact: true })).toHaveCount(0); expect(posts(source)).toEqual([]); expect(source.errors).toEqual([]);
});

for (const unknown of [false, true]) test(`采纳失败后清除确认并刷新实际状态 unknown=${unknown}`, async ({ page }) => {
  const source = await fixture(page); source.settings.adoptStatus = 409; source.settings.adoptionUnknown = unknown;
  const panel = await open(page); await inspect(panel); await confirm(panel, 2).check(); await panel.getByRole('button', { name: '采纳选中文件', exact: true }).click();
  await expect(panel.getByRole('alert')).toContainText('请刷新队列并核对实际采纳结果后继续');
  await expect(panel.getByRole('button', { name: '采纳选中文件', exact: true })).toHaveCount(0); expect(posts(source)).toHaveLength(1);
  await panel.getByRole('button', { name: '刷新队列', exact: true }).click(); await inspect(panel);
  if (unknown) { await expect(panel.getByRole('alert')).toContainText('写入可能已部分完成'); await expect(panel.getByRole('button', { name: '确认跳过', exact: true })).toHaveCount(0); }
  else { await expect(confirm(panel, 2)).not.toBeChecked(); await expect(panel.getByRole('button', { name: '采纳选中文件', exact: true })).toBeDisabled(); }
  expect(posts(source)).toHaveLength(1); expect(source.errors).toEqual([]);
});

test('刷新队列清除原预览与确认，读取失败可再次读取', async ({ page }) => {
  const source = await fixture(page), panel = await open(page); await inspect(panel); await confirm(panel, 2).check();
  source.settings.listStatus = 503; await panel.getByRole('button', { name: '刷新队列', exact: true }).click();
  await expect(panel.getByRole('alert')).toHaveText('整合队列暂不可读'); await expect(panel.locator('.integration-paths')).toHaveCount(0); await expect(panel.locator('.checkpoint-choice')).toHaveCount(0);
  source.settings.listStatus = 200; await panel.getByRole('button', { name: '刷新队列', exact: true }).click(); await inspect(panel); await expect(confirm(panel, 2)).not.toBeChecked(); expect(posts(source)).toEqual([]);
});

test('历史分页后仍可读取新队首，后续读取保持仓库边界', async ({ page }) => {
  const source = await fixture(page); source.settings.pageSize = 2;
  const first = source.settings.candidates[0]; first.state = 'ADOPTED'; source.settings.candidates[1].state = 'SKIPPED';
  source.settings.candidates.push({ ...structuredClone(first), id: 'candidate-3', queuePosition: 3, state: 'PENDING', taskId: 'latest-task' });
  const panel = await open(page); await expect(panel.locator('.checkpoint-choice')).toHaveCount(2);
  await inspect(panel); await panel.getByRole('button', { name: '读取后续候选', exact: true }).click();
  await expect(panel.locator('.checkpoint-choice')).toHaveCount(3); await expect(panel).toContainText('已读取 3 / 3 项');
  await expect(panel.getByRole('button', { name: '读取后续候选', exact: true })).toHaveCount(0);
  await expect(panel.locator('.integration-paths')).toHaveCount(0); await inspect(panel, 'candidate-3');
  await expect(confirm(panel, 2)).toBeEnabled(); expect(source.requests.some(item => item.path.endsWith('bindingId=binding-a&after=2'))).toBe(true);
  expect(posts(source)).toEqual([]); expect(source.errors).toEqual([]);
});

test('后续分页返回其他仓库时保留原列表并阻止混入', async ({ page }) => {
  const source = await fixture(page); source.settings.pageSize = 1; const panel = await open(page); await expect(panel.locator('.checkpoint-choice')).toHaveCount(1); await panel.locator('.checkpoint-choice').first().click();
  source.settings.malformedList = (value: any) => ({ ...value, queueKey: 'other-queue', candidates: value.candidates.map((item: any) => ({ ...item, queueKey: 'other-queue' })) });
  await panel.getByRole('button', { name: '读取后续候选', exact: true }).click();
  await expect(panel.getByRole('alert')).toContainText('队列响应格式无效'); await expect(panel.locator('.checkpoint-choice')).toHaveCount(1);
  expect(posts(source)).toEqual([]); expect(source.errors).toEqual([]);
});

for (const operation of ['PREVIEW', 'FILE']) test(`切换核心连接时迟到${operation}不会进入同名任务或发送采纳请求`, async ({ page }) => {
  const source = await fixture(page), panel = await open(page); let release!: () => void;
  source.queueGates.set(`:${operation}`, new Promise<void>(resolve => { release = resolve; }));
  try {
    if (operation === 'FILE') { await inspect(panel); await panel.getByRole('button', { name: `查看内容 · ${literalPath}`, exact: true }).click(); }
    else await panel.locator('.checkpoint-choice').first().click();
    await expect.poll(() => source.requests.some(item => operation === 'FILE' ? item.path.includes('/files?') : item.path.endsWith('/preview'))).toBe(true);
    await page.getByRole('button', { name: '本地核心已连接', exact: true }).click(); await page.getByLabel('本机核心地址', { exact: true }).fill('/new');
    await page.getByRole('button', { name: '连接并验证', exact: true }).click(); await expect(page.getByRole('dialog')).toBeHidden();
    await expect.poll(() => source.requests.some(item => item.path.startsWith('/new/api/repository-integration-queue?'))).toBe(true);
    release(); await expect.poll(() => source.returned.includes(`:${operation}`)).toBe(true); await expect(panel.locator('.integration-paths')).toHaveCount(0);
    await expect(panel.getByRole('region', { name: '候选文件内容', exact: true })).toHaveCount(0);
    await inspect(panel); await expect(confirm(panel, 2)).not.toBeChecked(); expect(posts(source)).toEqual([]); expect(source.errors).toEqual([]);
  } finally { release(); source.queueGates.clear(); }
});

test('离开任务后采纳响应迟到不会恢复旧确认或自动重发', async ({ page }) => {
  const source = await fixture(page), panel = await open(page); let release!: () => void;
  source.queueGates.set(':ADOPT', new Promise<void>(resolve => { release = resolve; }));
  try {
    await inspect(panel); await confirm(panel, 2).check(); await panel.getByRole('button', { name: '采纳选中文件', exact: true }).click();
    await expect.poll(() => posts(source).length).toBe(1); await page.getByRole('button', { name: '全部任务', exact: true }).click(); release();
    await expect.poll(() => source.returned.includes(':ADOPT')).toBe(true); await page.getByRole('button', { name: '固定启动现场的任务' }).click();
    await page.getByRole('button', { name: '仓库整合', exact: true }).click(); await expect(panel.locator('.checkpoint-choice').first()).toContainText('已采纳');
    await expect(panel.locator('.integration-paths')).toHaveCount(0); expect(posts(source)).toHaveLength(1); expect(source.errors).toEqual([]);
  } finally { release(); source.queueGates.clear(); }
});

for (const width of [1440, 430]) test(`跨队列未知采纳可定位并选择可恢复绑定 ${width}px`, async ({ page }, info) => {
  await page.setViewportSize({ width, height: 1100 }); const source = await fixture(page);
  const blocker = { ...structuredClone(source.settings.candidates[0]), id: 'cross-queue-unknown', queuePosition: 4, queueKey: 'other-physical-queue',
    repositoryBindingId: 'retired-binding', taskId: 'historical-task', state: 'ADOPTION_UNKNOWN',
    recoveryBindings: [{ id: 'alias-binding', name: '已重新绑定的原仓库', path: 'D:/repositories/restored-original', version: 3 }] };
  source.settings.blockingCandidates = [blocker];
  const panel = await open(page), blocking = panel.getByRole('region', { name: '阻塞当前仓库的未决候选', exact: true });
  const item = blocking.getByRole('button').filter({ hasText: blocker.id }); await expect(item).toBeVisible(); await item.click();
  await expect(panel.getByRole('region', { name: '整合候选预览', exact: true })).toContainText(blocker.taskId);
  const reconciliation = panel.getByRole('region', { name: '核对未知采纳', exact: true }), bindingSelect = reconciliation.getByLabel('核对仓库绑定', { exact: true });
  await expect(bindingSelect.locator('option')).toHaveCount(1); await expect(bindingSelect).toHaveValue('alias-binding');
  await reconciliation.getByRole('button', { name: '读取当前现场', exact: true }).click();
  await expect(reconciliation).toContainText('已重新绑定的原仓库'); await expect(reconciliation).toContainText('D:/repositories/restored-original');
  await reconciliation.getByLabel('现场核对依据', { exact: true }).fill('已通过重新绑定的原仓库核对现场并关闭剩余成果。');
  await reconciliation.getByRole('checkbox', { name: /我已核对原项目目录/ }).check();
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true);
  await page.screenshot({ path: info.outputPath(`integration-cross-queue-recovery-${width}.png`), fullPage: true });
  await reconciliation.getByRole('button', { name: '核对并关闭剩余成果', exact: true }).click();
  const post = posts(source).find(value => value.path.endsWith('/reconcile')); expect(post).toBeDefined();
  expect(post?.path).toBe('/api/repository-integration-queue/cross-queue-unknown/reconcile');
  expect(post?.body).toEqual({ bindingId: 'alias-binding', expectedBindingVersion: 3, expectedAttemptId: 'original-unknown-attempt',
    expectedTargetSnapshot: source.settings.reconciliationTargets['alias-binding'], filesChecked: true, note: '已通过重新绑定的原仓库核对现场并关闭剩余成果。' });
  expect(source.requests.some(value => value.path.endsWith('/cross-queue-unknown/reconciliation-preview?bindingId=alias-binding'))).toBe(true);
  expect(source.errors).toEqual([]);
});

for (const width of [1440, 430]) test(`切换核对绑定自动重读并清除原确认 ${width}px`, async ({ page }, info) => {
  await page.setViewportSize({ width, height: 1100 }); const source = await fixture(page); source.settings.candidates[0].state = 'ADOPTION_UNKNOWN';
  const panel = await open(page); await inspect(panel); const reconciliation = panel.getByRole('region', { name: '核对未知采纳', exact: true });
  await expect(reconciliation.getByLabel('核对仓库绑定', { exact: true })).toHaveValue('binding-a');
  await reconciliation.getByRole('button', { name: '读取当前现场', exact: true }).click();
  await reconciliation.getByLabel('现场核对依据', { exact: true }).fill('原绑定已检查。');
  await reconciliation.getByRole('checkbox', { name: /我已核对原项目目录/ }).check();
  await reconciliation.getByLabel('核对仓库绑定', { exact: true }).selectOption('alias-binding');
  await expect(reconciliation.getByLabel('现场核对依据', { exact: true })).toHaveValue('');
  await expect(reconciliation.getByRole('checkbox', { name: /我已核对原项目目录/ })).not.toBeChecked();
  await expect(reconciliation.getByRole('button', { name: '核对并关闭剩余成果', exact: true })).toBeDisabled();
  await expect(reconciliation).toContainText(source.settings.reconciliationTargets['alias-binding'].sourcePath);
  expect(source.requests.filter(value => value.path.includes('/reconciliation-preview?')).map(value => value.path)).toEqual([
    '/api/repository-integration-queue/candidate-1/reconciliation-preview?bindingId=binding-a',
    '/api/repository-integration-queue/candidate-1/reconciliation-preview?bindingId=alias-binding',
  ]);
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true);
  await page.screenshot({ path: info.outputPath(`integration-recovery-binding-change-${width}.png`), fullPage: true });
  expect(posts(source)).toEqual([]); expect(source.errors).toEqual([]);
});

test('候选预览的阻塞入口打开跨队列原尝试', async ({ page }) => {
  const source = await fixture(page), blocker = { ...structuredClone(source.settings.candidates[0]), id: 'foreign-unknown-candidate', queueKey: 'foreign-queue', state: 'ADOPTION_UNKNOWN' };
  source.settings.blockingCandidates = [blocker];
  source.settings.malformedPreview = (value: any) => value.candidate.id === 'candidate-1'
    ? { ...value, canAdopt: false, blockerCandidateId: blocker.id, state: 'PENDING' } : value;
  const panel = await open(page); await inspect(panel);
  await panel.getByRole('button', { name: '打开阻塞候选', exact: true }).click();
  await expect(panel.getByRole('region', { name: '核对未知采纳', exact: true })).toBeVisible();
  expect(source.requests.some(value => value.path === '/api/repository-integration-queue/foreign-unknown-candidate/preview')).toBe(true);
  expect(posts(source)).toEqual([]); expect(source.errors).toEqual([]);
});

for (const field of ['binding', 'binding-version', 'binding-id']) test(`核对预览 ${field} 无效时不提交恢复确认`, async ({ page }) => {
  const source = await fixture(page); source.settings.candidates[0].state = 'ADOPTION_UNKNOWN';
  source.settings.malformedReconciliation = (value: any) => {
    if (field === 'binding') delete value.binding;
    if (field === 'binding-version') value.binding.version = 0;
    if (field === 'binding-id') value.binding.id = 'other-binding';
    return value;
  };
  const panel = await open(page); await inspect(panel); await panel.getByRole('button', { name: '读取当前现场', exact: true }).click();
  await expect(panel.locator('.form-error')).toContainText('所选仓库绑定已变化');
  await expect(panel.getByRole('button', { name: '核对并关闭剩余成果', exact: true })).toHaveCount(0);
  expect(posts(source)).toEqual([]); expect(source.errors).toEqual([]);
});

for (const width of [1440, 430]) test(`预览展示前序整合范围、语义预警与覆盖不足提示 ${width}px`, async ({ page }, info) => {
  await page.setViewportSize({ width, height: 1100 });
  const source = await fixture(page);
  const originalVersion = 'b'.repeat(64);
  source.settings.malformedPreview = (value: any) => ({
    ...value,
    predecessorAttemptIds: ['attempt-prev-1', 'attempt-prev-2'],
    selectionDigest: 'e'.repeat(64),
    evidenceScope: {
      originalAcceptanceVersion: originalVersion,
      predecessorAttemptCount: 2,
      combinationChanged: true,
      originalVerificationAppliesToCurrentCombination: false,
      originalReviewAppliesToCurrentCombination: false,
      revalidation: 'REQUIRED',
    },
    semanticWarnings: [
      {
        kind: 'PACKAGE_LOCK_DEPENDENCY_MISMATCH',
        resource: 'dependencies:left-pad',
        manifestPath: 'package.json',
        lockfilePath: 'package-lock.json',
        manifestSpec: '^2.0.0',
        lockfileSpec: '^1.3.0',
        reason: 'package.json 声明 dependencies:left-pad 为 ^2.0.0，但同目录 package-lock.json 记录为 ^1.3.0',
      },
      { kind: 'OPENAPI_REQUIRED_INPUT_ADDED', resource: 'openapi.json · operation:post /orders', reason: '请核对现有调用方' },
      { kind: 'OPENAPI_REQUEST_FIELD_REQUIRED', resource: 'openapi.json · operation:post /orders · request/content/application~1json/properties/orderNo', reason: '原请求新增必填字段' },
      { kind: 'OPENAPI_REQUEST_SCHEMA_CHANGED', resource: 'openapi.json · operation:post /orders · parameter/query:page', reason: '原请求的类型可能被拒绝' },
      { kind: 'OPENAPI_REQUEST_LIMIT_TIGHTENED', resource: 'openapi.json · operation:post /orders · parameter/query:limit', reason: '原请求可能违反新的限制（数值下限、数值倍数）' },
      { kind: 'OPENAPI_RESPONSE_REMOVED', resource: 'openapi.json · operation:get /orders · response/202', reason: '请核对状态处理' },
      { kind: 'OPENAPI_MEDIA_REMOVED', resource: 'openapi.json · operation:get /orders · response/200/content/text~1plain', reason: '请核对编码' },
      { kind: 'OPENAPI_RESPONSE_FIELD_OPTIONAL', resource: 'openapi.json · operation:post /orders · response/200/content/application~1json/properties/number', reason: '响应不再保证返回此字段' },
      { kind: 'OPENAPI_RESPONSE_FIELD_REMOVED', resource: 'openapi.json · operation:get /orders · response/200/content/application~1json/items/properties/name', reason: '请核对取值逻辑' },
      { kind: 'OPENAPI_RESPONSE_SCHEMA_CHANGED', resource: 'openapi.json · operation:get /orders · response/200/content/application~1json/items/properties/status', reason: '响应可能返回新的枚举值' },
      { kind: 'OPENAPI_RESPONSE_LIMIT_RELAXED', resource: 'openapi.json · operation:get /orders · response/200/content/application~1json', reason: '响应可能超出原客户端接受的限制（数组元素数量上限、数组元素唯一性）' },
      { kind: 'ENUM_VALUES_REMOVED', resource: 'order.schema.json · enum:#/properties/status', reason: '请核对存量数据' },
      { kind: 'CONFIG_TYPE_CHANGED', resource: 'config.json · config:/server/port', reason: '请核对读取方' },
      { kind: 'SQL_MIGRATION_VERSION_CONFLICT', resource: 'db/migration · V1.2', reason: 'V1_2__orders.sql 与 V1.2__items.sql 使用同一迁移版本' },
      { kind: 'SQL_TABLE_DROPPED', resource: 'db/migration/V3__orders.sql · app.legacy_orders', reason: '请核对存量数据' },
      { kind: 'SQL_TABLE_TRUNCATED', resource: 'db/migration/V3__orders.sql · app.cache', reason: '请核对执行范围' },
      { kind: 'SQL_TABLE_RENAMED', resource: 'db/migration/V3__orders.sql · app.invoices → bills', reason: '请核对现有查询' },
      { kind: 'SQL_COLUMN_DROPPED', resource: 'db/migration/V3__orders.sql · app.orders.tag', reason: '请核对现有映射' },
      { kind: 'SQL_COLUMN_RENAMED', resource: 'db/migration/V3__orders.sql · app.orders.amount → total', reason: '请核对读写方' },
      { kind: 'SQL_COLUMN_TYPE_CHANGED', resource: 'db/migration/V3__orders.sql · app.orders.total', reason: '请核对数据转换' },
      { kind: 'SQL_COLUMN_REQUIRED', resource: 'db/migration/V3__orders.sql · app.orders.status', reason: '请核对默认值和写入方' },
      { kind: 'SQL_CONSTRAINT_ADDED', resource: 'db/migration/V3__orders.sql · app.orders · fk_buyer', reason: '请核对已有数据' },
      { kind: 'SQL_CONSTRAINT_DROPPED', resource: 'db/migration/V3__orders.sql · app.orders · ck_total', reason: '请核对数据完整性' },
    ],
    semanticCoverage: {
      status: 'INSUFFICIENT_COVERAGE',
      checkedPairs: 5,
      issues: [
        {
          path: 'sub/package-lock.json',
          status: 'UNSUPPORTED_LOCKFILE_VERSION',
          reason: '当前仅支持 npm lockfileVersion 2 或 3',
        },
        { path: 'db/migration/V4__vendor.sql', status: 'UNSUPPORTED_FORMAT', reason: '所选脚本含未能解析或超出核对范围的 SQL，请人工核对表结构' },
      ],
    },
  });
  const panel = await open(page);
  await inspect(panel);
  await expect(panel).toContainText(`原验收版本 ${originalVersion.slice(0, 10)}`);
  await expect(panel).toContainText('已核实 2 项前序整合');
  await expect(panel).toContainText('原验证与独立审查不自动适用于新组合');
  await expect(panel).toContainText('跨文件语义预警 · 23');
  await expect(panel.getByRole('alert').locator('strong')).toHaveText([
    '依赖声明不一致', '接口新增必填项', '请求新增必填字段', '请求约束收紧', '请求边界收紧', '响应状态移除', '媒体类型移除',
    '响应字段改为可选', '响应字段移除', '响应取值范围变化', '响应边界放宽', '枚举取值变化', '配置类型变化', '迁移版本冲突',
    '表移除', '清空表', '表重命名', '列移除', '列重命名', '列类型变化', '列要求非空', '新增或修改约束', '约束移除',
  ]);
  await expect(panel).toContainText('response/200/content/application~1json/items/properties/status');
  await expect(panel.getByRole('alert')).toContainText('数值下限、数值倍数');
  await expect(panel.getByRole('alert')).toContainText('数组元素数量上限、数组元素唯一性');
  await expect(panel).toContainText('V1_2__orders.sql 与 V1.2__items.sql');
  await expect(panel).toContainText('db/migration/V3__orders.sql · app.orders.amount → total');
  await expect(panel.getByRole('status')).toContainText('db/migration/V4__vendor.sql: 所选脚本含未能解析或超出核对范围的 SQL');
  await expect(panel).toContainText('dependencies:left-pad');
  await expect(panel).toContainText('package-lock.json 记录为 ^1.3.0');
  await expect(panel.getByRole('status')).toContainText('sub/package-lock.json: 当前仅支持 npm lockfileVersion 2 或 3');
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true);
  await page.screenshot({ path: info.outputPath(`integration-semantic-warning-${width}.png`), fullPage: true });
  expect(posts(source)).toEqual([]); expect(source.errors).toEqual([]);
});

for (const [name, invalid] of Object.entries({
  missingIssues: { semanticCoverage: { status: 'INSUFFICIENT_COVERAGE', checkedPairs: 0 } },
  objectIssues: { semanticCoverage: { status: 'INSUFFICIENT_COVERAGE', checkedPairs: 0, issues: {} } },
  emptyIssues: { semanticCoverage: { status: 'INSUFFICIENT_COVERAGE', checkedPairs: 1, issues: [] } },
  invalidIssue: { semanticCoverage: { status: 'INSUFFICIENT_COVERAGE', checkedPairs: 0, issues: [{ path: 'x', status: 'x', reason: {} }] } },
  impossibleCoverage: { semanticCoverage: { status: 'CHECKED', checkedPairs: 0, issues: [] } },
  negativeCount: { semanticCoverage: { status: 'NOT_APPLICABLE', checkedPairs: -1, issues: [] } },
  invalidWarningKind: { semanticWarnings: [{ kind: {}, resource: 'config.json', reason: '类型变化' }] },
  invalidDigest: { selectionDigest: 'mismatch' },
  duplicatePredecessors: { predecessorAttemptIds: ['prev', 'prev'] },
  invalidScope: { evidenceScope: { originalAcceptanceVersion: {} } },
})) test(`异常语义核对或证据字段 ${name} 禁止采纳且面板可恢复`, async ({ page }) => {
  const source = await fixture(page);
  source.settings.malformedPreview = (value: unknown) => Object.assign({}, value, invalid);
  const panel = await open(page);
  await panel.locator('.checkpoint-choice').first().click();
  await expect(panel.getByRole('alert')).toContainText('预览与所选队列项不一致');
  await expect(panel.getByRole('button', { name: '采纳选中文件', exact: true })).toHaveCount(0);
  source.settings.malformedPreview = undefined;
  await inspect(panel);
  await expect(confirm(panel, 2)).not.toBeChecked();
  expect(posts(source)).toEqual([]);
  expect(source.errors).toEqual([]);
});

for (const bad of ['predecessor-attempt', 'semantic-warning']) test(`预览新增字段 ${bad} 格式无效时拒绝采纳`, async ({ page }) => {
  const source = await fixture(page);
  source.settings.malformedPreview = (value: any) => (
    bad === 'predecessor-attempt'
      ? { ...value, predecessorAttemptIds: [''] }
      : { ...value, semanticWarnings: [{ resource: 123, reason: 'bad' }] }
  );
  const panel = await open(page);
  await panel.locator('.checkpoint-choice').first().click();
  await expect(panel.getByRole('alert')).toContainText('预览与所选队列项不一致');
  await expect(panel.getByRole('button', { name: '采纳选中文件', exact: true })).toHaveCount(0);
  expect(posts(source)).toEqual([]); expect(source.errors).toEqual([]);
});
