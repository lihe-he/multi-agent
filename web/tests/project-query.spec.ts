import { expect, test, type Page } from '@playwright/test';
import type { Memory, ProjectQueryResponse, RetrievalCandidate, RetrievalFeedbackRecord, RetrievalSourceKind, Route, Task } from '../src/types';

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

async function openKnowledge(page: Page, memories: Memory[] = [], routes: Route[] = [], tasks: Task[] = []) {
  await page.route('**/workbench-config.json', route => route.fulfill({ json: { apiBaseUrl: '' } }));
  await page.route('**/api/state', route => route.fulfill({ json: { projects: ['a', 'b'].map(id => ({ id, name: `项目 ${id}`, path: `fixture/${id}` })),
    tasks, routes, profiles: [], memories, system: {} } }));
  await page.goto('/');
  await expect(button(page, '本地核心已连接')).toBeVisible();
  await button(page, '上下文与记忆').click();
  await button(page, '统一检索').click();
}

const apiRoute: Route = { id: 'api', name: '检索夹具 API', engine: 'API', model: 'fixture', enabled: true };
const cliRoute: Route = { id: 'cli', name: 'CLI 运行器', engine: 'CODEX', enabled: true };
const pick = (page: Page, ordinal: number) => page.getByRole('checkbox', { name: `选择第 ${ordinal} 条作为任务资料`, exact: true });
const draftButton = (page: Page) => button(page, '用所选资料创建任务');

async function fillTask(page: Page) {
  const dialog = page.getByRole('dialog');
  await dialog.getByLabel('任务名称', { exact: true }).fill('核对交付');
  await dialog.getByLabel('你希望完成什么？').fill('核对目标代码');
  await dialog.getByLabel('验收条件', { exact: true }).fill('固定原结果');
  await dialog.getByLabel('必要验证命令').fill('node verify.mjs');
}

function navigableSymbolRecord(): ProjectQueryResponse {
  const root = symbolRecord({ kind: 'TYPESCRIPT_SYMBOL_V1', query: 'deactivateSubscription', sourceKinds: ['PROJECT_FILES'], limit: 100 });
  root.query.revision = 3;
  Object.assign(root.query.result!, { captureSnapshotId: 'capture-fixed', publicationSnapshotId: 'capture-fixed', rootQueryId: root.query.id,
    navigation: { proofVersion: 1, available: true, operations: ['definition', 'references'] } });
  return root;
}

function relationRecord(root: ProjectQueryResponse, parent: ProjectQueryResponse['query'], anchor: RetrievalCandidate,
                        operation: 'definition' | 'references', id: string, includeDeclaration = true): ProjectQueryResponse {
  const row: RetrievalCandidate = structuredClone(root.page.candidates[0]);
  row.id = `hit-${id}`; row.location.namespace = 'PROJECT'; row.location.entryRole = operation === 'definition' ? 'DEFINITION' : 'REFERENCE';
  row.location.hitId = `tsh:${id}`;
  row.attribution.queryKind = operation === 'definition' ? 'TYPESCRIPT_DEFINITION_V1' : 'TYPESCRIPT_REFERENCES_V1';
  const definitionLocation = { sourceId: row.location.sourceId!, path: row.location.relativePath!, namespace: 'PROJECT' as const,
    kind: 'SOURCE', sha256: row.contentDigest, start: row.location.start!, length: row.location.length!, range: row.location.range! };
  return { query: { id, projectId: 'a', status: 'PARTIAL', revision: 3,
    condition: { kind: row.attribution.queryKind, parentQueryId: parent.id, rootQueryId: root.query.id, candidateId: anchor.id,
      sourceKinds: ['PROJECT_FILES'], limit: 100, ...(operation === 'references' ? { includeDeclaration } : {}) },
    result: { ...root.query.result, parentQueryId: parent.id, publicationSnapshotId: `publication-${id}`, engineResultCount: 1,
      projectHitCount: 1, libraryLocationCount: 0, projectedCandidateCount: 1, groupCount: 1, libraryDefinitionCount: 0, libraryLocations: [],
      groups: [{ groupId: row.location.groupId!, symbolId: row.location.symbolId!, definition: { name: 'deactivateSubscription', kind: 'function',
        containerName: '', containerKind: '', location: definitionLocation }, references: operation === 'references'
          ? [{ location: definitionLocation, role: 'REFERENCE', isWriteAccess: false, isInString: false, engineIsDefinition: null }] : [] }] } },
    page: { queryId: id, candidates: [row], cursor: 1, hasMore: false } };
}

