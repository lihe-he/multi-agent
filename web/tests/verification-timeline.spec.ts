import { expect, test, type Page } from '@playwright/test';
import { openWorkspaceTask, workspaceFixture } from './fixtures/workspaces';

const version = 'a'.repeat(64);
const execution = { version, taskExecutionId: 'execution', dispatchActionId: 'dispatch', workspaceWriteLeaseId: 'write-lease' };
const command = 'node verify.mjs';
const output = '同版本验证通过，现待平台验证。';
const reportedAt = '2026-12-25T06:51:44.781708400Z';
const checkedAt = '2026-12-25T06:51:46.868026100Z';
const acknowledgedAt = '2026-12-25T06:51:46.870107Z';

async function setup(page: Page) {
  const { task, errors } = await workspaceFixture(page);
  const writer = { ...execution, id: 'writer', kind: 'AGENT', stage: 'implement', createdAt: reportedAt, output, status: 'PASSED', exitCode: 0 };
  const check = { ...execution, id: 'proof', kind: 'VERIFICATION', stage: 'verify', command, resultVersion: version,
    createdAt: checkedAt, status: 'PASSED', exitCode: 0, output: '<script>receipt()</script> 14 checks' };
  const receipt = { evidenceId: check.id, command, timing: 'AFTER', checkedAt, acknowledgedAt, status: 'PASSED' };
  const report = { evidenceId: writer.id, stage: writer.stage, version, reportedAt, state: 'BOUND', checks: [receipt] };
  Object.assign(task, { version, evidence: [writer, check], verificationTimeline: { schemaVersion: 1, taskId: task.id, reports: [report] } });
  return { task, errors, writer, check, report, receipt };
}

async function openTimeline(page: Page) {
  await openWorkspaceTask(page);
  await page.getByRole('button', { name: /验证与审查/ }).click();
  const card = page.locator('.evidence-card').filter({ has: page.getByRole('heading', { name: /实施答复|修复答复/ }) });
  await expect(card.locator('.badge')).toHaveText('已答复');
  await card.locator('.evidence-toggle').click();
  await expect(card.locator('.evidence-output')).toHaveText(output);
  return card.locator('.verification-timeline');
}

async function compareBaseline(page: Page) {
  const { task, errors, check } = await setup(page);
  const base = 'b'.repeat(64);
  const node = { executionNodeId: 'local-node', repositoryBindingId: 'binding-a', bindingVersion: 1 };
  const environment = { os: 'Linux', osVersion: '6.8', java: '21', arch: 'amd64', workspace: '/sample' };
  const baseline = { ...check, ...node, id: 'original', stage: 'baseline', kind: 'BASELINE', version: base,
    resultVersion: base, createdAt: '2026-12-25T06:51:42Z', output: 'original <script>result()</script>', environment };
  Object.assign(check, node, { environment: { ...environment }, output: 'missing greeting', status: 'FAILED', exitCode: 1 });
  task.evidence.unshift(baseline);
  task.baselineVersion = base;
  task.workspace = environment.workspace;
  const comparison = { evidenceId: check.id, version, command, baselineVersion: base, baselineEvidenceIds: [baseline.id],
    environmentChanges: [] as string[], result: 'POSSIBLE_REGRESSION' };
  task.verificationTimeline.comparisons = [comparison];
  async function open() {
    await openWorkspaceTask(page);
    await page.getByRole('button', { name: /验证与审查/ }).click();
    const card = page.locator('.evidence-card').last();
    await card.locator('.evidence-toggle').click();
    await expect(card.locator('.evidence-output')).toHaveText(check.output);
    return card.getByRole('region', { name: '基线对照' });
  }
  return { open, errors, comparison, baseline, task, check };
}

