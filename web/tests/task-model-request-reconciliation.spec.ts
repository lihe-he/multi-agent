import { expect, test } from '@playwright/test';
import { emptyModelRequestLeases, originalModelRequestLeases } from './model-request-leases-fixture';
import { confirmAllModelTaskRequests, modelRequestLeasesBrowserFixture, openModelTaskReconciliation } from './model-request-leases-browser-fixture';

for (const width of [1440, 430]) {
  test(`原任务核对要求逐请求依据并提交原request/lease/version ${width}px`, async ({ page }) => {
    await page.setViewportSize({ width, height: 1000 }); const state = await modelRequestLeasesBrowserFixture(page), dialog = await openModelTaskReconciliation(page);
    const save = dialog.getByRole('button', { name: '记录人工核对', exact: true }); await expect(save).toBeDisabled();
    await dialog.getByLabel('我已确认相关执行与子进程停止').check(); await dialog.getByLabel('我已核对未确认操作的实际副作用').check(); await dialog.getByLabel('核对依据', { exact: true }).fill('已核对原任务的进程树、工作目录与外部操作。');
    await dialog.getByRole('checkbox', { name: /我已逐项核对原模型请求 original-model-request-0、/ }).check(); await dialog.getByLabel('请求核对依据 · original-remote-lease-0', { exact: true }).fill('原请求 0 的远端结果及副作用已经人工检查，记录原始依据。');
    await expect(save).toBeDisabled(); await dialog.getByRole('checkbox', { name: /我已逐项核对原模型请求 original-model-request-1、/ }).check(); await expect(save).toBeDisabled();
    await dialog.getByLabel('请求核对依据 · original-remote-lease-1', { exact: true }).fill('原请求 1 的远端结果及副作用已经人工检查，记录原始依据。'); await expect(save).toBeEnabled();
    await expect(dialog.getByText(/原请求 UNKNOWN、累计预算与费用未知事实保留/)).toBeVisible();
    expect(state.taskReads()).toEqual([{ path: '/api/tasks/model-task/model-request-leases?limit=200', method: 'GET', token: 'Bearer model-request-fixture-token' }]);
    expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true); await save.click(); await expect(dialog).toBeHidden();
    expect(state.posts).toEqual([{ processesStopped: true, sideEffectsChecked: true, note: '已核对原任务的进程树、工作目录与外部操作。', modelRequestReconciliations: [0, 1].map(index => ({
      modelRequestId: `original-model-request-${index}`, modelRequestLeaseId: `original-remote-lease-${index}`, expectedVersion: 4, remoteExecutionChecked: true, note: `原请求 ${index} 的远端结果及副作用已经人工检查，记录原始依据。`,
    })) }]);
    expect(state.task.budget.usedCalls).toBe(2); expect(state.errors).toEqual([]);
  });
}

for (const [name, change] of [
  ['错误任务', (value: any) => { value.taskId = 'another-task'; }],
  ['跨任务条目', (value: any) => { value.reservations.items[0] = originalModelRequestLeases('another-task').reservations.items[0]; }],
  ['重复条目', (value: any) => { value.reservations.items.push(value.reservations.items[0]); value.reservations.total = value.reservations.returned = 3; }],
  ['截断清单', (value: any) => { value.reservations.total = 201; value.reservations.hasMore = true; }],
  ['缺失原授予问题', (value: any) => { value.admission = { blocked: true, reason: '原授予缺失' }; value.recovery = { state: 'BLOCKED', reason: '需核对旧记录' }; value.issues.total = value.issues.returned = 1; value.issues.items = [{ code: 'LEGACY_GRANT_MISSING', modelRequestId: 'legacy-request', modelRequestLeaseId: '', taskId: 'model-task', agentRunId: '', routeId: '', reason: '不补造原租约' }]; }],
] as const) {
  test(`原任务${name}时不能提交部分或伪造核对`, async ({ page }) => {
    const state = await modelRequestLeasesBrowserFixture(page), value = originalModelRequestLeases('model-task', 2); change(value); state.control.task = value;
    const dialog = await openModelTaskReconciliation(page); await expect(dialog.getByRole('alert').first()).toBeVisible();
    await expect(dialog.getByRole('button', { name: '记录人工核对', exact: true })).toBeDisabled(); await expect(dialog.getByLabel('我已确认相关执行与子进程停止')).toBeDisabled();
    expect(state.posts).toEqual([]); expect(state.errors).toEqual([]);
  });
}

