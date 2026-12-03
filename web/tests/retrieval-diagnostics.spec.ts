import { expect, test, type Page } from '@playwright/test';
import type { KeywordSelectionDiagnostic, RetrievalDiagnosticPage, RetrievalFeedbackRecord, SourceRetrievalDiagnostic } from '../src/types';
import { openWorkspaceTask, workspaceFixture } from './fixtures/workspaces';

const projectId = 'workspace-project', taskId = 'workspace-task';
const sourceId = '00000000-0000-0000-0000-000000000052';
const candidateId = 'a'.repeat(64), digest = 'd'.repeat(64);
const button = (page: Page, name: string) => page.getByRole('button', { name, exact: true });

function source(id = sourceId): SourceRetrievalDiagnostic {
  return { id, kind: 'SOURCE_QUERY', taskId, projectId, agentRunId: 'run', modelRequestId: 'producer', toolCallId: 'tool-original',
    status: 'COMPLETED', toolState: 'ACKNOWLEDGED', queryStatus: 'PARTIAL', freshness: 'CAPTURED_OBSERVATION',
    query: { operation: 'symbols', name: 'deactivateSubscription', limit: 100 }, createdAt: '2026-12-03T02:00:00Z', elapsedMs: 27,
    snapshotId: 'snapshot', analysisViewId: `sha256:${digest}`, manifestDigest: 'b'.repeat(64), resultCount: 1, semanticLevel: 'CONFIRMED_BINDING',
    emptyMeaning: 'UNKNOWN_COVERAGE', reasons: ['DEPENDENCY_CLOSURE_UNPROVEN'], presentation: 'FULL_RESULT',
    engine: { name: 'typescript', version: '5.7.2', sha256: 'e'.repeat(64) },
    capabilities: { items: [{ name: 'SYMBOL', state: 'AVAILABLE', reason: '原 SOURCE actor 的固定 TypeScript 符号查询' }, { name: 'SEMANTIC', state: 'NOT_CONFIGURED', reason: '语义服务未配置' }] },
    captureCoverage: { sourceSetComplete: true, dependencyClosureComplete: false, gaps: [{ path: 'capture-policy', reason: 'DEPENDENCY_CLOSURE_UNPROVEN' }] },
    analyzerCoverage: { sourceCount: 1, completeSourceCount: 1 }, coverage: { sourceSetComplete: true, dependencyClosureComplete: false },
    supervisor: { outcome: 'RESPONSE_RECEIVED', cleanup: 'STOP_UNKNOWN' },
    candidates: [{ candidateId, ordinal: 1, groupId: 'group-original', symbolId: 'symbol-original', path: `src/${'账单模块'.repeat(12)}.ts`,
      namespace: 'PROJECT', kind: 'SOURCE', role: 'DEFINITION', version: `sha256:${digest}`, sha256: digest,
      range: { start: { line: 3, character: 7 }, end: { line: 3, character: 29 } } }],
    consumptions: [{ modelRequestId: 'consumer-unknown', state: 'UNKNOWN', remoteOutcome: 'UNKNOWN', requestKind: 'MODEL_RESPONSE', inputBytes: 4021,
      inputDigest: 'f'.repeat(64), messageIndex: 3, messageDigest: digest, omitted: false },
    { modelRequestId: 'consumer-compaction', state: 'SUCCEEDED', remoteOutcome: 'RESPONSE_RECEIVED', requestKind: 'CONTEXT_COMPACTION', inputBytes: 4387,
      inputDigest: '1'.repeat(64), messageIndex: 5, messageDigest: '2'.repeat(64), omitted: true }],
  };
}
function selection(): KeywordSelectionDiagnostic {
  return { id: 'query:original-keyword', kind: 'KEYWORD_SELECTION', queryId: 'original-keyword', status: 'CAPTURED_OBSERVATION',
    selections: [{ selectionOrdinal: 3, projectId, queryId: 'original-keyword', candidateId: 'c'.repeat(64), sourceKind: 'PROJECT_MEMORY', snapshotId: 'memory-snapshot',
      sourceView: digest, contentVersion: digest, contentDigest: digest, excerptDigest: digest, location: { memoryId: 'business-note', memoryVersion: 2, line: 1 }, selectionReason: 'USER_SELECTED' }],
    query: { id: 'original-keyword', projectId, status: 'PARTIAL', condition: { kind: 'KEYWORD_V1', query: '退订', sourceKinds: ['PROJECT_MEMORY'], limit: 100 },
      capabilities: { items: [{ name: 'SYMBOL', state: 'ACTOR_UNSUPPORTED', reason: '项目关键词入口无 SOURCE actor' }] },
      timing: { elapsedMillis: 42 }, coverage: { sources: { PROJECT_MEMORY: { snapshotId: 'memory-snapshot', manifestDigest: '3'.repeat(64) } } } },
    consumptions: [],
  };
}