async function reproduceCheck(page: Page) {
  const fixture = await compareBaseline(page);
  const { baseline, check, task, comparison } = fixture;
  Object.assign(baseline, { version, resultVersion: version });
  Object.assign(comparison, { baselineVersion: version, result: 'SUSPECTED_FLAKY' });
  task.baselineVersion = version;
  task.evidence.splice(-1, 0, { ...check, id: 'first-check', createdAt: '2026-12-25T06:51:45Z' });
  const record = { version, attempt: 1, limit: 2, sourceEvidenceId: 'first-check', opposingEvidenceId: baseline.id };
  Object.assign(check, { kind: 'REPRODUCTION', elapsedMs: 25, reproduction: record });
  task.verificationTimeline.reports[0].checks[0].status = check.status;
  return { ...fixture, record };
}

for (const width of [1440, 430]) {
  test('重新验证对照各自原执行的基线 ' + width, async ({ page }) => {
    await page.setViewportSize({ width, height: 960 });
    const { open, baseline, check, comparison, task, errors } = await compareBaseline(page);
    Object.assign(baseline, { version, resultVersion: version });
    Object.assign(check, { taskExecutionId: 'revalidation', dispatchActionId: 'revalidation-dispatch', workspaceWriteLeaseId: 'revalidation-lease' });
    task.baselineVersion = version;
    Object.assign(comparison, { baselineVersion: version, result: 'SUSPECTED_FLAKY' });
    const panel = await open();
    await expect(panel).toContainText('同版结果不一致');
    await panel.locator('summary').click();
    await expect(panel.locator('pre')).toHaveText(baseline.output);
    expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true);
    expect(errors).toEqual([]);
  });

  test('追加复现保留次数、消耗和原始对照 ' + width, async ({ page }) => {
    await page.setViewportSize({ width, height: 960 });
    const { open, errors, baseline } = await reproduceCheck(page);
    const comparison = await open();
    const card = page.locator('.evidence-card').last();
    const details = card.getByRole('region', { name: '追加复现记录' });
    await expect(details).toContainText('追加复现 1/2');
    await expect(details).toContainText('命令耗时 25 ms');
    await expect(details).toContainText('first-check');
    await expect(details).toContainText(baseline.id);
    await expect(comparison).toContainText('同版结果不一致');
    expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true);
    expect(errors).toEqual([]);
  });
}

test('答复时间线保留追加复现的独立回执', async ({ page }) => {
  const { errors } = await reproduceCheck(page);
  const timeline = await openTimeline(page);
  await expect(timeline.locator('summary')).toContainText('追加复现');
  await expect(timeline.locator('summary')).toContainText('检查失败');
  await timeline.locator('summary').click();
  await expect(timeline.locator('pre')).toHaveText('missing greeting');
  expect(errors).toEqual([]);
});

for (const problem of ['次数超限', '缺少编号', '版本变化', '负耗时']) {
  test('追加复现保留异常记录供核对 ' + problem, async ({ page }) => {
    const { open, check, record, errors } = await reproduceCheck(page);
    switch (problem) {
      case '次数超限': record.attempt = 3; break;
      case '缺少编号': record.sourceEvidenceId = ''; break;
      case '版本变化': record.version = 'another-version'; break;
      case '负耗时': Object.assign(check, { elapsedMs: -1 }); break;
    }
    await open();
    const card = page.locator('.evidence-card').last();
    await expect(card).toContainText('复现记录待核对');
    await expect(card.getByRole('region', { name: '追加复现记录' })).toHaveCount(0);
    await expect(card.locator('.evidence-output')).toHaveText('missing greeting');
    expect(errors).toEqual([]);
  });
}

