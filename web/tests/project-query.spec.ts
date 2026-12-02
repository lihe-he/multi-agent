import { expect, test, type Page } from '@playwright/test';
import type { Memory, ProjectQueryResponse, RetrievalCandidate, RetrievalSourceKind } from '../src/types';

const kinds: RetrievalSourceKind[] = ['PROJECT_FILES', 'PROJECT_MEMORY', 'SESSION_MESSAGES'];
type Condition = ProjectQueryResponse['query']['condition'];
type Body = { requestId: string; condition: Condition & { kind: string } };
const button = (page: Page, name: string) => page.getByRole('button', { name, exact: true });
const input = (page: Page) => page.getByRole('textbox', { name: '统一检索关键词' });

function candidate(source: RetrievalSourceKind, ordinal: number, excerpt: string, projectId = 'a'): RetrievalCandidate {
  const location = source === 'PROJECT_FILES' ? { relativePath: `src/模块-${ordinal}.ts`, line: 17 }
    : source === 'PROJECT_MEMORY' ? { memoryId: 'm1', kind: 'RULE', source: '发布规范', memoryVersion: 2, line: 2 }
    : { sessionId: 's1', sessionTitle: '发布讨论', sessionVersion: 3, messageId: 'msg1', sequence: 12, taskId: 'task1', line: 1 };
  return { ordinal, id: `${source}-${ordinal}`, attribution: { projectId, sourceKind: source }, contentDigest: 'a'.repeat(64),
    observedAt: '2026-12-01T09:00:00Z', location, excerpt, freshness: source === 'PROJECT_FILES' ? 'CAPTURED_OBSERVATION' : 'CURRENT' };
}

function record(condition: Condition, candidates: RetrievalCandidate[], projectId = 'a'): ProjectQueryResponse {
  const id = `query-${projectId}`;
  return { query: { id, projectId, condition, status: 'COMPLETED', coverage: { query: { scanComplete: true, sourceSetComplete: true,
      candidateCount: candidates.length, returnedCount: candidates.length, resultLimitTruncated: false } } },
    page: { queryId: id, candidates, cursor: candidates.at(-1)?.ordinal ?? 0, hasMore: false } };
}

async function openKnowledge(page: Page, memories: Memory[] = []) {
  await page.route('**/workbench-config.json', route => route.fulfill({ json: { apiBaseUrl: '' } }));
  await page.route('**/api/state', route => route.fulfill({ json: { projects: ['a', 'b'].map(id => ({ id, name: `项目 ${id}`, path: `fixture/${id}` })),
    tasks: [], routes: [], profiles: [], memories, system: {} } }));
  await page.goto('/');
  await expect(button(page, '本地核心已连接')).toBeVisible();
  await button(page, '上下文与记忆').click();
  await button(page, '统一检索').click();
}