for (const width of [1440, 430]) test(`同视图引用定义链只读并保留原候选编号 ${width}px`, async ({ page }) => {
  await page.setViewportSize({ width, height: 1100 });
  const root = navigableSymbolRecord(), bodies: Record<string, unknown>[] = [];
  const reference = relationRecord(root, root.query, root.page.candidates[0], 'references', 'references-query');
  const definition = relationRecord(root, reference.query, reference.page.candidates[0], 'definition', 'definition-query');
  await page.route('**/api/projects/a/queries**', route => {
    const path = new URL(route.request().url()).pathname;
    if (route.request().method() === 'POST' && path.endsWith('/followups/async')) {
      const body = route.request().postDataJSON(); bodies.push(body);
      return route.fulfill({ json: body.operation === 'references' ? reference : definition });
    }
    return route.fulfill({ json: path.endsWith('/references-query') ? reference : path.endsWith('/definition-query') ? definition : root });
  });
  await openKnowledge(page); await page.getByRole('combobox', { name: '检索方式', exact: true }).selectOption('TYPESCRIPT_SYMBOL_V1');
  await page.getByRole('textbox', { name: '统一检索符号名称' }).fill('deactivateSubscription'); await button(page, '检索').click();
  await button(page, '查引用').click();
  const relations = page.getByRole('region', { name: '同视图定义与引用' });
  await expect(relations.locator('.project-query-results article')).toContainText('引用');
  await expect(relations.getByRole('checkbox', { name: '包含声明', exact: true })).toBeChecked();
  await expect(page.getByRole('checkbox', { name: '选择第 1 条作为任务资料', exact: true })).toHaveCount(0);
  await expect(draftButton(page)).toHaveCount(0); await expect(relations).toContainText('定义与引用结果本轮只读');
  expect(bodies[0]).toMatchObject({ operation: 'references', candidateId: root.page.candidates[0].id, includeDeclaration: true, limit: 100 });
  expect(Object.keys(bodies[0]).sort()).toEqual(['candidateId', 'includeDeclaration', 'limit', 'operation', 'requestId']);
  await relations.getByRole('button', { name: '查定义', exact: true }).click();
  await expect(relations).toContainText('publication-definition-query');
  expect(bodies[1]).toMatchObject({ operation: 'definition', candidateId: reference.page.candidates[0].id, limit: 100 });
  expect(bodies[1]).not.toHaveProperty('includeDeclaration');
  await expect.poll(() => page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true);
  await relations.getByRole('button', { name: '名称 deactivateSubscription', exact: true }).click();
  await expect(pick(page, 1)).toBeVisible();
});

test('引用声明开关创建独立意图且异步轮询沿用原编号', async ({ page }) => {
  const root = navigableSymbolRecord(), bodies: Record<string, unknown>[] = [];
  const records = new Map<string, ProjectQueryResponse>(); let reads = 0;
  await page.route('**/api/projects/a/queries**', route => {
    const path = new URL(route.request().url()).pathname;
    if (path.endsWith('/followups/async')) {
      const body = route.request().postDataJSON(); bodies.push(body);
      const id = body.includeDeclaration ? 'with-declaration' : 'without-declaration';
      const final = relationRecord(root, root.query, root.page.candidates[0], 'references', id, body.includeDeclaration);
      records.set(id, final); const queued = structuredClone(final); queued.query.status = 'QUEUED'; queued.query.revision = 0;
      queued.query.result = {}; queued.page.candidates = []; queued.page.cursor = 0;
      return route.fulfill({ json: queued });
    }
    const record = records.get(path.split('/').at(-1)!); if (record) reads++;
    return route.fulfill({ json: record || root });
  });
  await openKnowledge(page); await page.getByRole('combobox', { name: '检索方式', exact: true }).selectOption('TYPESCRIPT_SYMBOL_V1');
  await page.getByRole('textbox', { name: '统一检索符号名称' }).fill('deactivateSubscription'); await button(page, '检索').click(); await button(page, '查引用').click();
  const relations = page.getByRole('region', { name: '同视图定义与引用' });
  await expect(relations.locator('.project-query-results article')).toHaveCount(1);
  await relations.getByRole('checkbox', { name: '包含声明', exact: true }).uncheck();
  await expect(relations.locator('.project-query-results article')).toHaveCount(1);
  expect(bodies).toHaveLength(2); expect(bodies[0].requestId).not.toBe(bodies[1].requestId);
  expect(bodies.map(body => body.includeDeclaration)).toEqual([true, false]); expect(reads).toBeGreaterThanOrEqual(2);
});

test('续查拒绝其他视图并清空旧正文，原名称兼容记录没有续查动作', async ({ page }) => {
  const root = navigableSymbolRecord();
  const wrong = relationRecord(root, root.query, root.page.candidates[0], 'references', 'wrong-view'); wrong.query.result!.analysisViewId = 'sha256:WRONG';
  await page.route('**/api/projects/a/queries**', route => route.fulfill({ json: new URL(route.request().url()).pathname.endsWith('/followups/async') ? wrong : root }));
  await openKnowledge(page); await page.getByRole('combobox', { name: '检索方式', exact: true }).selectOption('TYPESCRIPT_SYMBOL_V1');
  await page.getByRole('textbox', { name: '统一检索符号名称' }).fill('deactivateSubscription'); await button(page, '检索').click(); await button(page, '查引用').click();
  await expect(page.getByRole('alert')).toContainText('续查视图或分组计数无法核对');
  await expect(page.locator('.project-query-results article')).toHaveCount(0);
  await button(page, '名称 deactivateSubscription').click();
  delete root.query.result!.navigation;
  await button(page, '刷新此查询').click();
  await expect(pick(page, 1)).toBeVisible(); await expect(button(page, '查引用')).toHaveCount(0);
});

test('离开关系查询后迟到响应不能覆盖新的名称输入', async ({ page }) => {
  const root = navigableSymbolRecord(); let release: (() => void) | undefined;
  const delayed = new Promise<void>(done => { release = done; }); let received = false;
  await page.route('**/api/projects/a/queries**', async route => {
    if (new URL(route.request().url()).pathname.endsWith('/followups/async')) {
      received = true; await delayed;
      await route.fulfill({ json: relationRecord(root, root.query, root.page.candidates[0], 'references', 'late-query') }).catch(() => {});
    } else await route.fulfill({ json: root });
  });
  await openKnowledge(page); await page.getByRole('combobox', { name: '检索方式', exact: true }).selectOption('TYPESCRIPT_SYMBOL_V1');
  const name = page.getByRole('textbox', { name: '统一检索符号名称' });
  await name.fill('deactivateSubscription'); await button(page, '检索').click(); await button(page, '查引用').click();
  await expect.poll(() => received).toBe(true); await name.fill('anotherName'); release!();
  await expect(page.getByRole('region', { name: '同视图定义与引用' })).toHaveCount(0);
  await expect(page.locator('.project-query-results article')).toHaveCount(0); await expect(name).toHaveValue('anotherName');
});