async function openDiagnostics(page: Page) {
  await openWorkspaceTask(page); await button(page, '检索诊断').click();
  return page.getByRole('region', { name: '任务检索诊断' });
}

for (const width of [1440, 430]) test(`原关键词能力、SOURCE覆盖与普通/压缩真实消息分别展示 ${width}px`, async ({ page }, testInfo) => {
  await page.setViewportSize({ width, height: 1000 }); const fixture = await workspaceFixture(page);
  await page.route('**/api/tasks/workspace-task/retrieval-diagnostics?*', route => route.fulfill({ json: { selections: [selection()], diagnostics: [source()], cursor: 19, hasMore: false } satisfies RetrievalDiagnosticPage }));
  const panel = await openDiagnostics(page); const keyword = panel.locator('.retrieval-diagnostic').first(), sourceCard = panel.locator('.retrieval-diagnostic').last();
  await expect(keyword).toContainText('任务选材顺序 #3'); await expect(keyword).toContainText('尚无后续请求绑定');
  await keyword.getByText('原查询能力、覆盖与版本', { exact: true }).click(); await expect(keyword).toContainText('ACTOR_UNSUPPORTED');
  await expect(sourceCard).toContainText('符号：deactivateSubscription'); await expect(sourceCard).toContainText('AVAILABLE');
  await expect(sourceCard).toContainText('DEPENDENCY_CLOSURE_UNPROVEN'); await expect(sourceCard).toContainText('远端接收未知');
  await expect(sourceCard).toContainText('压缩请求'); await expect(sourceCard).toContainText('仅包含结果省略回执');
  for (const name of ['捕获覆盖', '分析覆盖', '合并覆盖', '来源与固定引擎版本', '监管结果与停止事实']) await sourceCard.getByText(name, { exact: true }).click();
  await expect(sourceCard).toContainText('completeSourceCount'); await expect(sourceCard).toContainText('false（否）');
  await expect(sourceCard).toContainText('STOP_UNKNOWN'); await expect(sourceCard).toContainText('b'.repeat(64));
  await expect(sourceCard).toContainText('语言引擎的符号绑定不表示语义检索服务已启用');
  await expect.poll(() => page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true);
  await sourceCard.scrollIntoViewIfNeeded(); await page.screenshot({ path: testInfo.outputPath(`retrieval-diagnostics-${width}.png`) });
  expect(fixture.errors).toEqual([]);
});

test('用户选材的原查询为TypeScript符号时保留符号名称和总数未知标签', async ({ page }) => {
  await workspaceFixture(page); const selected = selection();
  selected.query!.condition = { kind: 'TYPESCRIPT_SYMBOL_V1', query: 'sharedSubscription', sourceKinds: ['PROJECT_FILES'], limit: 100 };
  selected.query!.coverage = { sources: { PROJECT_FILES: { query: { scanComplete: false, sourceSetComplete: false,
    candidateCount: 100, returnedCount: 100, totalCountKnown: false, resultLimitReached: true } } } };
  selected.selections[0] = { ...selected.selections[0], sourceKind: 'PROJECT_FILES', location: { relativePath: 'src/subscription.ts', line: 4 } };
  await page.route('**/api/tasks/workspace-task/retrieval-diagnostics?*', route => route.fulfill({ json: { selections: [selected], diagnostics: [], cursor: 0, hasMore: false } satisfies RetrievalDiagnosticPage }));
  await page.route('**/api/tasks/workspace-task/retrieval-feedback?*', route => route.fulfill({ json: { feedback: [], cursor: 0, hasMore: false } }));
  const panel = await openDiagnostics(page); await expect(panel).toContainText('原符号名称'); await expect(panel).not.toContainText('原关键词');
  await panel.getByText('原查询能力、覆盖与版本', { exact: true }).click(); await expect(panel).toContainText('总命中数未知');
  await panel.getByRole('button', { name: '报告缺失参考', exact: true }).click();
  const dialog = page.getByRole('dialog', { name: '检索人工意见' }); await expect(dialog).toContainText('原符号查询 original-keyword');
  await expect(dialog).not.toContainText('原关键词查询');
});