test('混合来源保留定位、覆盖与截断事实，翻页和重读复核数据库候选', async ({ page }, testInfo) => {
  let condition: Condition;
  const requests: string[] = [];
  await page.route('**/api/projects/a/queries**', async route => {
    const url = new URL(route.request().url()); requests.push(`${route.request().method()} ${url.pathname}${url.search}`);
    if (route.request().method() === 'POST') {
      const body = route.request().postDataJSON() as Body; condition = body.condition;
      expect(body.requestId.length).toBeGreaterThanOrEqual(8);
      expect(body.condition).toEqual({ kind: 'KEYWORD_V1', query: '发布', sourceKinds: kinds, limit: 500 });
    }
    const after = Number(url.searchParams.get('afterOrdinal') || 0);
    const rows = Array.from({ length: 100 }, (_, i) => candidate('PROJECT_FILES', after + i + 1, `发布文件 ${after + i + 1}`));
    if (!after) {
      rows[1] = candidate('PROJECT_MEMORY', 2, '发布时应复核记忆'); rows[2] = candidate('SESSION_MESSAGES', 3, '会话中已确认发布');
      rows[1].location.source = '发布规范𠮷'; rows[1].location.sourceTruncated = true;
      if (route.request().method() === 'GET') {
        rows[1].freshness = 'STALE'; rows[1].location.source = '过期记忆来源';
        rows[2].freshness = 'STALE'; rows[2].location.sessionTitle = '过期会话标题';
      }
    }
    const response = record(condition, rows); response.page.hasMore = true; response.query.status = 'PARTIAL';
    response.query.coverage = { query: { scanComplete: true, sourceSetComplete: false, candidateCount: 527, returnedCount: 500, resultLimitTruncated: true },
      sources: { PROJECT_MEMORY: { snapshotId: 'memory-snapshot', consistency: 'TRANSACTIONAL_DB_CAPTURE', capture: { capturedCount: 20, omittedCount: 1, failedCount: 0 }, query: {
        scanComplete: true, sourceSetComplete: false, candidateCount: 7, returnedCount: 7, reasonCounts: { DB_ROW_BYTE_LIMIT: 1 } } } } };
    await route.fulfill({ json: response });
  });
  await openKnowledge(page);
  const files = page.getByRole('checkbox', { name: '项目文件' }); await files.uncheck();
  await input(page).fill('发布'); await expect(button(page, '检索')).toBeDisabled(); await files.check();
  await page.getByRole('checkbox', { name: '项目记忆' }).check(); await page.getByRole('checkbox', { name: '会话记录' }).check();
  await button(page, '检索').click();
  await expect(page.getByText('匹配 527 条 · 返回 500 条 · 本页 100 条')).toBeVisible();
  await expect(page.getByText('扫描完整度 完整 · 来源覆盖 不完整')).toBeVisible(); await expect(page.getByText(/达到本次 500 条/)).toBeVisible();
  await page.getByText('覆盖明细与查询编号').click();
  await expect(page.getByText('数据库事务快照')).toBeVisible(); await expect(page.getByTitle('DB_ROW_BYTE_LIMIT')).toHaveText('单条记录超过字节上限 × 1');
  const file = page.locator('article[data-source-kind="PROJECT_FILES"]').first();
  await expect(file).toContainText('src/模块-1.ts'); await expect(file).toContainText('第 17 行'); await expect(file).toContainText('捕获时的文件');
  const memory = page.locator('article[data-source-kind="PROJECT_MEMORY"]'), session = page.locator('article[data-source-kind="SESSION_MESSAGES"]');
  await expect(memory).toContainText('发布规范𠮷'); await expect(memory).toContainText('来源节选'); await expect(memory).toContainText('记忆版本 2');
  await expect(session).toContainText('消息 #12'); await expect(session).toContainText('会话版本 3');
  await session.getByText('来源记录').click(); await expect(session.getByText('msg1')).toBeVisible(); await expect(session.getByText('task1')).toBeVisible();
  for (const width of [1440, 430]) {
    await page.setViewportSize({ width, height: 1000 });
    await expect.poll(() => page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true);
    await page.evaluate(() => window.scrollTo(0, 0)); await page.screenshot({ path: testInfo.outputPath(`query-${width}.png`) });
  }
  const top = page.getByRole('navigation', { name: '候选分页（列表顶部）' }), bottom = page.getByRole('navigation', { name: '候选分页（列表底部）' });
  await bottom.getByRole('button', { name: '下一页' }).click(); await expect(top.getByText('第 2 页')).toBeVisible();
  await expect(page.locator('.project-query-page')).toBeFocused();
  await expect(page.getByText('发布文件 101', { exact: true })).toBeVisible();
  expect(requests.at(-1)).toBe('GET /api/projects/a/queries/query-a/candidates?afterOrdinal=100&limit=100');
  await top.getByRole('button', { name: '上一页' }).click(); await expect(memory).toHaveAttribute('data-freshness', 'STALE');
  await expect(memory).toContainText('m1'); await expect(session).toContainText('s1');
  for (const stale of ['发布时应复核记忆', '会话中已确认发布', '过期记忆来源', '过期会话标题', 'task1']) await expect(page.getByText(stale, { exact: true })).toHaveCount(0);
  await expect(memory).not.toContainText('来源节选');
  await button(page, '刷新此查询').click(); await expect(session).toHaveAttribute('data-freshness', 'STALE');
  expect(requests).toEqual(['POST /api/projects/a/queries', 'GET /api/projects/a/queries/query-a/candidates?afterOrdinal=100&limit=100',
    'GET /api/projects/a/queries/query-a', 'GET /api/projects/a/queries/query-a']);
});