test('任务完整空段仍保留原有两项确认与核对依据，并显式提交空数组', async ({ page }) => {
  const state = await modelRequestLeasesBrowserFixture(page); state.control.task = emptyModelRequestLeases('model-task'); const dialog = await openModelTaskReconciliation(page);
  await expect(dialog.getByText(/本次完整清单没有未释放模型预约/)).toBeVisible(); await confirmAllModelTaskRequests(page, 0);
  await dialog.getByRole('button', { name: '记录人工核对', exact: true }).click(); await expect(dialog).toBeHidden();
  expect(state.posts).toEqual([{ processesStopped: true, sideEffectsChecked: true, note: '已核对原任务的进程树、工作目录与外部操作。', modelRequestReconciliations: [] }]); expect(state.errors).toEqual([]);
});

test('核对提交成功但任务详情刷新失败时明确提示记录已提交', async ({ page }) => {
  const state = await modelRequestLeasesBrowserFixture(page), dialog = await openModelTaskReconciliation(page); await confirmAllModelTaskRequests(page);
  state.control.taskDetailStatus = 503;
  await dialog.getByRole('button', { name: '记录人工核对', exact: true }).click();
  await expect(dialog).toBeHidden();
  await expect(page.getByRole('alert')).toContainText('人工核对已提交，但任务状态刷新失败');
  expect(state.posts).toHaveLength(1); expect(state.errors).toEqual([]);
});

test('原模型请求展示账本反向编号，保留UNKNOWN和费用未知', async ({ page }) => {
  const state = await modelRequestLeasesBrowserFixture(page), dialog = await openModelTaskReconciliation(page); await dialog.getByRole('button', { name: '取消', exact: true }).click();
  await page.getByRole('button', { name: '模型请求', exact: true }).click(); const requests = page.getByRole('region', { name: '模型请求追踪', exact: true });
  const originalRequest = requests.getByRole('article').filter({ has: page.getByText('original-remote-lease-0', { exact: true }) });
  await expect(originalRequest).toHaveCount(1); await expect(originalRequest.getByText('original-remote-lease-0', { exact: true })).toBeVisible(); await expect(originalRequest.getByText('结果待核对', { exact: true })).toBeVisible();
  await expect(requests.getByText(/费用未知/)).toBeVisible(); await expect(requests.getByText(/原租约的完整历史请查任务交付包/)).toBeVisible(); expect(state.posts).toEqual([]); expect(state.errors).toEqual([]);
});

test('其他任务导致全局BLOCKED时本任务完整无问题的原预约仍可逐项核对', async ({ page }) => {
  const state = await modelRequestLeasesBrowserFixture(page), value = originalModelRequestLeases('model-task', 2);
  value.admission = { blocked: true, reason: '其他任务的历史原授予缺失' }; value.recovery = { state: 'BLOCKED', reason: 'other-task 仍有历史恢复问题' }; state.control.task = value;
  const dialog = await openModelTaskReconciliation(page); await expect(dialog.getByRole('alert')).toContainText('全局模型预约恢复或资源准入仍受阻');
  await expect(dialog.getByRole('alert')).toContainText('本次核对不代表全局恢复或其他任务已核对'); await confirmAllModelTaskRequests(page);
  await expect(dialog.getByRole('button', { name: '记录人工核对', exact: true })).toBeEnabled(); await dialog.getByRole('button', { name: '记录人工核对', exact: true }).click(); await expect(dialog).toBeHidden();
  expect(state.posts).toHaveLength(1); expect(state.posts[0].modelRequestReconciliations.map((item: any) => item.modelRequestLeaseId)).toEqual(['original-remote-lease-0', 'original-remote-lease-1']);
  expect(value.admission.blocked).toBe(true); expect(value.recovery.state).toBe('BLOCKED'); expect(state.errors).toEqual([]);
});