test('标准库与空项目分组保留且不能选材或续查', async ({ page }) => {
  const root = navigableSymbolRecord(), response = relationRecord(root, root.query, root.page.candidates[0], 'definition', 'library-only');
  const location = response.query.result!.groups![0].definition.location; location.namespace = 'LIB'; location.path = 'lib.es5.d.ts'; location.kind = 'LIB';
  Object.assign(response.query.result!, { libraryLocations: [{ groupId: response.query.result!.groups![0].groupId, symbolId: response.query.result!.groups![0].symbolId,
    role: 'DEFINITION', location, libraryManifestSha256: 'fixed-library-pin' }], libraryLocationCount: 1, libraryDefinitionCount: 1, projectHitCount: 0, projectedCandidateCount: 0 });
  response.page.candidates = []; response.page.cursor = 0;
  await page.route('**/api/projects/a/queries**', route => route.fulfill({ json: new URL(route.request().url()).pathname.endsWith('/followups/async') ? response : root }));
  await openKnowledge(page); await page.getByRole('combobox', { name: '检索方式', exact: true }).selectOption('TYPESCRIPT_SYMBOL_V1');
  await page.getByRole('textbox', { name: '统一检索符号名称' }).fill('deactivateSubscription'); await button(page, '检索').click(); await button(page, '查定义').click();
  const relations = page.getByRole('region', { name: '同视图定义与引用' }); await expect(relations).toContainText('没有可分页的项目命中');
  await relations.getByText('完整分组与标准库定位（只读）', { exact: true }).click();
  await expect(relations.getByRole('region', { name: '标准库只读定位' })).toContainText('lib.es5.d.ts');
  await expect(relations.getByRole('checkbox')).toHaveCount(0); await expect(relations.getByRole('button', { name: '查定义', exact: true })).toHaveCount(0);
});

function symbolRecord(condition: Condition, projectId = 'a'): ProjectQueryResponse {
  const row = candidate('PROJECT_FILES', 1, 'export function deactivateSubscription() {}', projectId);
  row.location = { relativePath: 'src/订阅.ts', line: 4, symbolId: 'symbol-original', groupId: 'group-original', sourceId: 'source-original',
    range: { start: { line: 3, character: 16 }, end: { line: 3, character: 38 } }, start: 84, length: 22,
    startCharacter: 84, endCharacter: 106, startByte: 96, endByte: 118 };
  Object.assign(row.attribution, { queryKind: 'TYPESCRIPT_SYMBOL_V1', analysisViewId: `sha256:${'b'.repeat(64)}`,
    symbolName: 'deactivateSubscription', symbolKind: 'function', semanticLevel: 'CONFIRMED_BINDING' });
  const response = record(condition, [row], projectId); response.query.status = 'PARTIAL';
  response.query.capabilities = { items: [{ name: 'SYMBOL', state: 'AVAILABLE', reason: '当前固定 TypeScript 引擎' },
    { name: 'SEMANTIC', state: 'NOT_CONFIGURED', reason: '语义服务未配置' }] };
  response.query.coverage!.query!.sourceSetComplete = false;
  response.query.coverage!.query!.totalCountKnown = false;
  response.query.coverage!.query!.resultLimitReached = false;
  response.query.coverage!.sources = { PROJECT_FILES: { query: { ...response.query.coverage!.query! } } };
  response.query.result = { kind: 'SYMBOL', analysisViewId: `sha256:${'b'.repeat(64)}`, engine: { name: 'typescript', version: '5.7.2', sha256: 'e'.repeat(64) },
    semanticLevel: 'CONFIRMED_BINDING', emptyMeaning: 'UNKNOWN_COVERAGE', queryStatus: 'PARTIAL',
    captureCoverage: { sourceSetComplete: false, gaps: [{ reason: 'DEPENDENCY_CLOSURE_UNPROVEN' }] },
    analyzerCoverage: { sourceCount: 1, completeSourceCount: 1 }, coverage: { dependencyClosureComplete: false },
    supervisor: { outcome: 'RESPONSE_RECEIVED', cleanup: 'STOP_CONFIRMED_OBSERVED', receipt: { coverage: 'OBSERVED_ONLY' } } };
  return response;
}