test('丢失响应后沿用请求编号，区分未结束、缺失覆盖、读取错误和捕获失败', async ({ page }) => {
  const bodies: Body[] = []; let reads = 0;
  await page.route('**/api/projects/a/queries**', route => {
    if (route.request().method() === 'POST') {
      bodies.push(route.request().postDataJSON());
      if (bodies.length === 1) return route.abort('failed');
      const response = record(bodies.at(-1)!.condition, []); response.query.status = 'CAPTURING'; response.query.coverage = {};
      return route.fulfill({ json: response });
    }
    if (++reads === 1) return route.fulfill({ status: 503, json: { message: '账本暂时不可读' } });
    const response = record(bodies.at(-1)!.condition, []); response.query.status = 'FAILED';
    response.query.coverage = { scanComplete: false, sourceSetComplete: false, candidateCount: 0, returnedCount: 0, reasonCounts: { CAPTURE_FAILED: 1 } };
    response.query.result = { errorCode: 'CAPTURE_FAILED', errorType: 'IOException' };
    return route.fulfill({ json: response });
  });
  await openKnowledge(page); await input(page).fill('诊断'); await button(page, '检索').click();
  await expect(page.getByRole('alert')).toContainText('沿用本次请求编号'); await button(page, '重试检索').click();
  expect(bodies[0].requestId).toBe(bodies[1].requestId);
  await expect(page.getByText('查询尚未结束')).toBeVisible(); await expect(page.getByText('扫描完整度 未知 · 来源覆盖 未知')).toBeVisible();
  await expect(page.getByText('匹配 未知 条 · 返回 未知 条 · 本页 0 条')).toBeVisible(); await button(page, '刷新此查询').click();
  await expect(page.getByRole('alert')).toContainText('账本暂时不可读'); await button(page, '重试读取此页').click();
  await expect(page.getByText('查询未提供可用结果')).toBeVisible(); await expect(page.getByText(/失败原因.*CAPTURE_FAILED/)).toBeVisible();
  await expect(page.getByText('匹配 0 条 · 返回 0 条 · 本页 0 条')).toBeVisible();
  await button(page, '重新检索').click(); await expect(page.getByText('查询尚未结束')).toBeVisible();
  expect(bodies).toHaveLength(3); expect(bodies[2].requestId).not.toBe(bodies[1].requestId); expect(reads).toBe(2);
});

test('分页授权被撤销时隐藏先前摘录，后续翻页响应无法写入新查询', async ({ page }) => {
  let firstCondition: Condition, reads = 0, returned = false, release!: () => void;
  const gate = new Promise<void>(resolve => { release = resolve; });
  await page.route('**/api/projects/a/queries**', async route => {
    if (route.request().method() === 'POST') {
      const { condition } = route.request().postDataJSON() as Body, original = condition.query === '初次';
      if (original) firstCondition = condition;
      const rows = original ? Array.from({ length: 100 }, (_, i) => candidate('PROJECT_FILES', i + 1, `初次证据 ${i + 1}`)) : [candidate('PROJECT_FILES', 1, '其他查询的结果')];
      const response = record(condition, rows); response.page.hasMore = original;
      return route.fulfill({ json: response });
    }
    if (++reads === 1) return route.fulfill({ status: 409, json: { message: '查询授权版本已变化' } });
    await gate; await route.fulfill({ json: record(firstCondition, [candidate('PROJECT_FILES', 101, '前次翻页证据')]) }).catch(() => {}); returned = true;
  });
  await openKnowledge(page); await input(page).fill('初次'); await button(page, '检索').click();
  await expect(page.getByText('初次证据 1', { exact: true })).toBeVisible();
  await page.getByRole('navigation', { name: '候选分页（列表顶部）' }).getByRole('button', { name: '下一页' }).click();
  await expect(page.getByRole('alert')).toContainText('查询授权版本已变化'); await expect(page.locator('.project-query-results pre')).toHaveCount(0);
  await button(page, '重试读取此页').click(); await expect.poll(() => reads).toBe(2); await input(page).fill('其他'); await button(page, '检索').click();
  await expect(page.getByText('其他查询的结果')).toBeVisible(); release(); await expect.poll(() => returned).toBe(true);
  await expect(page.locator('.project-query-results pre')).toHaveText(['其他查询的结果']);
});