test('刷新、版本冲突及读取失败都清除确认，下一次提交采用重新读取的版本', async ({ page }) => {
  const state = await modelRequestLeasesBrowserFixture(page), dialog = await openModelTaskReconciliation(page); await confirmAllModelTaskRequests(page);
  const refreshed = originalModelRequestLeases('model-task', 2); refreshed.reservations.items.forEach(item => { item.version = 5; }); state.control.task = refreshed;
  await dialog.getByRole('button', { name: '重新读取未决调用', exact: true }).click();
  await expect(dialog.getByRole('checkbox', { name: /我已逐项核对原模型请求 original-model-request-0、.*版本 5/ })).toBeVisible();
  await expect(dialog.getByRole('checkbox', { name: /我已逐项核对原模型请求 original-model-request-0、.*版本 5/ })).not.toBeChecked();
  await expect(dialog.getByLabel('请求核对依据 · original-remote-lease-0', { exact: true })).toHaveValue(''); await expect(dialog.getByLabel('我已确认相关执行与子进程停止')).not.toBeChecked(); await expect(dialog.getByLabel('核对依据', { exact: true })).toHaveValue('');
  await confirmAllModelTaskRequests(page); state.control.postStatus = 409; await dialog.getByRole('button', { name: '记录人工核对', exact: true }).click();
  await expect(dialog.getByRole('alert')).toContainText('不能重用旧版本'); await expect(dialog.getByRole('checkbox', { name: /我已逐项核对原模型请求/ })).toHaveCount(0); await expect(dialog.getByRole('button', { name: '记录人工核对', exact: true })).toBeDisabled();
  expect(state.posts[0].modelRequestReconciliations.map((item: any) => item.expectedVersion)).toEqual([5, 5]);
  state.control.taskStatus = 503; await dialog.getByRole('button', { name: '重新读取未决调用', exact: true }).click(); await expect(dialog.getByRole('alert')).toContainText('原模型预约当前不可读');
  state.control.taskStatus = 200; state.control.postStatus = 200; refreshed.reservations.items.forEach(item => { item.version = 6; }); await dialog.getByRole('button', { name: '重新读取未决调用', exact: true }).click(); await confirmAllModelTaskRequests(page);
  await dialog.getByRole('button', { name: '记录人工核对', exact: true }).click(); await expect(dialog).toBeHidden();
  expect(state.posts[1].modelRequestReconciliations.map((item: any) => item.expectedVersion)).toEqual([6, 6]); expect(state.errors).toEqual([]);
});

test('任务页面暂停取消旧读取，迟到结果不会恢复确认或旧版本', async ({ page }) => {
  const state = await modelRequestLeasesBrowserFixture(page), dialog = await openModelTaskReconciliation(page); await confirmAllModelTaskRequests(page);
  state.control.holdTask = true; await dialog.getByRole('button', { name: '重新读取未决调用', exact: true }).click(); await expect.poll(() => state.taskReads().length).toBe(2);
  await page.evaluate(() => { window.dispatchEvent(new PageTransitionEvent('pagehide', { persisted: true })); window.dispatchEvent(new PageTransitionEvent('pageshow', { persisted: true })); });
  await expect(dialog.getByText(/连接或页面已暂停，原请求清单与核对确认已清除/)).toBeVisible(); state.control.releaseTask(); await expect.poll(() => state.control.taskReturned).toBe(2);
  await expect(dialog.getByRole('checkbox', { name: /我已逐项核对原模型请求/ })).toHaveCount(0); await expect(dialog.getByRole('button', { name: '记录人工核对', exact: true })).toBeDisabled();
  const next = originalModelRequestLeases('model-task', 2); next.reservations.items.forEach(item => { item.version = 7; }); state.control.task = next;
  await dialog.getByRole('button', { name: '重新读取未决调用', exact: true }).click(); await expect(dialog.getByRole('checkbox', { name: /我已逐项核对原模型请求 original-model-request-0、.*版本 7/ })).toBeVisible(); await expect(dialog.getByRole('checkbox', { name: /我已逐项核对原模型请求 original-model-request-0、.*版本 7/ })).not.toBeChecked();
  expect(state.posts).toEqual([]); expect(state.errors).toEqual([]);
});

test('关闭弹窗会取消原读取，重开后迟到结果不能覆盖新清单', async ({ page }) => {
  const state = await modelRequestLeasesBrowserFixture(page); state.control.holdTask = true; const dialog = await openModelTaskReconciliation(page);
  await expect.poll(() => state.taskReads().length).toBe(1); await dialog.getByRole('button', { name: '取消', exact: true }).click(); await expect(dialog).toBeHidden();
  const next = originalModelRequestLeases('model-task', 2); next.reservations.items.forEach(item => { item.version = 9; }); state.control.task = next;
  await page.getByRole('button', { name: '核对未知操作', exact: true }).click(); await expect(dialog.getByRole('checkbox', { name: /我已逐项核对原模型请求 original-model-request-0、.*版本 9/ })).toBeVisible();
  state.control.releaseTask(); await expect.poll(() => state.control.taskReturned).toBe(2);
  await expect(dialog.getByRole('checkbox', { name: /我已逐项核对原模型请求 original-model-request-0、.*版本 4/ })).toHaveCount(0); await expect(dialog.getByRole('button', { name: '记录人工核对', exact: true })).toBeDisabled();
  expect(state.posts).toEqual([]); expect(state.errors).toEqual([]);
});

