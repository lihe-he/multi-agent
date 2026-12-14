import { expect, test } from '@playwright/test';
import type { Page } from '@playwright/test';
import { emptyModelRequestLeases } from './model-request-leases-fixture';

const project = { id: 'repair-project', name: '修复验证项目', path: 'fixture', fileCount: 1 };
const version = 'a'.repeat(64);
const firstRepair = { stage: 'repair-1', trigger: 'verify', inputVersion: version, repairEvidenceCount: 1, inputDigest: 'b'.repeat(64) };
const secondRepair = { ...firstRepair, stage: 'repair-2', trigger: 'review' };
const evidence = [{ id: 'original', command: 'npm test', version, exitCode: 1, status: 'FAILED', output: '原始失败证据' }];

async function openTask(page: Page, state: string, repair: { repairRounds?: unknown; pendingRepair?: unknown }) {
  const task = {
    id: 'repair-task', projectId: project.id, title: '检查空参数处理', goal: '空参数应返回明确提示', mode: 'PIPELINE',
    state, version, updatedAt: '2026-12-13T10:11:12.123000100Z', workspace: 'fixture', ...repair,
    contract: { confirmed: true, scope: ['src'], acceptance: ['测试通过'], commands: ['npm test'] },
    plan: [{ id: 'verify', title: '必要验证', state: 'PENDING' }], budget: { usedCalls: 20, maxCalls: 24, reserveCalls: 4 },
  };
  const source = { summary: task, detail: task, summaryReads: 0, detailReads: 0 };
  const actions: string[] = [], errors: string[] = [];
  page.on('pageerror', error => errors.push(error.message));
  await page.route('**/api/**', route => {
    const request = route.request(), path = new URL(request.url()).pathname;
    if (request.method() === 'POST') {
      actions.push(path);
      const next = { ...source.detail, updatedAt: `2026-12-13T10:11:12.123000${actions.length + 1}00Z` };
      if (path.endsWith('/budget')) next.budget = { ...next.budget, ...request.postDataJSON() };
      if (path.endsWith('/resume')) next.state = 'QUEUED';
      if (path.endsWith('/reconcile')) next.state = 'PAUSED';
      if (path.endsWith('/revalidate')) {
        next.state = 'PAUSED';
        delete next.pendingRepair;
      }
      source.detail = next;
      source.summary = next;
      return route.fulfill({ json: { ...next, evidence } });
    }
    if (path === '/api/state') {
      source.summaryReads++;
      const summary = { ...source.summary, evidenceCount: evidence.length };
      return route.fulfill({ json: { projects: [project], tasks: [summary], routes: [], profiles: [], memories: [], system: {} } });
    }
    if (path === '/api/tasks/repair-task') {
      source.detailReads++;
      return route.fulfill({ json: { ...source.detail, evidence } });
    }
    if (path.endsWith('/mcp-operations')) return route.fulfill({ json: [] });
    if (path.endsWith('/events')) return route.fulfill({ json: { events: [], cursor: 0 } });
    if (path.endsWith('/model-request-leases')) return route.fulfill({ json: emptyModelRequestLeases(task.id) });
    return route.fulfill({ json: {} });
  });
  await page.goto('/');
  await page.getByRole('button', { name: /检查空参数处理/ }).click();
  await expect(page.getByRole('button', { name: /验证与审查.*1/ })).toBeVisible();
  return { source, actions, errors, status: page.locator('.pending-repair') };
}

test('必要验证失败后调整预算保留待发轮次，计费后迟到的旧详情不能再次显示', async ({ page }, info) => {
  const { source, actions, errors, status } = await openTask(page, 'WAITING_INPUT', { repairRounds: 1, pendingRepair: firstRepair });
  await expect(status).toContainText('第 1 轮修复待发');
  await expect(status).toContainText('必要验证未通过，本轮已计入两轮上限');
  await expect(status).toContainText('调整预算会保留本轮');
  await expect(status).toContainText('核验通过后发起本轮修复');
  await expect(status).toContainText('授权变化后需重新验证');
  await page.screenshot({ path: info.outputPath('repair-budget.png') });
  await page.getByRole('button', { name: '调整任务预算' }).click();
  await page.getByLabel('总调用预算').fill('36');
  await page.getByRole('button', { name: '更新预算' }).click();
  await expect(page.locator('.budget-number')).toContainText('20/ 36 次');
  await expect(status).toContainText('第 1 轮修复待发');
  await page.getByRole('button', { name: '核验并继续' }).click();
  await expect(page.getByRole('heading', { name: '修复进度' })).toBeVisible();
  await expect(status).toContainText('第 1 轮修复待发');
  await expect(status).not.toContainText('核验并继续');
  source.summary = { ...source.detail, state: 'RUNNING', pendingRepair: undefined, updatedAt: '2026-12-13T10:11:12.123000400Z' };
  await expect(status).toHaveCount(0);
  const reads = source.detailReads;
  await expect.poll(() => source.detailReads).toBeGreaterThan(reads);
  await expect(status).toHaveCount(0);
  expect(actions).toEqual(['/api/tasks/repair-task/budget', '/api/tasks/repair-task/resume']);
  expect(errors).toEqual([]);
});