for (const change of ['关键词', '来源', '项目', '离开页面', '同项目的新连接']) test(`${change}变化时丢弃迟到响应并解锁新查询`, async ({ page }) => {
  const bodies: Body[] = []; let release!: () => void; let oldReturned = false;
  const gate = new Promise<void>(resolve => { release = resolve; });
  await page.route('**/api/projects/*/queries', async route => {
    const body: Body = route.request().postDataJSON(), id = new URL(route.request().url()).pathname.split('/').at(-2)!;
    bodies.push(body); const first = bodies.length === 1;
    if (first) await gate;
    const response = record(body.condition, [candidate('PROJECT_FILES', 1, first ? '旧请求摘录' : '新请求摘录', id)], id);
    await route.fulfill({ json: response }).catch(() => {});
    if (first) oldReturned = true;
  });
  await openKnowledge(page); await input(page).fill('原查询'); await button(page, '检索').click(); await expect.poll(() => bodies.length).toBe(1);
  await expect(button(page, '检索中')).toBeDisabled(); await input(page).press('Enter');
  if (change === '关键词') await input(page).fill('新查询');
  if (change === '来源') await page.getByRole('checkbox', { name: '项目记忆' }).check();
  if (change === '项目') await page.getByLabel('选择项目').selectOption('b');
  if (change === '离开页面') { await button(page, '项目总览').click(); await button(page, '上下文与记忆').click(); await button(page, '统一检索').click(); }
  if (change === '同项目的新连接') {
    await button(page, '本地核心已连接').click(); await page.getByLabel('访问令牌', { exact: true }).fill('new-fixture-token');
    await button(page, '连接并验证').click(); await expect(page.getByRole('dialog')).toBeHidden();
  }
  if (change !== '关键词' && change !== '来源') { await expect(input(page)).toHaveValue(''); await input(page).fill('原查询'); }
  await button(page, '检索').click(); await expect(page.getByText('新请求摘录')).toBeVisible(); release();
  await expect.poll(() => oldReturned).toBe(true); await expect(page.getByText('旧请求摘录')).toHaveCount(0);
  await expect(page.getByText('新请求摘录')).toBeVisible(); expect(bodies).toHaveLength(2); expect(bodies[0].requestId).not.toBe(bodies[1].requestId);
});

test('本机修订、停用和删除记忆后清除旧摘录，搜索条件保留', async ({ page }) => {
  const memories: Memory[] = [{ id: 'm1', projectId: 'a', kind: 'RULE', source: '本地规范', content: '发布应遵守旧流程', version: 1, status: 'ACTIVE' }];
  await page.route('**/api/memories/m1', route => {
    if (route.request().method() === 'DELETE') memories.splice(0);
    else Object.assign(memories[0], route.request().postDataJSON(), { version: (memories[0].version ?? 0) + 1 });
    return route.fulfill({ json: memories[0] ?? { deleted: true } });
  });
  await page.route('**/api/projects/a/queries', route => {
    const { condition } = route.request().postDataJSON() as Body;
    const memory = memories[0], rows = memory?.status === 'ACTIVE' ? [candidate('PROJECT_MEMORY', 1, memory.content)] : [];
    return route.fulfill({ json: record(condition, rows) });
  });
  await openKnowledge(page, memories); await page.getByRole('checkbox', { name: '项目记忆' }).check();
  await input(page).fill('发布'); await button(page, '检索').click();
  const tab = button(page, '项目记忆'), searchTab = button(page, '统一检索'), excerpts = page.locator('.project-query-results pre');
  await expect(excerpts).toHaveText(['发布应遵守旧流程']); await tab.click();
  await expect(page.locator('.memory-card footer button')).toHaveCount(3);
  await button(page, '编辑记忆').click(); await page.getByRole('dialog').getByLabel('内容').fill('发布应遵守新流程'); await button(page, '保存记忆').click();
  await expect(page.locator('.memory-card p')).toHaveText('发布应遵守新流程'); await searchTab.click();
  await expect(input(page)).toHaveValue('发布'); await expect(excerpts).toHaveCount(0); await button(page, '检索').click();
  await expect(excerpts).toHaveText(['发布应遵守新流程']); await tab.click(); await button(page, '停用记忆').click();
  await expect(button(page, '启用记忆')).toBeVisible(); await searchTab.click(); await expect(excerpts).toHaveCount(0);
  await button(page, '检索').click(); await expect(page.getByText('在所选来源中未找到匹配')).toBeVisible();
  await tab.click(); await button(page, '启用记忆').click(); await expect(button(page, '停用记忆')).toBeVisible();
  await searchTab.click(); await button(page, '检索').click(); await expect(excerpts).toHaveText(['发布应遵守新流程']);
  await tab.click(); page.once('dialog', dialog => dialog.accept()); await button(page, '删除记忆').click();
  await expect(page.locator('.memory-card')).toHaveCount(0); await searchTab.click(); await expect(excerpts).toHaveCount(0);
  await button(page, '检索').click(); await expect(page.getByText('在所选来源中未找到匹配')).toBeVisible();
});