test('SOURCE按返回游标翻页，固定选材不重复；模型请求可精确返回不在当前页的原诊断', async ({ page }) => {
  await workspaceFixture(page); const pages: string[] = [], details: string[] = [], requestQueries: string[] = [];
  const newer = source(), oldId = '00000000-0000-0000-0000-000000000051', older = source(oldId); older.query.name = 'originalHistoricalSymbol';
  await page.route('**/api/tasks/workspace-task/retrieval-diagnostics**', route => {
    const url = new URL(route.request().url());
    if (url.pathname.endsWith('/retrieval-diagnostics')) {
      pages.push(url.search); const before = url.searchParams.get('before');
      return route.fulfill({ json: { selections: [selection()], diagnostics: [before === '987' ? older : newer], cursor: before === '987' ? 400 : 987, hasMore: before !== '987' } });
    }
    details.push(decodeURIComponent(url.pathname.split('/').at(-1)!)); return route.fulfill({ json: older });
  });
  await page.route('**/api/tasks/workspace-task/model-requests?*', route => {
    const query = new URL(route.request().url()).searchParams.get('q') || ''; requestQueries.push(query);
    return route.fulfill({ json: { requests: [{ id: query, taskId, stage: 'analysis', agentRunId: 'run', sequence: 2, attempt: 1, engine: 'API', unit: 'API_REQUEST', state: 'UNKNOWN', remoteOutcome: 'UNKNOWN', createdAt: '2026-12-03T02:00:00Z',
      toolRetrievalContext: [{ diagnosticId: oldId, producerModelRequestId: 'producer', toolCallId: 'tool-original', messageIndex: 3, messageDigest: digest, omitted: false }] }], cursor: 0, hasMore: false } });
  });
  const panel = await openDiagnostics(page); await button(page, '加载更早 SOURCE 记录').click();
  await expect(panel.getByText('符号：originalHistoricalSymbol', { exact: true })).toBeVisible(); await expect(panel.getByText('用户选材 · 1 项', { exact: true })).toHaveCount(1);
  expect(pages.at(-1)).toContain('before=987');
  await panel.getByRole('button', { name: '查看该模型请求', exact: true }).first().click();
  await expect.poll(() => requestQueries.at(-1)).toBe('consumer-unknown');
  await page.getByText('请求输入中的 SOURCE 工具消息（1 条）', { exact: true }).click(); await button(page, '查看 SOURCE 检索诊断').click();
  await expect.poll(() => details.at(-1)).toBe(oldId); await expect(page.locator('.retrieval-diagnostic.focused')).toContainText('originalHistoricalSymbol');
  expect(pages.at(-1)).toContain('before=0');
});