test('窄屏可核对第二轮独立审查来源，重新验证暂停并保留证据，旧摘要不能恢复待发安排', async ({ page }, info) => {
  await page.setViewportSize({ width: 390, height: 844 });
  const { source, actions, errors, status } = await openTask(page, 'FAILED', { repairRounds: 2, pendingRepair: secondRepair });
  await expect(status).toContainText('第 2 轮修复待发');
  await expect(status).toContainText('独立审查未批准');
  await expect(status).toContainText('重新验证会清除待发安排并暂停任务，保留已用轮次');
  await status.evaluate(element => element.scrollIntoView({ block: 'center' }));
  await expect(status).toBeInViewport({ ratio: 1 });
  await expect(page.getByRole('button', { name: '调整任务预算' })).toBeInViewport({ ratio: 1 });
  await expect(page.getByRole('button', { name: '重新验证当前成果' })).toBeInViewport({ ratio: 1 });
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true);
  await page.screenshot({ path: info.outputPath('repair-review-390.png') });
  const earlier = source.summary;
  await page.getByRole('button', { name: '重新验证当前成果' }).click();
  await expect(status).toHaveCount(0);
  await expect(page.getByRole('button', { name: '核验并继续' })).toBeEnabled();
  source.summary = earlier;
  const reads = source.summaryReads;
  await expect.poll(() => source.summaryReads).toBeGreaterThan(reads);
  await expect(status).toHaveCount(0);
  expect(actions).toEqual(['/api/tasks/repair-task/revalidate']);
  await page.getByRole('button', { name: /验证与审查/ }).click();
  await page.getByRole('button', { name: /npm test/ }).click();
  await expect(page.getByText('原始失败证据')).toBeVisible();
  await page.getByRole('button', { name: '核验并继续' }).click();
  await expect(page.getByRole('button', { name: '暂停', exact: true })).toBeVisible();
  expect(actions).toEqual(['/api/tasks/repair-task/revalidate', '/api/tasks/repair-task/resume']);
  expect(errors).toEqual([]);
});

test('预算编辑中进入 UNKNOWN 时须先核对，核对后由用户继续', async ({ page }, info) => {
  const { source, actions, errors, status } = await openTask(page, 'PAUSED', { repairRounds: 1, pendingRepair: firstRepair });
  await page.getByRole('button', { name: '调整任务预算' }).click();
  await expect(page.getByRole('dialog')).toBeVisible();
  source.detail = { ...source.detail, state: 'UNKNOWN', updatedAt: '2026-12-13T10:11:12.123000150Z' };
  await expect(page.getByRole('dialog')).toHaveCount(0);
  await expect(status).toContainText('请先在“核对未知操作”中确认执行结果');
  await expect(status).not.toContainText(/调整预算|核验并继续|重新验证/);
  await expect(page.getByRole('button', { name: /核验并继续|调整任务预算|重新验证当前成果/ })).toHaveCount(0);
  await page.screenshot({ path: info.outputPath('repair-unknown.png') });
  await page.getByRole('button', { name: '核对未知操作' }).click();
  expect(actions).toEqual([]);
  await page.getByLabel('我已确认相关执行与子进程停止').check();
  await page.getByLabel('我已核对未确认操作的实际副作用').check();
  await page.getByLabel('核对依据', { exact: true }).fill('已检查进程树和工作目录，未发现残留写入。');
  await page.getByRole('button', { name: '记录人工核对' }).click();
  await expect(status).toContainText('核验并继续');
  await expect(page.getByRole('button', { name: '核验并继续' })).toBeEnabled();
  await expect(page.getByRole('dialog')).toHaveCount(0);
  expect(actions).toEqual(['/api/tasks/repair-task/reconcile']);
  expect(errors).toEqual([]);
});

for (const [name, repair] of Object.entries({
  旧任务: {}, 已计费: { repairRounds: 1 }, 空记录: { repairRounds: 2, pendingRepair: null },
})) {
  test(`${name}沿用原恢复操作，历史轮次不能推断待发修复`, async ({ page }) => {
    const { status, actions, errors } = await openTask(page, 'PAUSED', repair);
    await expect(status).toHaveCount(0);
    await expect(page.getByRole('button', { name: '调整任务预算' })).toBeEnabled();
    expect(actions).toEqual([]);
    expect(errors).toEqual([]);
  });
}

for (const [name, invalid] of Object.entries({
  轮次不匹配: secondRepair, 记录类型错误: 'unexpected', 未知来源: { ...firstRepair, trigger: 'unexpected' },
  版本失效: { ...firstRepair, inputVersion: 'unexpected' }, 摘要无效: { ...firstRepair, inputDigest: 'unexpected' },
  证据数量越界: { ...firstRepair, repairEvidenceCount: 2 }, 证据数量小数: { ...firstRepair, repairEvidenceCount: 0.5 },
})) {
  test(`修复${name}时提供核对提示，隐藏异常字段和轮次`, async ({ page }) => {
    const { status, actions, errors } = await openTask(page, 'PAUSED', { repairRounds: 1, pendingRepair: invalid });
    await expect(status).toContainText('修复记录不完整或与当前任务不符');
    await expect(status).not.toContainText(/unexpected|轮修复待发|核验并继续/);
    expect(actions).toEqual([]);
    expect(errors).toEqual([]);
  });
}