for (const width of [1440, 430]) {
  test('基线对照能核对命令、版本和原始输出 ' + width, async ({ page }) => {
    await page.setViewportSize({ width, height: 960 });
    const { open, errors, baseline } = await compareBaseline(page);
    const comparison = await open();
    await expect(comparison).toContainText('可能新增回归');
    await expect(comparison).toContainText('依赖与测试数据');
    await expect(comparison).toContainText(baseline.version.slice(0, 10));
    await expect(comparison).toContainText(version.slice(0, 10));
    await comparison.locator('summary').click();
    await expect(comparison.locator('pre')).toHaveText(baseline.output);
    await expect(comparison.locator('script')).toHaveCount(0);
    await expect(comparison).toContainText(baseline.createdAt);
    await expect(comparison).toContainText('Linux 6.8');
    expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true);
    expect(errors).toEqual([]);
  });
}

test('基线对照列出观测到的环境变化', async ({ page }) => {
  const { open, comparison, baseline } = await compareBaseline(page);
  baseline.environment.java = '17';
  comparison.result = 'ENVIRONMENT_CHANGED';
  comparison.environmentChanges = ['java'];
  const panel = await open();
  await expect(panel).toContainText('环境有变化');
  await expect(panel).toContainText('Java 17 → 21');
  await expect(panel).not.toContainText('可能新增回归');
});

test('基线对照只在原命令没有对应记录时说明缺失', async ({ page }) => {
  const { open, comparison, task } = await compareBaseline(page);
  task.evidence.shift();
  comparison.result = 'BASELINE_MISSING';
  comparison.baselineEvidenceIds = [];
  const panel = await open();
  await expect(panel).toContainText('缺少该命令的基线');
  await expect(panel.locator('summary')).toHaveCount(0);
});

for (const problem of ['撤销', '命令', '环境', '时间', '结论', '执行', '结果版本', '重复编号', '重复原件', '限制', '其他任务', '类型']) {
  test('基线对照拒绝错误的' + problem, async ({ page }) => {
    const { open, comparison, baseline, task, errors } = await compareBaseline(page);
    switch (problem) {
      case '撤销': task.invalidatedEvidence = [baseline.id]; break;
      case '命令': baseline.command = 'node unrelated.mjs'; break;
      case '环境': baseline.environment.os = 'Windows'; break;
      case '时间': baseline.createdAt = checkedAt; break;
      case '结论': comparison.result = 'BOTH_PASSED'; break;
      case '执行': baseline.taskExecutionId = 'other'; break;
      case '结果版本': baseline.resultVersion = version; break;
      case '重复编号': comparison.baselineEvidenceIds.push(baseline.id); break;
      case '重复原件': task.evidence.unshift({ ...baseline }); break;
      case '限制': Object.assign(baseline, { handoffRestricted: true }); break;
      case '其他任务': task.verificationTimeline.taskId = 'other'; break;
      case '类型': comparison.result = 'toString'; break;
    }
    const panel = await open();
    await expect(panel).toContainText('归因待核对');
    await expect(panel).not.toContainText('可能新增回归');
    await expect(panel.locator('summary')).toHaveCount(0);
    expect(errors).toEqual([]);
  });
}

for (const width of [1440, 430]) {
  test(`答复后到达的回执可核对原文和时间 ${width}px`, async ({ page }) => {
    await page.setViewportSize({ width, height: 960 });
    const { errors } = await setup(page);
    const timeline = await openTimeline(page);
    await expect(timeline.locator('time').first()).toHaveAttribute('datetime', reportedAt);
    const summary = timeline.locator('summary');
    await expect(summary).toContainText('答复后');
    await expect(summary).toContainText('检查通过');
    await summary.click();
    await expect(timeline).toContainText(checkedAt);
    await expect(timeline).toContainText(acknowledgedAt);
    await expect(timeline.locator('pre')).toHaveText('<script>receipt()</script> 14 checks');
    await expect(timeline.locator('script')).toHaveCount(0);
    expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true);
    expect(errors).toEqual([]);
  });
}