for (const width of [1440, 430]) test(`公开 TypeScript 符号按准确条件查询、保留原版本并仅引用选材 ${width}px`, async ({ page }, testInfo) => {
  await page.setViewportSize({ width, height: 1100 }); let posted: Body | undefined, created: Record<string, unknown> | undefined;
  await page.route('**/api/projects/a/queries', route => {
    posted = route.request().postDataJSON(); return route.fulfill({ json: symbolRecord(posted!.condition) });
  });
  await page.route('**/api/mcp/task-tools?projectId=a', route => route.fulfill({ json: { tools: [] } }));
  await page.route('**/api/tasks', route => {
    created = route.request().postDataJSON(); return route.fulfill({ status: 409, json: { message: '停止在引用核验，未创建任务' } });
  });
  await openKnowledge(page, [], [apiRoute]);
  await page.getByRole('combobox', { name: '检索方式', exact: true }).selectOption('TYPESCRIPT_SYMBOL_V1');
  for (const name of ['项目文件', '项目记忆', '会话记录']) await expect(page.getByRole('checkbox', { name, exact: true })).toBeDisabled();
  await expect(page.getByRole('checkbox', { name: '项目文件', exact: true })).toBeChecked();
  await expect(page.getByRole('checkbox', { name: '项目记忆', exact: true })).not.toBeChecked();
  await page.getByRole('textbox', { name: '统一检索符号名称' }).fill('deactivateSubscription'); await button(page, '检索').click();
  expect(posted!.condition).toEqual({ kind: 'TYPESCRIPT_SYMBOL_V1', query: 'deactivateSubscription', sourceKinds: ['PROJECT_FILES'], limit: 100 });
  const row = page.locator('.project-query-results article'); await expect(row).toContainText('deactivateSubscription');
  await expect(row).toContainText('src/订阅.ts'); await expect(row).toContainText('第 4 行'); await expect(row).toContainText('第 17 列');
  await row.getByText('来源记录', { exact: true }).click(); await expect(row).toContainText('symbol-original'); await expect(row).toContainText('84–106');
  const diagnostics = page.getByRole('region', { name: '符号分析诊断' }); await expect(diagnostics).toContainText('PARTIAL');
  await expect(page.getByRole('status').filter({ hasText: '总命中数未知' })).toBeVisible();
  await diagnostics.getByText('固定引擎、分析版本与覆盖', { exact: true }).click();
  for (const value of ['5.7.2', 'DEPENDENCY_CLOSURE_UNPROVEN', 'OBSERVED_ONLY', 'STOP_CONFIRMED_OBSERVED']) await expect(diagnostics).toContainText(value);
  await expect.poll(() => page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true);
  await page.screenshot({ path: testInfo.outputPath(`public-symbol-${width}.png`) });
  await pick(page, 1).check(); await draftButton(page).click(); await fillTask(page); await button(page, '生成任务计划').click();
  await expect.poll(() => created).toBeTruthy();
  expect(created!.retrievalSelection).toEqual([{ queryId: 'query-a', candidateId: 'PROJECT_FILES-1' }]);
  expect(JSON.stringify(created)).not.toMatch(/symbol-original|group-original|function deactivateSubscription|analysisViewId/);
});

test('符号达到返回上限仅保留总数未知，不推断还有未列出的命中', async ({ page }) => {
  await page.route('**/api/projects/a/queries', route => {
    const response = symbolRecord((route.request().postDataJSON() as Body).condition), original = response.page.candidates[0];
    response.page.candidates = Array.from({ length: 100 }, (_, index) => ({ ...original, ordinal: index + 1, id: `symbol-${index + 1}` }));
    response.page.cursor = 100;
    Object.assign(response.query.coverage!.query!, { candidateCount: 100, returnedCount: 100, resultLimitReached: true, totalCountKnown: false, resultLimitTruncated: false });
    response.query.coverage!.sources!.PROJECT_FILES!.query = { ...response.query.coverage!.query! };
    return route.fulfill({ json: response });
  });
  await openKnowledge(page); await page.getByRole('combobox', { name: '检索方式', exact: true }).selectOption('TYPESCRIPT_SYMBOL_V1');
  await page.getByRole('textbox', { name: '统一检索符号名称' }).fill('shared'); await button(page, '检索').click();
  await expect(page.getByRole('status').filter({ hasText: '总命中数未知' })).toContainText('已返回 100 条');
  await expect(page.getByText('返回上限已达到', { exact: false })).toBeVisible();
  await expect(page.getByText('还有匹配未列出', { exact: false })).toHaveCount(0);
  await page.getByText('覆盖明细与查询编号', { exact: true }).click();
  const sourceCoverage = page.locator('.project-query-diagnostics li').filter({ hasText: '项目文件' });
  await expect(sourceCoverage).toContainText('总命中数未知'); await expect(sourceCoverage).toContainText('返回 100');
  await expect(sourceCoverage).not.toContainText('匹配 100');
});

test('符号切换取消旧关键词读取、恢复关键词来源选择，拒绝不同kind的响应', async ({ page }) => {
  let release!: () => void, returned = false; const gate = new Promise<void>(resolve => { release = resolve; });
  await page.route('**/api/projects/a/queries', async route => {
    const body = route.request().postDataJSON() as Body;
    if (body.condition.kind === 'KEYWORD_V1') {
      await gate; await route.fulfill({ json: record(body.condition, [candidate('PROJECT_MEMORY', 1, '迟到旧正文')]) }).catch(() => {}); returned = true; return;
    }
    const response = symbolRecord(body.condition); response.query.condition.kind = 'KEYWORD_V1';
    return route.fulfill({ json: response });
  });
  await openKnowledge(page); await page.getByRole('checkbox', { name: '项目记忆', exact: true }).check();
  await input(page).fill('退订'); await button(page, '检索').click();
  await page.getByRole('combobox', { name: '检索方式', exact: true }).selectOption('TYPESCRIPT_SYMBOL_V1');
  await page.getByRole('textbox', { name: '统一检索符号名称' }).fill('deactivateSubscription'); release(); await expect.poll(() => returned).toBe(true);
  await expect(page.getByText('迟到旧正文', { exact: true })).toHaveCount(0); await button(page, '检索').click();
  await expect(page.getByRole('alert')).toContainText('响应与当前项目或查询不一致'); await expect(page.locator('.project-query-results article')).toHaveCount(0);
  await page.getByRole('combobox', { name: '检索方式', exact: true }).selectOption('KEYWORD_V1');
  await expect(page.getByRole('checkbox', { name: '项目记忆', exact: true })).toBeEnabled();
  await expect(page.getByRole('checkbox', { name: '项目记忆', exact: true })).toBeChecked();
});