test('任务断连及连接身份变化清除原确认，旧地址迟到结果不可提交', async ({ page }) => {
  const state = await modelRequestLeasesBrowserFixture(page), dialog = await openModelTaskReconciliation(page); await confirmAllModelTaskRequests(page);
  state.control.stateFailure = true; await page.evaluate(() => window.dispatchEvent(new Event('offline'))); await expect(page.getByRole('button', { name: '本地核心未连接', exact: true })).toBeVisible();
  await expect(dialog.getByText(/连接未确认，原请求清单与核对确认已清除/)).toBeVisible(); state.control.stateFailure = false; await page.evaluate(() => window.dispatchEvent(new Event('online')));
  await expect(page.getByRole('button', { name: '本地核心已连接', exact: true })).toBeVisible(); expect(state.taskReads()).toHaveLength(1);
  await dialog.getByRole('button', { name: '重新读取未决调用', exact: true }).click(); await confirmAllModelTaskRequests(page);
  state.control.holdTask = true; await dialog.getByRole('button', { name: '重新读取未决调用', exact: true }).click(); await expect.poll(() => state.taskReads().length).toBe(3);
  expect(state.taskReads()[2]).toEqual({ path: '/api/tasks/model-task/model-request-leases?limit=200', token: 'Bearer model-request-fixture-token', method: 'GET' });
  await expect(dialog.getByRole('checkbox', { name: /我已逐项核对原模型请求/ })).toHaveCount(0); await expect(dialog.getByRole('button', { name: '记录人工核对', exact: true })).toBeDisabled();
  await dialog.getByRole('button', { name: '取消', exact: true }).click(); await expect(dialog).toBeHidden();
  await page.getByRole('button', { name: '本地核心已连接', exact: true }).click(); const connectionDialog = page.getByRole('dialog', { name: '连接本地核心', exact: true });
  await connectionDialog.getByLabel('本机核心地址', { exact: true }).fill('/chosen'); await connectionDialog.getByLabel('访问令牌', { exact: true }).fill('chosen-task-token');
  const connectionVerified = page.waitForResponse(response => new URL(response.url()).pathname === '/chosen/api/state' && response.request().method() === 'GET');
  await connectionDialog.getByRole('button', { name: '连接并验证', exact: true }).click(); const verificationResponse = await connectionVerified;
  expect(verificationResponse.ok()).toBe(true); expect(verificationResponse.request().headers().authorization).toBe('Bearer chosen-task-token');
  await expect(connectionDialog).toBeHidden(); await expect(page.getByRole('button', { name: '本地核心已连接', exact: true })).toBeVisible(); expect(state.taskReads()).toHaveLength(3);
  const next = originalModelRequestLeases('model-task', 2); next.coreSessionId = 'chosen-core'; next.reservations.items.forEach(item => { item.version = 8; }); state.control.task = next;
  await page.getByRole('button', { name: '研发任务', exact: true }).click(); await page.getByRole('button', { name: '保留原模型调用的任务' }).click(); await page.getByRole('button', { name: '核对未知操作', exact: true }).click();
  await expect(dialog.getByRole('checkbox', { name: /我已逐项核对原模型请求 original-model-request-0、.*版本 8/ })).toBeVisible();
  await expect(dialog.getByRole('checkbox', { name: /我已逐项核对原模型请求/ })).toHaveCount(2);
  await expect(dialog.getByRole('checkbox')).toHaveCount(4); await expect(dialog.getByRole('textbox')).toHaveCount(3);
  for (const confirmation of await dialog.getByRole('checkbox').all()) await expect(confirmation).not.toBeChecked();
  for (const basis of await dialog.getByRole('textbox').all()) await expect(basis).toHaveValue('');
  await expect(dialog.getByRole('button', { name: '记录人工核对', exact: true })).toBeDisabled();
  state.control.releaseTask(); await expect.poll(() => state.control.taskReturned).toBe(4);
  expect(state.taskReads()[3]).toMatchObject({ path: '/chosen/api/tasks/model-task/model-request-leases?limit=200', token: 'Bearer chosen-task-token' });
  expect(state.taskReads()[3].method).toBe('GET');
  await expect(dialog.getByRole('checkbox', { name: /我已逐项核对原模型请求 original-model-request-0、.*版本 8/ })).toBeVisible(); await expect(dialog.getByRole('checkbox', { name: /我已逐项核对原模型请求 original-model-request-0、.*版本 8/ })).not.toBeChecked();
  await expect(dialog.getByRole('checkbox', { name: /我已逐项核对原模型请求 original-model-request-0、.*版本 4/ })).toHaveCount(0); expect(state.posts).toEqual([]); expect(state.errors).toEqual([]);
});
