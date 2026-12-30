import { expect, test, type Page } from '@playwright/test';
import { openWorkspaceTask, workspaceFixture } from './fixtures/workspaces';

const endpoint = '/api/tasks/workspace-task';
const event = (id: number) => ({ id, type: 'ACTIVITY', message: `任务持久活动${id}`, createdAt: '2026-11-18T00:00:00Z' });

async function freezeClock(page: Page) {
  await page.clock.install({ time: new Date('2026-11-18T12:00:00Z') });
  await page.clock.pauseAt(new Date('2026-11-18T12:00:01Z'));
}

for (const width of [1440, 430]) {
  test('任务详情恢复中止旧读取，按原游标续读并保留筛选 ' + width, async ({ page }) => {
    await page.setViewportSize({ width, height: 960 });
    const { task, errors } = await workspaceFixture(page);
    Object.assign(task, { state: 'RUNNING', updatedAt: '2026-11-18T00:00:00Z' });
    let hold = false, recovered = false, reads = 0, returned = 0;
    let release: () => void = () => {};
    const gate = new Promise<void>(resolve => { release = resolve; });
    const cursors: number[] = [], methods: string[] = [];
    page.on('request', request => { if (new URL(request.url()).pathname.startsWith('/api/')) methods.push(request.method()); });
    await page.route('**/api/tasks/workspace-task', async route => {
      reads++;
      const delayed = hold;
      const detail = { ...task, state: delayed ? 'AWAITING_ACCEPTANCE' : recovered ? 'PAUSED' : 'RUNNING',
        updatedAt: delayed ? '2026-11-18T00:00:02Z' : recovered ? '2026-11-18T00:00:03Z' : task.updatedAt };
      if (delayed) await gate;
      await route.fulfill({ json: detail }).catch(() => {});
      if (delayed) returned++;
    });
    await page.route('**/api/tasks/workspace-task/events?*', async route => {
      cursors.push(Number(new URL(route.request().url()).searchParams.get('after')));
      const delayed = hold;
      const events = delayed ? [event(20)] : recovered ? [event(10), event(11)] : [event(10)];
      if (delayed) await gate;
      await route.fulfill({ json: { events, cursor: events.at(-1)!.id, hasMore: false } }).catch(() => {});
    });
    try {
      await openWorkspaceTask(page);
      await page.getByRole('button', { name: '活动记录', exact: true }).click();
      await expect(page.getByText('任务持久活动10', { exact: true })).toBeVisible();
      await page.getByPlaceholder('筛选记录…').fill('任务持久活动');
      await freezeClock(page);
      const initialReads = reads;
      hold = true;
      await page.clock.runFor(3000);
      await expect.poll(() => reads).toBeGreaterThan(initialReads);
      const pendingReads = reads;
      await page.evaluate(() => window.dispatchEvent(new PageTransitionEvent('pagehide', { persisted: true })));
      await page.clock.runFor(6000);
      expect(reads).toBe(pendingReads);
      hold = false; recovered = true;
      await page.evaluate(() => window.dispatchEvent(new PageTransitionEvent('pageshow', { persisted: true })));
      await expect.poll(() => reads).toBeGreaterThan(pendingReads);
      await expect(page.getByRole('button', { name: '核验并继续', exact: true })).toBeVisible();
      await expect(page.getByText('任务持久活动11', { exact: true })).toBeVisible();
      expect(cursors.at(-1)).toBe(10);
      release();
      await expect.poll(() => returned).toBeGreaterThan(0);
      await expect(page.getByRole('button', { name: '验收交付', exact: true })).toHaveCount(0);
      await expect(page.getByText('任务持久活动20', { exact: true })).toHaveCount(0);
      await expect(page.getByText('任务持久活动10', { exact: true })).toHaveCount(1);
      await expect(page.getByPlaceholder('筛选记录…')).toHaveValue('任务持久活动');
      const resumedReads = reads;
      await page.evaluate(() => window.dispatchEvent(new PageTransitionEvent('pageshow', { persisted: true })));
      expect(reads).toBe(resumedReads);
      await page.clock.runFor(3000);
      await expect.poll(() => cursors.at(-1)).toBe(11);
      expect(methods.every(method => method === 'GET')).toBe(true);
      expect(errors).toEqual([]);
    } finally { release(); }
  });

  test('任务详情联网核对保留游标，读取失败显示原状态与恢复结果 ' + width, async ({ page }) => {
    await page.setViewportSize({ width, height: 960 });
    const { task, errors } = await workspaceFixture(page);
    Object.assign(task, { state: 'RUNNING', updatedAt: '2026-11-18T00:00:00Z' });
    let failed = false, recovered = false, reads = 0;
    const cursors: number[] = [], writes: string[] = [];
    page.on('request', request => { if (new URL(request.url()).pathname.startsWith('/api/') && request.method() !== 'GET') writes.push(request.url()); });
    await page.route('**/api/tasks/workspace-task', route => {
      reads++;
      if (failed) return route.fulfill({ status: 503, json: { message: '核心读取暂不可用' } });
      return route.fulfill({ json: { ...task, state: recovered ? 'PAUSED' : 'RUNNING', updatedAt: recovered ? '2026-11-18T00:00:03Z' : task.updatedAt } });
    });
    await page.route('**/api/tasks/workspace-task/events?*', route => {
      cursors.push(Number(new URL(route.request().url()).searchParams.get('after')));
      return route.fulfill({ json: { events: recovered ? [event(11)] : [event(10)], cursor: recovered ? 11 : 10, hasMore: false } });
    });
    await openWorkspaceTask(page);
    await page.getByRole('button', { name: '活动记录', exact: true }).click();
    await expect(page.getByText('任务持久活动10', { exact: true })).toBeVisible();
    await freezeClock(page);
    const before = reads; failed = true;
    await page.evaluate(() => window.dispatchEvent(new Event('offline')));
    await expect.poll(() => reads).toBeGreaterThan(before);
    await expect(page.locator('.task-detail').getByRole('alert')).toContainText('核心读取暂不可用');
    await expect(page.getByText('任务持久活动10', { exact: true })).toBeVisible();
    failed = false; recovered = true;
    await page.evaluate(() => window.dispatchEvent(new Event('online')));
    await expect(page.getByRole('button', { name: '核验并继续', exact: true })).toBeVisible();
    await expect(page.getByText('任务持久活动11', { exact: true })).toBeVisible();
    await expect(page.locator('.task-detail').getByRole('alert')).toHaveCount(0);
    expect(cursors.at(-1)).toBe(10);
    expect(writes).toEqual([]); expect(errors).toEqual([]);
  });
  test('任务活动分批追赶保留最近五百条，恢复后仍可明确暂停 ' + width, async ({ page }) => {
    await page.setViewportSize({ width, height: 960 });
    const { task, errors } = await workspaceFixture(page);
    Object.assign(task, { state: 'RUNNING', updatedAt: '2026-11-18T00:00:00Z' });
    let maximum = 600;
    const cursors: number[] = [], writes: string[] = [];
    await page.route('**/api/tasks/workspace-task/events?*', route => {
      const after = Number(new URL(route.request().url()).searchParams.get('after'));
      cursors.push(after);
      const end = Math.min(maximum, after + 200);
      const events = Array.from({ length: Math.max(0, end - after) }, (_, index) => event(after + index + 1));
      return route.fulfill({ json: { events, cursor: end, hasMore: end < maximum } });
    });
    await page.route('**/api/tasks/workspace-task/pause', route => {
      writes.push(route.request().method() + ' ' + new URL(route.request().url()).pathname);
      Object.assign(task, { state: 'PAUSED', updatedAt: '2026-11-18T00:00:04Z' });
      return route.fulfill({ json: task });
    });
    await openWorkspaceTask(page);
    await page.getByRole('button', { name: '活动记录', exact: true }).click();
    await expect(page.getByText('任务持久活动600', { exact: true })).toBeVisible();
    await expect(page.locator('.event-row')).toHaveCount(500);
    await expect(page.getByText('任务持久活动100', { exact: true })).toHaveCount(0);
    await freezeClock(page);
    await page.evaluate(() => window.dispatchEvent(new PageTransitionEvent('pagehide', { persisted: true })));
    maximum = 1000;
    const pausedReads = cursors.length;
    await page.clock.runFor(6000);
    expect(cursors).toHaveLength(pausedReads);
    await page.evaluate(() => window.dispatchEvent(new PageTransitionEvent('pageshow', { persisted: true })));
    await expect.poll(() => cursors.length).toBeGreaterThan(pausedReads);
    expect(cursors[pausedReads]).toBe(600);
    await page.clock.runFor(1000);
    await expect(page.getByText('任务持久活动1000', { exact: true })).toBeVisible();
    await expect(page.locator('.event-row')).toHaveCount(500);
    await expect(page.getByText('任务持久活动500', { exact: true })).toHaveCount(0);
    await expect(page.getByText('任务持久活动501', { exact: true })).toBeVisible();
    expect(cursors).toContain(800); expect(writes).toEqual([]);
    await page.getByRole('button', { name: '暂停', exact: true }).click();
    await expect(page.getByRole('button', { name: '核验并继续', exact: true })).toBeVisible();
    expect(writes).toEqual(['POST ' + endpoint + '/pause']);
    await expect(page.locator('.event-row')).toHaveCount(500);
    expect(errors).toEqual([]);
  });

  test('同批详情读取失败会取消其余在途读取并保留已确认游标 ' + width, async ({ page }) => {
    await page.setViewportSize({ width, height: 960 });
    await page.addInitScript(() => {
      const original = window.fetch.bind(window);
      const aborted: string[] = [];
      (window as Window & { taskReadAborts: string[] }).taskReadAborts = aborted;
      window.fetch = (input, init) => {
        const path = new URL(input instanceof Request ? input.url : String(input), location.href).pathname;
        let pending = true;
        init?.signal?.addEventListener('abort', () => {
          if (pending && path.startsWith('/api/tasks/workspace-task')) aborted.push(path);
        }, { once: true });
        return original(input, init).finally(() => { pending = false; });
      };
    });
    const { task, errors } = await workspaceFixture(page);
    let failed = false;
    let release: () => void = () => {};
    const gate = new Promise<void>(resolve => { release = resolve; });
    const cursors: number[] = [];
    await page.route('**/api/tasks/workspace-task', route => route.fulfill(failed
      ? { status: 503, json: { message: '同批详情读取失败' } } : { json: task }));
    await page.route('**/api/tasks/workspace-task/events?*', async route => {
      cursors.push(Number(new URL(route.request().url()).searchParams.get('after')));
      const delayed = failed;
      if (delayed) await gate;
      await route.fulfill({ json: { events: [event(delayed ? 20 : 10)], cursor: delayed ? 20 : 10, hasMore: false } }).catch(() => {});
    });
    await page.route('**/api/tasks/workspace-task/mcp-operations', async route => {
      if (failed) await gate;
      await route.fulfill({ json: [] }).catch(() => {});
    });
    try {
      await openWorkspaceTask(page);
      await page.getByRole('button', { name: '活动记录', exact: true }).click();
      await expect(page.getByText('任务持久活动10', { exact: true })).toBeVisible();
      await freezeClock(page); failed = true;
      await page.clock.runFor(3000);
      await expect(page.locator('.task-detail').getByRole('alert')).toContainText('同批详情读取失败');
      await expect.poll(() => page.evaluate(() => (window as Window & { taskReadAborts: string[] }).taskReadAborts)).toEqual(
        expect.arrayContaining([endpoint + '/events', endpoint + '/mcp-operations']));
      release();
      await expect(page.getByText('任务持久活动20', { exact: true })).toHaveCount(0);
      failed = false; await page.clock.runFor(4500);
      await expect(page.locator('.task-detail').getByRole('alert')).toHaveCount(0);
      expect(cursors.at(-1)).toBe(10);
      await expect(page.getByText('任务持久活动10', { exact: true })).toHaveCount(1);
      expect(errors).toEqual([]);
    } finally { release(); }
  });
}