test('符号运行时缺配置与失败保持未分析，不把空候选展示为成功无匹配', async ({ page }) => {
  await page.route('**/api/projects/a/queries', route => {
    const condition = (route.request().postDataJSON() as Body).condition, response = record(condition, []);
    response.query.status = 'FAILED'; response.query.result = { kind: 'SYMBOL', errorCode: 'TYPESCRIPT_RUNTIME_NOT_CONFIGURED', emptyMeaning: 'NOT_EVALUATED' };
    response.query.capabilities = { items: [{ name: 'SYMBOL', state: 'NOT_CONFIGURED', reason: '未配置可信 TypeScript 运行时' }] };
    return route.fulfill({ json: response });
  });
  await openKnowledge(page); await page.getByRole('combobox', { name: '检索方式', exact: true }).selectOption('TYPESCRIPT_SYMBOL_V1');
  await page.getByRole('textbox', { name: '统一检索符号名称' }).fill('deactivateSubscription'); await button(page, '检索').click();
  await expect(page.getByText('符号查询未提供可用结果', { exact: true })).toBeVisible();
  await expect(page.getByText('在所选来源中未找到匹配', { exact: true })).toHaveCount(0);
  await expect(page.getByText('本页没有候选', { exact: true })).toHaveCount(0);
  await expect(page.getByText('TYPESCRIPT_RUNTIME_NOT_CONFIGURED', { exact: false })).toBeVisible();
  await expect(page.getByRole('region', { name: '符号分析诊断' })).toContainText('NOT_EVALUATED');
  await page.getByText('覆盖明细与查询编号', { exact: true }).click(); await expect(page.getByRole('region', { name: '本次入口能力' })).toContainText('NOT_CONFIGURED');
  await expect(draftButton(page)).toHaveCount(0);
});

test('符号空结果依原emptyMeaning判断，完整通用计数不覆盖原分析的未知覆盖', async ({ page }) => {
  let complete = false;
  await page.route('**/api/projects/a/queries', route => {
    const condition = (route.request().postDataJSON() as Body).condition, response = record(condition, []);
    response.query.result = { kind: 'SYMBOL', queryStatus: complete ? 'OK' : 'PARTIAL',
      emptyMeaning: complete ? 'NO_MATCH_IN_COMPLETE_DECLARED_SCOPE' : 'UNKNOWN_COVERAGE' };
    return route.fulfill({ json: response });
  });
  await openKnowledge(page); await page.getByRole('combobox', { name: '检索方式', exact: true }).selectOption('TYPESCRIPT_SYMBOL_V1');
  await page.getByRole('textbox', { name: '统一检索符号名称' }).fill('unmatchedSymbol'); await button(page, '检索').click();
  await expect(page.getByText('本页没有候选', { exact: true })).toBeVisible();
  await expect(page.getByText('在所选来源中未找到匹配', { exact: true })).toHaveCount(0);
  complete = true; await button(page, '重新检索').click();
  await expect(page.getByText('在所选来源中未找到匹配', { exact: true })).toBeVisible();
});

test('真实能力、核心耗时与各来源manifest分别展示，不用命中结果推断符号能力', async ({ page }) => {
  await page.route('**/api/projects/a/queries', route => {
    const response = record((route.request().postDataJSON() as Body).condition, [candidate('PROJECT_FILES', 1, '架构备注 退订')]);
    response.query.capabilities = { items: [
      { name: 'KEYWORD', state: 'AVAILABLE', reason: '固定快照的字面匹配' },
      { name: 'SYMBOL', state: 'ACTOR_UNSUPPORTED', reason: '当前项目入口没有 SOURCE actor' },
      { name: 'SEMANTIC', state: 'NOT_CONFIGURED', reason: '未配置语义服务' },
    ] };
    response.query.timing = { startedAt: '2026-12-03T02:00:00Z', completedAt: '2026-12-03T02:00:00.042Z', elapsedMillis: 42 };
    response.query.coverage!.sources = { PROJECT_FILES: { snapshotId: 'real-snapshot', manifestDigest: 'f'.repeat(64), consistency: 'OBSERVED_STABLE_CAPTURE' } };
    return route.fulfill({ json: response });
  });
  await openKnowledge(page); await input(page).fill('退订'); await button(page, '检索').click();
  await expect(page.getByText(/本次查询 42 毫秒/)).toBeVisible(); await page.getByText('覆盖明细与查询编号', { exact: true }).click();
  const capabilities = page.getByRole('region', { name: '本次入口能力' });
  await expect(capabilities).toContainText('ACTOR_UNSUPPORTED'); await expect(capabilities).toContainText('NOT_CONFIGURED');
  await expect(capabilities).toContainText('当前项目入口没有 SOURCE actor');
  await expect(page.getByText('f'.repeat(64), { exact: true })).toBeVisible();
  await page.setViewportSize({ width: 430, height: 920 }); await expect.poll(() => page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true);
});