test('SOURCE反馈提交核心不透明候选编号，scope内其他目标意见不串入本目标', async ({ page }) => {
  await workspaceFixture(page); const records: RetrievalFeedbackRecord[] = [{ id: 'other', requestId: 'other-input', projectId, taskId,
    target: { diagnosticId: 'other-diagnostic', candidateId: '9'.repeat(64) }, kind: 'IRRELEVANT', comment: '其他来源的判断', authorSource: 'LOCAL_OWNER_ANNOTATION', createdAt: '2026-12-03T01:00:00Z', historyState: 'CURRENT' }];
  let posted: Record<string, any> | undefined;
  await page.route('**/api/tasks/workspace-task/retrieval-diagnostics?*', route => route.fulfill({ json: { selections: [], diagnostics: [source()], cursor: 0, hasMore: false } }));
  await page.route('**/api/tasks/workspace-task/retrieval-feedback?*', route => route.fulfill({ json: { feedback: records, cursor: 0, hasMore: false } }));
  await page.route('**/api/tasks/workspace-task/retrieval-feedback', route => {
    posted = route.request().postDataJSON(); const saved: RetrievalFeedbackRecord = { ...posted as any, id: 'saved', projectId, taskId,
      authorSource: 'LOCAL_OWNER_ANNOTATION', createdAt: '2026-12-03T02:00:00Z', historyState: 'CURRENT', targetVersion: { snapshotId: 'snapshot', analysisViewId: `sha256:${digest}` } };
    records.unshift(saved); return route.fulfill({ json: saved });
  });
  const panel = await openDiagnostics(page); await panel.getByRole('button', { name: '标记无关资料', exact: true }).click();
  const dialog = page.getByRole('dialog'); await expect(dialog).not.toContainText('其他来源的判断');
  await dialog.getByLabel('判断依据（可选）').fill('命中的是另一项业务'); await dialog.getByRole('button', { name: '记录意见', exact: true }).click();
  await expect(dialog.getByRole('status').filter({ hasText: '人工意见已记录' })).toBeVisible();
  expect(posted!.target).toEqual({ diagnosticId: sourceId, candidateId }); expect(JSON.stringify(posted)).not.toMatch(/group-original|symbol-original|src\//);
  await dialog.getByText('意见关联的捕获版本', { exact: true }).click(); await expect(dialog).toContainText(`sha256:${digest}`);
});

test('诊断读取迟到不覆盖重开的页，410撤回时清空原定位', async ({ page }) => {
  await workspaceFixture(page); let release!: () => void, reads = 0, returned = false, withdrawn = false;
  const gate = new Promise<void>(resolve => { release = resolve; });
  await page.route('**/api/tasks/workspace-task/retrieval-diagnostics?*', async route => {
    if (withdrawn) return route.fulfill({ status: 410, json: { message: '原来源已撤回' } });
    const first = ++reads === 1, item = source(); item.query.name = first ? 'lateOldSymbol' : 'currentSymbol';
    if (first) await gate;
    await route.fulfill({ json: { selections: [], diagnostics: [item], cursor: 0, hasMore: false } }).catch(() => {}); if (first) returned = true;
  });
  await openDiagnostics(page); await expect.poll(() => reads).toBe(1); await button(page, '协作计划').click(); await button(page, '检索诊断').click();
  await expect(page.getByText('符号：currentSymbol', { exact: true })).toBeVisible(); release(); await expect.poll(() => returned).toBe(true);
  await expect(page.getByText('符号：lateOldSymbol', { exact: true })).toHaveCount(0); withdrawn = true; await button(page, '刷新诊断').click();
  await expect(page.getByRole('alert')).toContainText('原来源已撤回'); await expect(page.locator('.retrieval-diagnostic')).toHaveCount(0);
});

for (const width of [1440, 430]) test(`SOURCE原读取不可用时不按无命中展示，已有候选意见仍沿原目标更正撤回 ${width}px`, async ({ page }, testInfo) => {
  await page.setViewportSize({ width, height: 1000 }); await workspaceFixture(page);
  const original: RetrievalFeedbackRecord = { id: 'original-opinion', requestId: 'original-input', projectId, taskId,
    target: { diagnosticId: sourceId, candidateId }, kind: 'IRRELEVANT', comment: '已记录的原候选判断',
    authorSource: 'LOCAL_OWNER_ANNOTATION', createdAt: '2026-12-03T02:00:00Z', historyState: 'CURRENT', targetVersion: { analysisViewId: 'original-view' } };
  const records: RetrievalFeedbackRecord[] = [original, { ...original, id: 'other-opinion', target: { diagnosticId: 'other-diagnostic', candidateId }, comment: '别的诊断的判断' }];
  const posted: Record<string, any>[] = [];
  const unavailable: SourceRetrievalDiagnostic = { id: sourceId, kind: 'SOURCE_QUERY', projectId, taskId, modelRequestId: 'producer',
    status: 'COMPLETED', visibility: 'SOURCE_UNAVAILABLE', freshness: 'SOURCE_UNAVAILABLE', query: {}, candidates: [], consumptions: [] };
  await page.route('**/api/tasks/workspace-task/retrieval-diagnostics?*', route => route.fulfill({ json: { selections: [], diagnostics: [unavailable], cursor: 0, hasMore: false } }));
  await page.route('**/api/tasks/workspace-task/retrieval-feedback?*', route => route.fulfill({ json: { feedback: records, cursor: 0, hasMore: false } }));
  await page.route('**/api/tasks/workspace-task/retrieval-feedback', route => {
    const body = route.request().postDataJSON(); posted.push(body);
    const previous = records.find(item => item.id === body.supersedesId)!; previous.historyState = 'SUPERSEDED';
    const next: RetrievalFeedbackRecord = { ...body, id: `revision-${posted.length}`, projectId, taskId, targetVersion: original.targetVersion,
      authorSource: 'LOCAL_OWNER_ANNOTATION', createdAt: '2026-12-03T03:00:00Z', historyState: body.kind === 'WITHDRAWAL' ? 'WITHDRAWN' : 'CURRENT' };
    records.unshift(next); return route.fulfill({ json: next });
  });
  const panel = await openDiagnostics(page);
  await expect(panel).toContainText('SOURCE_UNAVAILABLE'); await expect(panel).toContainText('不能按无命中处理');
  await expect(panel.getByRole('button', { name: '报告缺失参考', exact: true })).toHaveCount(0);
  await expect(panel.getByRole('button', { name: '标记无关资料', exact: true })).toHaveCount(0);
  await expect(panel.getByRole('region', { name: 'SOURCE 覆盖事实' })).toHaveCount(0);
  await expect(panel.getByText('本次没有已记录候选', { exact: false })).toHaveCount(0);
  await expect(panel.getByRole('region', { name: '实际请求绑定' })).toHaveCount(0);
  await button(page, '查看已记录意见').click(); const dialog = page.getByRole('dialog', { name: '检索人工意见' });
  await expect(dialog).toContainText(original.comment); await expect(dialog).not.toContainText('别的诊断的判断');
  const header = await dialog.locator(':scope > header').boundingBox(), notes = await dialog.locator('.retrieval-feedback > .form-note').all();
  const firstNote = await notes[0].boundingBox(), secondNote = await notes[1].boundingBox();
  expect(firstNote!.y).toBeGreaterThan(header!.y + header!.height); expect(secondNote!.y).toBeGreaterThanOrEqual(firstNote!.y + firstNote!.height);
  await expect(dialog.getByRole('button', { name: '记录意见', exact: true })).toHaveCount(0);
  await dialog.getByRole('button', { name: '更正此意见', exact: true }).click();
  await dialog.getByLabel('判断依据（可选）').fill('更正已有判断，不恢复旧来源。'); await dialog.getByRole('button', { name: '记录意见', exact: true }).click();
  await expect(dialog.getByRole('status').filter({ hasText: '人工意见已记录' })).toBeVisible();
  await expect(dialog.getByRole('button', { name: '记录意见', exact: true })).toHaveCount(0);
  await dialog.getByRole('button', { name: '撤回此意见', exact: true }).click(); await dialog.getByRole('button', { name: '记录意见', exact: true }).click();
  await expect(dialog.getByRole('status').filter({ hasText: '撤回意见已记录' })).toBeVisible();
  expect(posted).toHaveLength(2); expect(posted[0].supersedesId).toBe('original-opinion'); expect(posted[1].supersedesId).toBe('revision-1');
  expect(posted.every(body => JSON.stringify(body.target) === JSON.stringify(original.target) && !Object.hasOwn(body, 'targetVersion'))).toBe(true);
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true);
  await page.screenshot({ path: testInfo.outputPath(`source-unavailable-history-${width}.png`) });
});