test('同一命令先失败后通过，两份回执同时保留', async ({ page }) => {
  const { task, writer, check, report, receipt, errors } = await setup(page);
  const earlier = '2026-12-25T06:51:33Z';
  const failure = { ...check, id: 'earlier', status: 'FAILED', exitCode: 1, createdAt: earlier, output: 'failed assertion' };
  task.evidence.unshift(failure);
  writer.stage = report.stage = 'repair-1';
  report.checks.unshift({ ...receipt, evidenceId: failure.id, timing: 'BEFORE', status: failure.status, checkedAt: earlier, acknowledgedAt: earlier });
  const timeline = await openTimeline(page);
  await expect(page.getByRole('heading', { name: '首次修复答复' })).toBeVisible();
  const summaries = timeline.locator('summary');
  await expect(summaries).toHaveCount(2);
  await expect(summaries.first()).toContainText('答复前');
  await expect(summaries.first()).toContainText('检查失败');
  await expect(summaries.last()).toContainText('答复后');
  await expect(summaries.last()).toContainText('检查通过');
  expect(errors).toEqual([]);
});

test('同一毫秒内按纳秒核对答复和回执', async ({ page }) => {
  const { check, receipt, errors } = await setup(page);
  check.createdAt = receipt.checkedAt = '2026-12-25T06:51:44.781708401Z';
  const timeline = await openTimeline(page);
  await expect(timeline.locator('summary')).toContainText('答复后');
  expect(errors).toEqual([]);
});

for (const fault of ['撤销', '缺原件', '版本变化', '命令变化', '执行变化', '租约变化', '时间缺失', '回执重复', '结果矛盾', '原件待核对', '方向矛盾', '确认提前', '时间相同', '顺序颠倒']) {
  test(`检查${fault}时不展示通过结论`, async ({ page }) => {
    const { errors, task, check, receipt } = await setup(page);
    switch (fault) {
      case '撤销': task.invalidatedEvidence = [check.id]; break;
      case '缺原件': task.evidence.pop(); break;
      case '版本变化': check.resultVersion = 'b'.repeat(64); break;
      case '命令变化': check.command = 'other'; break;
      case '执行变化': check.taskExecutionId = 'other'; break;
      case '租约变化': check.workspaceWriteLeaseId = 'other'; break;
      case '时间缺失': receipt.checkedAt = ''; break;
      case '回执重复': task.evidence.push({ ...check }); break;
      case '结果矛盾': check.exitCode = 1; break;
      case '原件待核对': receipt.timing = 'UNKNOWN'; break;
      case '方向矛盾': receipt.timing = 'BEFORE'; break;
      case '确认提前': receipt.acknowledgedAt = reportedAt; break;
      case '时间相同': check.createdAt = receipt.checkedAt = reportedAt; break;
      case '顺序颠倒': task.evidence.reverse(); break;
    }
    const timeline = await openTimeline(page);
    await expect(timeline).toContainText(fault === '撤销' ? '检查已失效' : '检查回执待核对');
    await expect(timeline.locator('.check-success')).toHaveCount(0);
    expect(errors).toEqual([]);
  });
}

for (const fault of ['旧任务', '其他任务', '答复原件缺失', '未知协议', '缺少检查列表', '没有回执']) {
  test(`答复时间线兼容${fault}`, async ({ page }) => {
    const { errors, task, report } = await setup(page);
    switch (fault) {
      case '旧任务': delete task.verificationTimeline; break;
      case '其他任务': task.verificationTimeline.taskId = 'other'; break;
      case '答复原件缺失': report.state = 'UNKNOWN'; break;
      case '未知协议': task.verificationTimeline.schemaVersion = 3; break;
      case '缺少检查列表': task.verificationTimeline.reports[0].checks = null; break;
      case '没有回执': report.checks = []; break;
    }
    const timeline = await openTimeline(page);
    await expect(timeline).toContainText(fault === '没有回执' ? '尚无此版本的平台检查回执' : '先后关系待核对');
    await expect(timeline.locator('summary')).toHaveCount(0);
    expect(errors).toEqual([]);
  });
}