test('人工意见超时重试沿原编号，纠正与撤回追加历史且不改选材或查询', async ({ page }) => {
  let queryCalls = 0, rejectFirst = true; const records: RetrievalFeedbackRecord[] = [], bodies: Record<string, unknown>[] = [];
  await page.route('**/api/projects/a/queries', route => { queryCalls++; return route.fulfill({ json: record((route.request().postDataJSON() as Body).condition, [candidate('PROJECT_FILES', 1, '原始候选正文')]) }); });
  await page.route('**/api/projects/a/retrieval-feedback**', route => {
    if (route.request().method() === 'GET') return route.fulfill({ json: { feedback: records, cursor: 0, hasMore: false } });
    const body = route.request().postDataJSON(); bodies.push(body);
    expect(Object.keys(body).sort()).toEqual(['comment', 'kind', 'requestId', 'target', ...(body.supersedesId ? ['supersedesId'] : [])].sort());
    expect(body.target).toEqual({ queryId: 'query-a', candidateId: 'PROJECT_FILES-1' });
    let saved = records.find(item => item.requestId === body.requestId);
    if (!saved) {
      if (body.supersedesId) records.find(item => item.id === body.supersedesId)!.historyState = body.kind === 'WITHDRAWAL' ? 'WITHDRAWN' : 'SUPERSEDED';
      saved = { ...body, id: `feedback-${records.length + 1}`, projectId: 'a', authorSource: 'LOCAL_OWNER_ANNOTATION', createdAt: '2026-12-03T02:00:00Z', historyState: 'CURRENT' };
      records.unshift(saved!);
    }
    if (rejectFirst) { rejectFirst = false; return route.fulfill({ status: 503, json: { message: '响应暂未确认' } }); }
    return route.fulfill({ json: saved });
  });
  await openKnowledge(page); await input(page).fill('原始'); await button(page, '检索').click(); await pick(page, 1).check();
  await button(page, '标记无关资料').click(); const dialog = page.getByRole('dialog', { name: '检索人工意见' });
  await dialog.getByLabel('判断依据（可选）').fill('与本次需求没有关联'); await dialog.getByRole('button', { name: '记录意见', exact: true }).click();
  await expect(dialog.getByRole('alert')).toContainText('响应暂未确认'); await expect(dialog).toContainText('重试会沿用原提交编号');
  await dialog.getByRole('button', { name: '记录意见', exact: true }).click(); await expect(dialog.getByRole('status').filter({ hasText: '人工意见已记录' })).toBeVisible();
  expect(bodies).toHaveLength(2); expect(bodies[0]).toEqual(bodies[1]); expect(records).toHaveLength(1);
  await dialog.getByRole('button', { name: '更正此意见' }).click(); await dialog.getByLabel('判断依据（可选）').fill('已核对，此文件与另一条流程有关');
  await dialog.getByRole('button', { name: '记录意见', exact: true }).click(); await expect(dialog).toContainText('已被后续意见更正'); expect(records).toHaveLength(2);
  await dialog.getByRole('button', { name: '撤回此意见' }).click(); await dialog.getByRole('button', { name: '记录意见', exact: true }).click();
  await expect(dialog).toContainText('撤回意见已记录'); expect(records).toHaveLength(3); expect(bodies.at(-1)).toMatchObject({ kind: 'WITHDRAWAL', supersedesId: 'feedback-2' });
  await dialog.getByRole('button', { name: '关闭对话框' }).click(); await expect(pick(page, 1)).toBeChecked();
  await expect(page.locator('.project-query-results pre')).toHaveText('原始候选正文'); expect(queryCalls).toBe(1);
});

test('意见提交时切项目或收到410不会恢复旧候选正文或把意见写到新页面', async ({ page }) => {
  let release!: () => void, returned = false, submissions = 0;
  const gate = new Promise<void>(resolve => { release = resolve; });
  await page.route('**/api/projects/*/queries', route => {
    const projectId = new URL(route.request().url()).pathname.split('/').at(-2)!;
    return route.fulfill({ json: record((route.request().postDataJSON() as Body).condition, [candidate('PROJECT_FILES', 1, `${projectId} 当前候选`, projectId)], projectId) });
  });
  await page.route('**/api/projects/*/retrieval-feedback**', async route => {
    const projectId = new URL(route.request().url()).pathname.split('/').at(-2)!;
    if (projectId === 'b') return route.fulfill({ status: 410, json: { message: '此来源已撤回' } });
    if (route.request().method() === 'GET') return route.fulfill({ json: { feedback: [], cursor: 0, hasMore: false } });
    submissions++; const body = route.request().postDataJSON(); await gate;
    await route.fulfill({ json: { ...body, id: 'late', projectId, authorSource: 'LOCAL_OWNER_ANNOTATION', createdAt: '2026-12-03T02:00:00Z' } }).catch(() => {}); returned = true;
  });
  await openKnowledge(page); await input(page).fill('当前'); await button(page, '检索').click(); await button(page, '报告缺失参考').click();
  await page.getByRole('dialog').getByLabel('缺少什么参考？').fill('还需要退订流程说明'); await button(page, '记录意见').click(); await expect.poll(() => submissions).toBe(1);
  await page.getByLabel('选择项目').selectOption('b', { force: true }); await expect(page.getByRole('dialog')).toHaveCount(0);
  await input(page).fill('当前'); await button(page, '检索').click(); release(); await expect.poll(() => returned).toBe(true);
  await expect(page.locator('.project-query-results pre')).toHaveText('b 当前候选'); await expect(page.getByText('人工意见已记录，原检索与任务资料保持。')).toHaveCount(0);
  await button(page, '标记无关资料').click(); await expect(page.getByRole('alert')).toContainText('此来源已撤回');
  await expect(page.locator('.project-query-results pre')).toHaveCount(0); await expect(page.getByRole('dialog')).toHaveCount(0);
});

test('跨页选择有上限，过期记录从清单移除，草稿仅提交引用并区分任务选择与模型回执', async ({ page }, testInfo) => {
  let condition: Condition, created = 0; const tasks: Task[] = [];
  await page.route('**/api/projects/a/queries**', route => {
    const url = new URL(route.request().url());
    if (route.request().method() === 'POST') condition = (route.request().postDataJSON() as Body).condition;
    const second = !!url.searchParams.get('afterOrdinal');
    const rows = second ? [candidate('SESSION_MESSAGES', 10, '正文不应在创建请求中')] : Array.from({ length: 9 }, (_, i) => candidate('PROJECT_FILES', i + 1, `文件正文 ${i}`));
    if (!second) {
      rows[0] = candidate('PROJECT_MEMORY', 1, '只在当前版本显示'); rows[8].freshness = 'UNRECOGNIZED';
      if (route.request().method() === 'GET') rows[0].freshness = 'STALE';
    }
    const data = record(condition, rows); data.page.hasMore = !second; return route.fulfill({ json: data });
  });
  await page.route('**/api/mcp/task-tools?*', route => route.fulfill({ json: { tools: [] } }));
  const confirmed = {
    queryId: 'query-a', candidateId: 'SESSION_MESSAGES-10', projectId: 'a', sourceKind: 'SESSION_MESSAGES' as const,
    location: { sessionId: 'session-from-core', messageId: 'message-from-core', sequence: 42 }, snapshotId: 'snap-from-core',
    sourceView: '1'.repeat(64), contentVersion: '2'.repeat(64), contentDigest: '3'.repeat(64), excerptDigest: '4'.repeat(64), selectionReason: 'USER_SELECTED',
  };
  await page.route('**/api/tasks', route => {
    const body = route.request().postDataJSON(); created++;
    expect(body.retrievalSelection).toEqual([{ queryId: 'query-a', candidateId: 'SESSION_MESSAGES-10' }]);
    expect(body).toMatchObject({ projectId: 'a', mode: 'PIPELINE', routeId: 'api', locks: { routeId: 'api', engine: 'API' }, collaboration: { enabled: false, definitionIds: [] } });
    expect(body).not.toHaveProperty('workflow'); expect(JSON.stringify(body)).not.toMatch(/正文|src\/模块|excerptDigest|session-from-core|msg1|snap-from-core/);
    const task = { id: 'created', projectId: 'a', state: 'DRAFT', title: body.title, goal: body.goal, mode: body.mode, routeId: body.routeId, retrievalSelection: [confirmed] };
    tasks.push(task); return route.fulfill({ json: task });
  });
  await page.route('**/api/tasks/created', route => route.fulfill({ json: tasks[0] }));
  await page.route('**/api/tasks/created/events?*', route => route.fulfill({ json: { events: [], cursor: 0 } }));
  await page.route('**/api/tasks/created/mcp-operations', route => route.fulfill({ json: [] }));
  let requestsActive = false;
  await page.route('**/api/tasks/created/model-requests?*', route => route.fulfill({ json: { requests: requestsActive ? [{ id: 'req', sequence: 1, stage: 'DESIGN', state: 'UNKNOWN', engine: 'API', agentRunId: 'run', remoteOutcome: 'UNKNOWN', retrievalContext: {
    schemaVersion: 1, messageIndex: 1, messageDigest: '5'.repeat(64), items: [confirmed],
  } }] : [], cursor: 0, hasMore: false } }));
  await openKnowledge(page, [], [cliRoute, apiRoute], tasks);
  await page.getByRole('checkbox', { name: '项目记忆', exact: true }).check(); await page.getByRole('checkbox', { name: '会话记录', exact: true }).check();
  await input(page).fill('核对'); await button(page, '检索').click(); await expect(pick(page, 9)).toBeDisabled();
  for (let i = 1; i <= 8; i++) await pick(page, i).check();
  const nav = page.getByRole('navigation', { name: '候选分页（列表顶部）' });
  await nav.getByRole('button', { name: '下一页' }).click(); await expect(pick(page, 10)).toBeDisabled();
  await page.getByRole('region', { name: '任务资料选择' }).getByRole('button', { name: /移除.*模块-2/ }).click(); await pick(page, 10).check();
  await nav.getByRole('button', { name: '上一页' }).click(); await expect(pick(page, 1)).toBeDisabled(); await expect(pick(page, 1)).not.toBeChecked(); await expect(page.getByText('已选 7 / 8 项')).toBeVisible();
  for (let i = 3; i <= 8; i++) await pick(page, i).uncheck();
  await draftButton(page).click(); let dialog = page.getByRole('dialog');
  await expect(dialog.getByLabel('所属项目')).toBeDisabled(); await expect(dialog.getByLabel('首选运行路由')).toHaveValue('api');
  await expect(dialog.getByRole('option', { name: /CLI 运行器/ })).toHaveCount(0);
  for (const mode of ['自动选择','圆桌讨论']) await expect(dialog.getByRole('button', { name: new RegExp(mode) })).toHaveCount(0);
  await expect(dialog.getByLabel('使用版本化流程')).toHaveCount(0); await expect(dialog.getByLabel('允许在执行中创建副 Agent')).toHaveCount(0);
  await expect(dialog.getByText(/仅供根 Agent 的调查阶段/)).toBeVisible(); await dialog.getByRole('button', { name: '取消' }).click(); expect(created).toBe(0);
  await expect(page.getByText('已选 1 / 8 项')).toBeVisible(); await draftButton(page).click(); dialog = page.getByRole('dialog');
  await dialog.getByRole('button', { name: /研发流水线/ }).click(); await expect(dialog.getByText(/仅供根 Agent 的方案阶段/)).toBeVisible();
  await fillTask(page); await dialog.getByRole('button', { name: '生成任务计划' }).click(); await expect(dialog).toHaveCount(0); expect(created).toBe(1);
  await button(page, '执行上下文').click(); const selection = page.getByRole('region', { name: '用户选定的检索资料' });
  await expect(selection).toContainText('session-from-core · 消息 #42 · message-from-core'); await selection.getByText('版本与摘要').click(); await expect(selection).toContainText(confirmed.excerptDigest);
  await selection.getByRole('button', { name: '查看模型请求' }).click(); await expect(page.getByText(/尚无匹配的模型请求/)).toBeVisible();
  requestsActive = true; await button(page, '执行上下文').click(); await button(page, '模型请求').click();
  await page.getByText('请求输入中的检索资料（1 项）').click(); await expect(page.getByText(/第 2 条消息 · 消息摘要/)).toContainText('5'.repeat(64));
  await expect(page.getByText(/远端执行和费用仍未知/)).toBeVisible();
  await page.setViewportSize({ width: 430, height: 920 }); await expect.poll(() => page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true);
  await page.screenshot({ path: testInfo.outputPath('retrieval-receipt-430.png') });
});

test('同目标任务并发创建时保留检索选择和原完成约定，修改目标后可以继续提交', async ({ page }) => {
  const tasks: Task[] = [];
  const requests: Record<string, unknown>[] = [];
  await page.route('**/api/projects/a/queries', route => route.fulfill({
    json: record((route.request().postDataJSON() as Body).condition, [candidate('PROJECT_FILES', 1, '候选摘录')]),
  }));
  await page.route('**/api/mcp/task-tools?*', route => route.fulfill({ json: { tools: [] } }));
  await page.route('**/api/tasks', route => {
    const body = route.request().postDataJSON();
    requests.push(body);
    if (requests.length === 1) {
      tasks.push({ ...body, id: 'original', state: 'DRAFT', title: '另一窗口的原任务' });
      return route.fulfill({ status: 409, json: { code: 'DUPLICATE_TASK_GOAL', existingTaskId: 'original', error: '原任务已存在' } });
    }
    return route.fulfill({ status: 409, json: { error: '所选来源已变化' } });
  });
  await openKnowledge(page, [], [apiRoute], tasks);
  await input(page).fill('核对');
  await button(page, '检索').click();
  await pick(page, 1).check();
  await draftButton(page).click();
  await fillTask(page);
  const dialog = page.getByRole('dialog');
  const submit = button(page, '生成任务计划');
  await submit.click();
  await expect(dialog.getByRole('region', { name: '相同目标任务' })).toContainText('另一窗口的原任务');
  await expect(submit).toBeDisabled();
  await expect(dialog.getByLabel('验收条件', { exact: true })).toHaveValue('固定原结果');
  await dialog.getByLabel('你希望完成什么？').fill('核对另外一处代码');
  await expect(dialog.getByText('原任务已存在')).toHaveCount(0);
  await submit.click();
  await expect(dialog).toHaveCount(0);
  await expect(page.getByRole('alert')).toContainText('所选来源已变化');
  expect(requests).toHaveLength(2);
  expect(requests[0].retrievalSelection).toEqual([{ queryId: 'query-a', candidateId: 'PROJECT_FILES-1' }]);
  expect(requests[1]).toEqual({ ...requests[0], goal: '核对另外一处代码' });
});

test('授权变更使已打开的选择草稿失效，不创建无资料的任务', async ({ page }) => {
  let creates = 0;
  await page.route('**/api/projects/a/queries', route => route.fulfill({ json: record((route.request().postDataJSON() as Body).condition, [candidate('PROJECT_FILES', 1, '旧授权摘录')]) }));
  await page.route('**/api/mcp/task-tools?*', route => route.fulfill({ json: { tools: [] } }));
  await page.route('**/api/tasks', route => { creates++; return route.fulfill({ status: 409, json: { message: '所选来源已发生变化' } }); });
  await openKnowledge(page, [], [apiRoute]); await input(page).fill('核对'); await button(page, '检索').click(); await pick(page, 1).check();
  await draftButton(page).click(); await fillTask(page); await button(page, '生成任务计划').click();
  await expect(page.getByRole('dialog')).toHaveCount(0); await expect(page.getByRole('alert')).toContainText('所选来源已发生变化');
  await expect(page.getByText('旧授权摘录')).toHaveCount(0); await expect(draftButton(page)).toHaveCount(0); expect(creates).toBe(1);
  await button(page, '检索').click(); await expect(pick(page, 1)).not.toBeChecked(); await pick(page, 1).check(); await draftButton(page).click();
  await page.getByLabel('选择项目').selectOption('b', { force: true }); await expect(page.getByRole('dialog')).toHaveCount(0); expect(creates).toBe(1);
});

test('没有可用 API 路由时，带资料的草稿保留选择并阻止提交', async ({ page }) => {
  await page.route('**/api/projects/a/queries', route => route.fulfill({ json: record((route.request().postDataJSON() as Body).condition, [candidate('PROJECT_FILES', 1, '摘录')]) }));
  await page.route('**/api/mcp/task-tools?*', route => route.fulfill({ json: { tools: [] } }));
  await openKnowledge(page, [], [cliRoute, { ...apiRoute, enabled: false }]); await input(page).fill('核对'); await button(page, '检索').click(); await pick(page, 1).check();
  await draftButton(page).click(); await expect(page.getByText(/当前没有已启用的 API 路由/)).toBeVisible(); await expect(button(page, '生成任务计划')).toBeDisabled();
  await button(page, '取消').click(); await button(page, '清空选择').click(); await expect(draftButton(page)).toBeDisabled();
});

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
