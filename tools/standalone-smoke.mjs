import { execFileSync, spawn } from 'node:child_process';
import { createHash, randomBytes, randomUUID } from 'node:crypto';
import { createServer } from 'node:http';
import { appendFileSync, existsSync, mkdtempSync, mkdirSync, readFileSync, writeFileSync } from 'node:fs';
import { dirname, join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import assert from 'node:assert/strict';
import { createRequire } from 'node:module';
import { javaHome } from './java-runtime.mjs';
import { configureTeamMcp, createTeamProtocol, inspectModel, readerTitle, teamGoal, userNote, verifyTeamResult, writerTitle } from './team-smoke-fixture.mjs';

const root = resolve(dirname(fileURLToPath(import.meta.url)), '..');
const { chromium, _electron } = createRequire(join(root, 'web/package.json'))('@playwright/test');
mkdirSync(join(root, '.runtime'), { recursive: true });
const dir = mkdtempSync(join(root, '.runtime', 'standalone-'));
const version = JSON.parse(readFileSync(join(root, 'package.json'), 'utf8')).version;
const token = randomBytes(32).toString('hex');
const windows = process.platform === 'win32';
const home = javaHome(root);
const java = home ? join(home, 'bin', windows ? 'java.exe' : 'java') : 'java';
const jar = join(root, `core/target/agent-workbench-core-${version}.jar`);
const webDist = resolve(root, process.env.WORKBENCH_STANDALONE_WEB_DIST || 'web/dist');
if (!existsSync(jar) || !existsSync(join(webDist, 'workbench-config.json'))) throw new Error('请先构建核心和 Web。');
const sha256 = bytes => createHash('sha256').update(bytes).digest('hex');
const jarSha256 = sha256(readFileSync(jar)), driverSource = readFileSync(new URL(import.meta.url));
const themeInitSource = readFileSync(join(webDist, 'theme-init.js'));
const expectedThemeInit = { bytes: themeInitSource.length, sha256: sha256(themeInitSource) };
writeFileSync(join(dir, 'driver-source.mjs'), driverSource, { flag: 'wx' });
const teamFixtureSource = readFileSync(new URL('./team-smoke-fixture.mjs', import.meta.url));
writeFileSync(join(dir, 'team-fixture-source.mjs'), teamFixtureSource, { flag: 'wx' });
const coreLog = join(dir, 'core.log'); writeFileSync(coreLog, '', { flag: 'wx' });
const lifecycle = { startedAt: new Date().toISOString(), forced: false };
let logs = '';
const core = spawn(java, ['-Dfile.encoding=UTF-8', '-Djdk.virtualThreadScheduler.parallelism=2', '-Djdk.virtualThreadScheduler.maxPoolSize=2', '-jar', jar], {
  cwd: dir, windowsHide: true,
  env: { ...process.env, WORKBENCH_CORE_URL: '', WORKBENCH_CORE_TOKEN: '', WORKBENCH_TOKEN: token, WORKBENCH_PORT: '0', WORKBENCH_DATA_DIR: join(dir, 'data'), WORKBENCH_SHARED_CAPACITY_DIR: join(dir, 'data', 'shared-model-capacity'), LOGGING_LEVEL_ROOT: 'INFO' },
  stdio: ['ignore', 'pipe', 'pipe'],
});
let processError;
lifecycle.pid = core.pid;
core.once('error', error => { processError = error; lifecycle.error = error.message; });
core.once('exit', (code, signal) => { lifecycle.exit = { code, signal, at: new Date().toISOString() }; });
core.once('close', (code, signal) => { lifecycle.close = { code, signal, at: new Date().toISOString() }; });
core.stdout.on('data', chunk => { logs = (logs + chunk).slice(-20000); appendFileSync(coreLog, chunk); });
core.stderr.on('data', chunk => { logs = (logs + chunk).slice(-20000); appendFileSync(coreLog, chunk); });
let baseUrl, browser, desktop;
let report, failure, themeInitDelivery;
const pendingModelResponses = [];
let releasePendingWriter, confirmParentWait, parentWaitObserved = false;
const pendingWriterGate = new Promise(done => { releasePendingWriter = done; });
const parentWaitGate = new Promise(done => { confirmParentWait = done; });
const teamProtocol = createTeamProtocol({ model: 'fixture', beforeMcpCall: async () => {
  let timer;
  try {
    await Promise.race([parentWaitGate, new Promise((_, reject) => { timer = setTimeout(() => reject(new Error('Parent did not select wait_agent before the child MCP deadline')), 14000); })]);
  } finally { clearTimeout(timer); }
} });
const modelErrors = [];
const routeTrialCalls = [];
const model = createServer(async (request, response) => {
  try {
    if (request.url === '/team-mcp') { await teamProtocol.handleMcp(request, response); return; }
    let raw = ''; for await (const chunk of request) raw += chunk;
    const body = JSON.parse(raw), { prompt, results, names } = inspectModel(body);
    assert.equal(request.url, '/v1/chat/completions');
    if (prompt.includes('STANDALONE_ROUTE_SAMPLE')) {
      const stage = prompt.match(/阶段 kind=([A-Z_]+)/)?.[1] || 'UNKNOWN';
      const number = routeTrialCalls.length + 1;
      routeTrialCalls.push({ number, stage, tools: names, completedTools: results.length });
      let message = { role: 'assistant', content: stage === 'REVIEW' ? JSON.stringify({ approved: true, issues: [], summary: 'Original route sample review' }) : 'The fixed route sample retained its original file and completion agreement.' };
      if (stage === 'AGENT_DEFINITION_TRIAL') {
        assert.ok(!names.some(name => name.startsWith('mcp_') || ['write_file', 'run_command', 'delegate_agent', 'send_team_message'].includes(name)));
        for (const result of results) assert.equal(JSON.parse(result.content).error, undefined, result.content);
        const tool = (name, args) => ({ role: 'assistant', content: null, tool_calls: [{ id: `standalone-route-${number}`, type: 'function', function: { name, arguments: JSON.stringify(args) } }] });
        if (results.length === 0) message = tool('read_file', { path: 'src/greeting.txt' });
        else if (results.length === 1) message = tool('search_files', { query: 'hello' });
        else message = { role: 'assistant', content: 'The reviewer candidate exercised the actual read and search tools on its independent copy.' };
      }
      response.writeHead(200, { 'Content-Type': 'application/json' });
      response.end(JSON.stringify({ id: `standalone-route-${number}`, model: 'fixture', choices: [{ message, finish_reason: message.tool_calls ? 'tool_calls' : 'stop' }], usage: { prompt_tokens: 10, completion_tokens: 5 } }));
      return;
    }
    assert.ok(teamProtocol.matches(body));
    const message = await teamProtocol.message(body);
    if (prompt.includes('阶段 kind=IMPLEMENT') && message.tool_calls?.some(call => call.function.name === 'wait_agent')) {
      parentWaitObserved = true; confirmParentWait();
    }
    if (prompt.includes('阶段 kind=SUBAGENT') && prompt.includes('委派目标：TEAM_SMOKE_WRITE') && results.length === 3) {
      assert.equal(parentWaitObserved, true, 'Hold the final child HTTP only after the parent has selected its dependency wait');
      pendingModelResponses.push(response); await pendingWriterGate;
    }
    response.writeHead(200, { 'Content-Type': 'application/json' });
    response.end(JSON.stringify({ id: `standalone-team-${teamProtocol.calls.length}`, model: 'fixture', choices: [{ message, finish_reason: message.tool_calls ? 'tool_calls' : 'stop' }], usage: { prompt_tokens: 10, completion_tokens: 5 } }));
  } catch (error) {
    modelErrors.push(error.message); response.writeHead(500, { 'Content-Type': 'application/json' }); response.end(JSON.stringify({ error: { message: error.message } }));
  }
});
const contentTypes = { '.html': 'text/html', '.js': 'text/javascript', '.css': 'text/css', '.json': 'application/json' };
const web = createServer(async (request, response) => {
  try {
    const route = new URL(request.url, 'http://localhost').pathname;
    if (route.startsWith('/service/api/')) {
      const chunks = []; for await (const chunk of request) chunks.push(chunk);
      const upstream = await fetch(`${baseUrl}${request.url.slice('/service'.length)}`, {
        method: request.method,
        headers: { Authorization: request.headers.authorization || '', 'Content-Type': request.headers['content-type'] || 'application/json' },
        ...(!['GET', 'HEAD'].includes(request.method) ? { body: Buffer.concat(chunks) } : {}),
        signal: AbortSignal.timeout(5000),
      });
      response.writeHead(upstream.status, { 'Content-Type': upstream.headers.get('content-type') || 'application/json' });
      response.end(Buffer.from(await upstream.arrayBuffer()));
      return;
    }
    if (route === '/workbench-config.json') {
      response.writeHead(200, { 'Content-Type': 'application/json' });
      response.end(JSON.stringify({ apiBaseUrl: '/service' }));
      return;
    }
    if (!/^\/(?:index\.html|theme-init\.js|assets\/[a-zA-Z0-9_.-]+)?$/.test(route)) { response.writeHead(404); response.end(); return; }
    const file = join(webDist, route === '/' ? 'index.html' : route);
    const extension = file.slice(file.lastIndexOf('.'));
    response.writeHead(200, { 'Content-Type': contentTypes[extension] || 'application/octet-stream' });
    response.end(readFileSync(file));
  } catch { response.writeHead(502); response.end(); }
});
try {
  for (let attempt = 0; attempt < 150; attempt++) {
    if (processError) throw processError;
    if (core.exitCode !== null) throw new Error(`核心提前退出（${core.exitCode}）：${logs}`);
    const port = logs.match(/Tomcat started on port (\d+)/)?.[1];
    if (port) { baseUrl = `http://127.0.0.1:${port}`; break; }
    await new Promise(resolveWait => setTimeout(resolveWait, 200));
  }
  if (!baseUrl) throw new Error('独立核心启动超时');
  const health = () => fetch(`${baseUrl}/api/health`, { headers: { Authorization: `Bearer ${token}` }, signal: AbortSignal.timeout(3000) });
  const api = async (path, body, timeoutMs = 5000) => {
    let response;
    try {
      response = await fetch(`${baseUrl}/api${path}`, { method: body === undefined ? 'GET' : 'POST', headers: { Authorization: `Bearer ${token}`, 'Content-Type': 'application/json' }, ...(body === undefined ? {} : { body: JSON.stringify(body) }), signal: AbortSignal.timeout(timeoutMs) });
    } catch (error) {
      throw new Error(`${path}: ${error.message}`, { cause: error });
    }
    const text = await response.text();
    assert.equal(response.status, 200, `${path}: HTTP ${response.status}: ${text.slice(0, 500)}`);
    return JSON.parse(text);
  };
  assert.equal((await health()).status, 200);
  assert.equal((await fetch(`${baseUrl}/api/state`)).status, 401);
  await new Promise(resolveListen => web.listen(0, '127.0.0.1', resolveListen));
  const webUrl = `http://127.0.0.1:${web.address().port}`;
  browser = await chromium.launch({ headless: true, channel: process.env.PLAYWRIGHT_CHANNEL || (windows ? 'msedge' : undefined) });
  const page = await browser.newPage();
  await page.addInitScript(() => Object.defineProperty(navigator, 'onLine', { configurable: true, value: false }));
  const browserNetworkRequests = [];
  page.on('request', request => {
    const path = new URL(request.url()).pathname;
    if (path.startsWith('/service/api/')) browserNetworkRequests.push({ method: request.method(), path, authorized: request.headers().authorization === `Bearer ${token}` });
  });
  const errors = [];
  page.on('pageerror', error => errors.push(error.message));
  const [themeInitResponse] = await Promise.all([
    page.waitForResponse(response => new URL(response.url()).pathname === '/theme-init.js'),
    page.goto(webUrl),
  ]);
  const themeInitBody = await themeInitResponse.body();
  themeInitDelivery = { path: '/theme-init.js', status: themeInitResponse.status(), contentType: themeInitResponse.headers()['content-type'],
    bytes: themeInitBody.length, sha256: sha256(themeInitBody), expected: expectedThemeInit, source: 'PRODUCTION_INDEX_BROWSER_RESPONSE' };
  assert.equal(themeInitDelivery.status, 200);
  assert.equal(themeInitDelivery.contentType, 'text/javascript');
  assert.equal(themeInitDelivery.bytes, expectedThemeInit.bytes);
  assert.equal(themeInitDelivery.sha256, expectedThemeInit.sha256);
  await page.getByRole('button', { name: '连接设置', exact: true }).click();
  assert.equal(await page.getByLabel('本机核心地址', { exact: true }).inputValue(), '/service');
  await page.getByLabel('访问令牌', { exact: true }).fill(token);
  await page.getByRole('button', { name: '连接并验证', exact: true }).click();
  await page.getByRole('dialog').waitFor({ state: 'hidden' });
  await page.getByRole('button', { name: '本地核心已连接', exact: true }).waitFor();
  assert.equal(await page.evaluate(() => navigator.onLine), false);
  const originalCoreHealth = await api('/health'); assert.equal(originalCoreHealth.corePid, core.pid);
  const networkRequestIndex = browserNetworkRequests.length;
  await page.context().setOffline(true);
  await page.getByRole('button', { name: '本地核心未连接', exact: true }).waitFor({ timeout: 5000 });
  const coreWhileBrowserOffline = await api('/health'); assert.equal(coreWhileBrowserOffline.corePid, core.pid);
  const restoredAt = Date.now(); await page.context().setOffline(false);
  await page.getByRole('button', { name: '本地核心已连接', exact: true }).waitFor({ timeout: 1500 });
  const recoveryReads = browserNetworkRequests.slice(networkRequestIndex);
  assert.ok(recoveryReads.length >= 2 && recoveryReads.every(request => request.method === 'GET' && request.authorized));
  const browserOfflineRecovery = { browserTransportActuallyBlocked: true, controlledNavigatorOnlineHint: false,
    coreReachableWhileBrowserOffline: true, originalCorePidUnchanged: coreWhileBrowserOffline.corePid === originalCoreHealth.corePid,
    onlineRecoveryMs: Date.now() - restoredAt, recoveryReads, automaticTaskWriteReplay: false,
    scope: 'REAL_JAVA_CORE_AND_BROWSER_TRANSPORT_OFFLINE_WITH_CONTROLLED_NAVIGATOR_HINT; NO_OS_NETWORK_ADAPTER_CHANGES' };
  await page.getByRole('button', { name: '资源与设置', exact: true }).click();
  await page.getByRole('heading', { name: '让合适的 Agent，做合适的事' }).waitFor();
  assert.equal(await page.evaluate(() => typeof window.workbench), 'undefined');
  await page.reload();
  await page.getByRole('button', { name: '项目总览', exact: true }).waitFor();
  const projectDir = join(dir, '中文 standalone project');
  mkdirSync(projectDir);
  mkdirSync(join(projectDir, 'src'));
  writeFileSync(join(projectDir, 'README.md'), 'Standalone lifecycle fixture\n');
  writeFileSync(join(projectDir, 'src/greeting.txt'), 'hello\n');
  writeFileSync(join(projectDir, '.gitattributes'), '* text eol=lf\n');
  writeFileSync(join(projectDir, 'verify.mjs'), "import assert from 'node:assert/strict'; import {readFileSync} from 'node:fs'; assert.equal(process.env.WORKBENCH_TOKEN, undefined); assert.match(readFileSync('src/greeting.txt', 'utf8'), /^hello(?: agent)?\\n$/); console.log('standalone greeting verified');\n");
  for (const args of [['init'], ['config', 'user.name', 'Lifecycle fixture'], ['config', 'user.email', 'fixture@example.invalid'], ['add', '.'], ['commit', '-m', 'Create lifecycle fixture']]) execFileSync('git', ['-C', projectDir, ...args], { stdio: 'ignore', windowsHide: true });
  await new Promise(resolveListen => model.listen(0, '127.0.0.1', resolveListen));
  const project = await api('/projects', { path: projectDir });
  await page.reload();
  await page.getByRole('button', { name: '协作会话', exact: true }).click();
  await page.getByLabel('新会话名称', { exact: true }).fill('独立浏览器持久会话');
  await page.getByRole('button', { name: '创建会话', exact: true }).click();
  await page.getByRole('tab', { name: '独立浏览器持久会话', exact: true }).waitFor();
  await page.getByLabel('协作笔记', { exact: true }).fill('通过真实同源代理写入并重载验证');
  await page.getByRole('button', { name: '保存笔记', exact: true }).click();
  await page.getByText('通过真实同源代理写入并重载验证', { exact: true }).waitFor();
  await page.reload(); await page.getByRole('button', { name: '协作会话', exact: true }).click();
  await page.getByText('通过真实同源代理写入并重载验证', { exact: true }).waitFor();
  const session = (await api(`/projects/${project.id}/sessions`)).sessions.find(item => item.title === '独立浏览器持久会话');
  assert.ok(session?.id);
  await page.getByRole('button', { name: '关闭会话 独立浏览器持久会话', exact: true }).click();
  await page.getByRole('tab', { name: '独立浏览器持久会话', exact: true }).waitFor({ state: 'hidden' });
  await page.getByRole('button', { name: '全局搜索会话', exact: true }).click();
  await page.getByLabel('搜索会话记录', { exact: true }).fill('同源代理');
  await page.getByRole('button', { name: '搜索', exact: true }).click();
  await page.locator('.session-search-result').click();
  const located = page.locator('.session-records .search-target');
  await located.waitFor({ state: 'visible' });
  assert.ok((await located.innerText()).includes('通过真实同源代理写入并重载验证'));
  assert.equal((await api(`/projects/${project.id}/sessions/${session.id}`)).isOpen, true);
  await page.getByRole('button', { name: '返回最新记录', exact: true }).click();
  const route = await api('/routes', { name: 'Local lifecycle fixture', engine: 'API', model: 'fixture', baseUrl: `http://127.0.0.1:${model.address().port}/v1` });
  const childRoute = await api('/routes', { name: 'Explicit child lifecycle route', engine: 'API', model: 'fixture', baseUrl: route.baseUrl });
  const reviewer = (await api('/agent-definitions')).find(definition => definition.id === 'agent-reviewer');
  const sample = await api('/tasks', { projectId: project.id, routeId: childRoute.id, title: '固定副路由样例', goal: 'STANDALONE_ROUTE_SAMPLE: inspect the original greeting without changing it.', mode: 'LEAD',
    contract: { scope: ['src/**'], acceptance: ['Keep the original greeting unchanged.'], commands: ['node verify.mjs'] }, budget: { maxCalls: 24, reserveCalls: 6 }, locks: { engine: 'API', model: 'fixture' } });
  await api(`/tasks/${sample.id}/approve`, {});
  let sampleReady = false, sampleState, sampleActions;
  const sampleDeadline = Date.now() + 180000;
  while (Date.now() < sampleDeadline) {
    const current = await api(`/tasks/${sample.id}`);
    sampleState = current;
    assert.ok(!['FAILED', 'UNKNOWN', 'WAITING_INPUT', 'CANCELLED'].includes(current.state), `route sample ${current.state}: ${current.error}`);
    if (current.state === 'AWAITING_ACCEPTANCE' && current.taskExecution?.state === 'SUCCEEDED') {
      sampleActions = await api(`/tasks/${sample.id}/dispatch-actions?limit=1`);
      if (sampleActions.actions[0]?.state === 'SETTLED') { sampleReady = true; break; }
    }
    await new Promise(resolveWait => setTimeout(resolveWait, 100));
  }
  if (!sampleReady) writeFileSync(join(dir, 'route-sample-timeout.json'), JSON.stringify({ sample: sampleState, actions: sampleActions, timeoutMs: 180000 }, null, 2) + '\n');
  assert.equal(sampleReady, true, 'The route sample must settle before candidate confirmation');
  const content = Object.fromEntries(['name', 'role', 'instructions', 'capabilities', 'scope', 'maxCalls', 'projectId', 'routeId', 'enabled'].map(key => [key, reviewer[key]]));
  content.routeId = childRoute.id;
  const candidate = await api('/agent-definition-candidates', { requestId: randomUUID(), definitionId: reviewer.id, expectedBaseVersion: reviewer.version, source: 'EDIT', definition: content });
  const selection = { candidateId: candidate.id, permissions: ['read', 'search'], scope: ['**'], maxCalls: reviewer.maxCalls, mcpActionKeys: [] };
  const preview = await api(`/tasks/${sample.id}/agent-definition-trials/preview`, selection);
  const queued = await api(`/tasks/${sample.id}/agent-definition-trials`, { ...selection, requestId: randomUUID(), expectedPreviewDigest: preview.previewDigest, confirmed: true });
  let routeTrial;
  for (let attempt = 0; attempt < 600; attempt++) {
    routeTrial = await api(`/agent-definition-trials/${queued.id}`, undefined, 20000);
    assert.ok(!['FAILED', 'UNKNOWN', 'CANCELLED', 'BUDGET_EXHAUSTED'].includes(routeTrial.state), `route trial ${routeTrial.state}: ${routeTrial.error || routeTrial.publishBlockedReason}`);
    if (routeTrial.publishable) break;
    await new Promise(resolveWait => setTimeout(resolveWait, 100));
  }
  assert.equal(routeTrial.publishable, true, routeTrial.publishBlockedReason);
  const reviewerPublication = await api(`/agent-definition-candidates/${candidate.id}/publish`, { requestId: randomUUID(), trialId: routeTrial.id, expectedCandidateDigest: candidate.digest, expectedBaseVersion: reviewer.version, expectedSourceDigest: routeTrial.sourceDigest });
  assert.equal(reviewerPublication.definition.version, reviewer.version + 1); assert.equal(reviewerPublication.definition.routeId, childRoute.id);
  const mcp = await configureTeamMcp(api, project.id, `http://127.0.0.1:${model.address().port}/team-mcp`);
  // This response waits through the real dependent copy and parent write before wait_agent.
  mcp.binding.timeoutMs = 15000;
  const definitions = (await api(`/agent-definitions?projectId=${project.id}`)).filter(definition => ['agent-developer', 'agent-reviewer'].includes(definition.id));
  const task = await api('/tasks', { projectId: project.id, sessionId: session.id, routeId: route.id, title: '客户端退出不中断', goal: teamGoal, mode: 'LEAD', locks: { engine: 'API', model: 'fixture' }, contract: { scope: ['**'], acceptance: ['核心继续处理在途副请求，按依赖采纳并保留原始来源'], commands: ['node verify.mjs'] }, budget: { maxCalls: 40, reserveCalls: 6 }, collaboration: { enabled: true, definitionIds: definitions.map(definition => definition.id), definitionVersions: Object.fromEntries(definitions.map(definition => [definition.id, definition.version])), allowedRouteIds: [childRoute.id], maxActive: 3, maxDepth: 2, maxTotal: 2 }, mcpBindings: [mcp.binding], mcpBudget: { maxCalls: 2, maxDurationMs: 20000 } });
  await api(`/tasks/${task.id}/team/messages`, { requestId: 'standalone_team_note', content: userNote });
  await api(`/tasks/${task.id}/approve`, {});
  // Windows 创建和复核独立 Git 现场可能耗时超过一分钟，观察期间只读取原任务。
  const observeTask = async (phase, condition, timeoutMs = windows ? 180000 : 60000) => {
    const deadline = Date.now() + timeoutMs; let current;
    while (Date.now() < deadline) {
      current = await api(`/tasks/${task.id}`);
      if (['FAILED', 'UNKNOWN', 'WAITING_INPUT', 'CANCELLED'].includes(current.state)) break;
      if (await condition(current)) return current;
      await new Promise(resolveWait => setTimeout(resolveWait, 100));
    }
    const failure = { phase, timeoutMs, recordedAt: new Date().toISOString(), taskId: task.id, state: current?.state, stage: current?.currentStage, error: current?.error, rootCalls: current?.budget?.usedCalls, pendingModelResponses: pendingModelResponses.length, modelCalls: teamProtocol.calls };
    writeFileSync(join(dir, 'failure-before-cleanup.json'), JSON.stringify(failure, null, 2));
    throw new Error(`${phase} 未达到预期：${failure.state} / ${failure.stage} / ${failure.error || '有界等待结束'}；清理前记录已保留。`);
  };
  await observeTask('实际副请求派发', () => pendingModelResponses.length > 0);
  assert.equal(pendingModelResponses.length, 1, '副任务必须实际进入模型请求，不能只验证空闲核心');
  let pendingTeam;
  await observeTask('父等待及副任务依赖', async () => {
    pendingTeam = await api(`/tasks/${task.id}/team`);
    return pendingTeam.agents.length === 2 && pendingTeam.runs.some(run => run.kind === 'IMPLEMENT' && run.state === 'WAITING_CHILDREN');
  });
  const pendingWriter = pendingTeam.agents.find(agent => agent.title === writerTitle), pendingReader = pendingTeam.agents.find(agent => agent.title === readerTitle);
  assert.ok(pendingWriter && pendingReader); assert.equal(pendingWriter.state, 'RUNNING'); assert.equal(pendingReader.state, 'WAITING_DEPENDENCY');
  assert.ok(pendingTeam.runs.some(run => run.kind === 'IMPLEMENT' && run.state === 'WAITING_CHILDREN'));
  assert.equal((await api('/state')).system.activeModels, 1, '等待中的父运行已释放模型容量，只有实际子 HTTP 请求仍占用一个容量');
  const runPanel = page.getByRole('region', { name: 'Agent 运行记录' });
  const writerRun = runPanel.locator('.agent-run').filter({ has: page.getByRole('heading', { name: writerTitle, exact: true }) });
  await writerRun.getByRole('button', { name: '查看来源任务', exact: true }).click();
  await page.getByRole('region', { name: '固定委派约定' }).getByText(`实现副 Agent · v${definitions.find(definition => definition.id === 'agent-developer').version}`, { exact: true }).waitFor();
  await page.getByRole('button', { name: '团队与副 Agent', exact: true }).click();
  const teamPanel = page.getByRole('region', { name: '团队与副 Agent' });
  const pendingWriterCard = teamPanel.locator('.team-agent').filter({ has: page.getByRole('heading', { name: writerTitle, exact: true }) });
  await pendingWriterCard.getByText('查看实际权限与来源', { exact: true }).click(); await pendingWriterCard.getByText(pendingWriter.requestId, { exact: true }).waitFor();
  await teamPanel.getByText('等待前置副任务', { exact: true }).waitFor();
  await page.getByRole('button', { name: '模型请求', exact: true }).click();
  const tracePanel = page.getByRole('region', { name: '模型请求追踪' });
  await tracePanel.getByText(`subagent-${pendingWriter.id} · 第 1 次 API 请求`, { exact: true }).waitFor();
  const requestTrace = (await api(`/tasks/${task.id}/model-requests`)).requests;
  const childRequests = requestTrace.filter(request => request.agentRunId === pendingWriter.agentRunId);
  assert.equal(childRequests.length, 4); assert.equal(childRequests.filter(request => request.state === 'SUCCEEDED').length, 3);
  const childRequest = childRequests.find(request => request.state === 'DISPATCHING');
  assert.ok(childRequest); assert.equal(childRequest.state, 'DISPATCHING'); assert.equal(childRequest.subtaskId, pendingWriter.id);
  const pendingLeases = (await api(`/tasks/${task.id}/worker-leases?limit=100`)).leases;
  const childLease = pendingLeases.find(lease => lease.agentRunId === pendingWriter.agentRunId && lease.kind === 'SUBAGENT_MODEL');
  assert.ok(childLease); assert.equal(childLease.state, 'ACTIVE'); assert.equal(childLease.id, childRequest.workerLeaseId);
  const actualWorker = (await api('/workers')).find(worker => worker.id === childLease.workerId);
  assert.ok(actualWorker); assert.notEqual(actualWorker.pid, core.pid); assert.equal(actualWorker.corePid, core.pid); assert.equal(actualWorker.parentPid, core.pid); assert.equal(actualWorker.deployment, 'LOCAL_PROCESS');
  assert.equal(childLease.executorPid, actualWorker.pid); assert.equal(childLease.processStartedAt, actualWorker.processStartedAt); assert.equal(childLease.executionNodeId, task.execution.executionNodeId);
  await page.getByRole('button', { name: 'Worker 执行', exact: true }).click();
  await page.getByRole('region', { name: 'Worker 实际执行记录' }).getByText(childLease.operationId, { exact: false }).waitFor();
  await page.getByRole('button', { name: '返回会话', exact: true }).click();

  await page.getByRole('button', { name: '关闭会话 独立浏览器持久会话', exact: true }).click();
  await page.getByRole('tab', { name: '独立浏览器持久会话', exact: true }).waitFor({ state: 'hidden' });
  assert.equal((await api(`/tasks/${task.id}`)).state, 'RUNNING', '关闭会话标签不能停止运行中的任务');
  assert.equal((await api(`/projects/${project.id}/sessions/${session.id}`)).isOpen, false);
  await browser.close(); browser = undefined;
  assert.equal((await health()).status, 200, '关闭浏览器后 API 继续运行');
  assert.equal((await api(`/tasks/${task.id}`)).state, 'RUNNING', '关闭浏览器后在途任务仍运行');
  const env = { ...process.env, JAVA_HOME: join(dir, 'missing-java'), WORKBENCH_JAVA_HOME: join(dir, 'missing-java'), WORKBENCH_USER_DATA: join(dir, 'desktop'), WORKBENCH_CORE_URL: baseUrl, WORKBENCH_CORE_TOKEN: token };
  const callsBeforeReconnect = teamProtocol.calls.length;
  delete env.ELECTRON_RUN_AS_NODE;
  desktop = await _electron.launch({ args: [root, ...(!windows && process.platform === 'linux' ? ['--no-sandbox'] : [])], executablePath: createRequire(import.meta.url)('electron'), env, timeout: 30000, dumpio: true });
  const window = await desktop.firstWindow();
  window.on('pageerror', error => errors.push(error.message));
  await window.getByRole('button', { name: '项目总览', exact: true }).waitFor();
  const connected = await window.evaluate(async () => {
    const connection = await window.workbench.getConnection();
    return { baseUrl: connection.baseUrl, status: (await fetch(`${connection.baseUrl}/api/health`, { headers: { Authorization: `Bearer ${connection.token}` } })).status };
  });
  assert.deepEqual(connected, { baseUrl, status: 200 });
  await desktop.close(); desktop = undefined;
  assert.equal((await health()).status, 200, '退出附加模式桌面后 API 继续运行');
  assert.equal((await api(`/tasks/${task.id}`)).state, 'RUNNING', '退出附加模式桌面不能暂停或取消已有任务');
  assert.equal(pendingModelResponses.length, 1, '客户端重连不能重复派发模型请求');
  assert.equal(teamProtocol.calls.length, callsBeforeReconnect, '父执行者等待子任务时，客户端重连不能重放已有请求');
  const reconnectedLease = (await api(`/tasks/${task.id}/worker-leases?limit=100`)).leases.find(lease => lease.id === childLease.id);
  assert.ok(reconnectedLease); assert.equal(reconnectedLease.state, 'ACTIVE'); assert.equal(reconnectedLease.workerId, childLease.workerId); assert.equal(reconnectedLease.epoch, childLease.epoch); assert.equal(reconnectedLease.createdAt, childLease.createdAt);
  const reconnectedWorker = (await api('/workers')).find(worker => worker.id === actualWorker.id);
  assert.equal(reconnectedWorker.pid, actualWorker.pid); assert.equal(reconnectedWorker.processStartedAt, actualWorker.processStartedAt); assert.equal(reconnectedWorker.heartbeatSource, 'CHILD_PIPE'); assert.ok(reconnectedWorker.lastHeartbeatSequence > 0);
  assert.equal(existsSync(join(dir, 'desktop/core')), false, '附加模式不创建嵌入核心');
  assert.deepEqual(errors, []);
  releasePendingWriter();
  const finished = await observeTask('团队执行与根回执', async current => {
    if (current.state !== 'AWAITING_ACCEPTANCE' || current.taskExecution?.state !== 'SUCCEEDED') return false;
    const dispatch = await api(`/tasks/${task.id}/dispatch-actions?limit=1`);
    return dispatch.actions[0]?.state === 'SETTLED';
  });
  const observed = await verifyTeamResult(api, finished, teamProtocol);
  assert.equal(observed.writer.routeId, route.id); assert.equal(observed.writer.routeVersion, route.version);
  assert.equal(observed.reader.routeId, childRoute.id); assert.equal(observed.reader.routeVersion, childRoute.version);
  assert.equal(readFileSync(join(projectDir, 'src/greeting.txt'), 'utf8'), 'hello\n');
  assert.deepEqual(modelErrors, []);
  browser = await chromium.launch({ headless: true, channel: process.env.PLAYWRIGHT_CHANNEL || (windows ? 'msedge' : undefined) });
  const resultPage = await browser.newPage(); resultPage.on('pageerror', error => errors.push(error.message)); await resultPage.goto(webUrl);
  await resultPage.getByRole('button', { name: '连接设置', exact: true }).click(); await resultPage.getByLabel('访问令牌', { exact: true }).fill(token); await resultPage.getByRole('button', { name: '连接并验证', exact: true }).click(); await resultPage.getByRole('dialog').waitFor({ state: 'hidden' });
  await resultPage.getByRole('button', { name: '研发任务', exact: true }).click(); await resultPage.getByRole('button', { name: /客户端退出不中断/ }).click();
  await resultPage.locator('.mcp-source').getByText(observed.writer.agentRunId, { exact: true }).waitFor();
  await resultPage.locator('.mcp-source').getByText(observed.mcp[0].modelRequestId, { exact: true }).waitFor();
  await resultPage.locator('.mcp-source').getByText(observed.mcp[0].toolCallId, { exact: true }).waitFor();
  await resultPage.getByRole('button', { name: '团队与副 Agent', exact: true }).click();
  const resultPanel = resultPage.getByRole('region', { name: '团队与副 Agent' }), writerCard = resultPanel.locator('.team-agent').filter({ has: resultPage.getByRole('heading', { name: writerTitle, exact: true }) });
  await writerCard.getByText('父 Agent 已核对采纳', { exact: false }).waitFor(); await writerCard.getByText('查看实际权限与来源', { exact: true }).click(); await writerCard.getByText(observed.writer.integrations[0].operationId, { exact: true }).waitFor();
  const readerCard = resultPanel.locator('.team-agent').filter({ has: resultPage.getByRole('heading', { name: readerTitle, exact: true }) });
  await readerCard.getByText('查看实际权限与来源', { exact: true }).click();
  await readerCard.getByText('src/', { exact: true }).waitFor();
  await readerCard.getByText('未授权', { exact: true }).waitFor();
  assert.equal(observed.reader.waitReceipts.length, 1);
  const [wait] = observed.reader.waitReceipts;
  const parentRequest = observed.trace.requests.find(request => request.id === wait.requestId);
  assert.equal(parentRequest.agentRunId, observed.reader.parentRunId);
  assert.ok(parentRequest.toolCallSources.some(call => call.toolName === 'wait_agent' && call.toolCallId === wait.toolCallId));
  assert.equal(wait.agentState, observed.reader.state);
  assert.equal(wait.evidenceId, observed.reader.evidenceId);
  assert.equal(wait.resultVersion, observed.reader.resultVersion);
  const waitPanel = readerCard.getByRole('region', { name: '父运行等待回执' });
  for (const value of [wait.requestId, wait.toolCallId, wait.evidenceId, wait.resultVersion]) {
    await waitPanel.getByText(value, { exact: true }).waitFor();
  }
  await writerCard.getByRole('button', { name: '查看副任务请求' }).click(); await writerCard.getByRole('region', { name: '模型请求追踪' }).getByText(`subagent-${observed.writer.id} · 第 1 次 API 请求`, { exact: true }).waitFor();
  await resultPage.locator('.toast').waitFor({ state: 'hidden' });
  await resultPage.evaluate(() => window.scrollTo(0, 0));
  await resultPage.screenshot({ path: join(root, `web/qa/team-real-${process.platform}.png`), fullPage: true });
  await resultPage.getByRole('button', { name: 'Worker 执行', exact: true }).click();
  const workerPanel = resultPage.getByRole('region', { name: 'Worker 实际执行记录' });
  const writerLeaseCard = workerPanel.locator('.worker-lease').filter({ hasText: childLease.operationId });
  await writerLeaseCard.getByText('本机执行已返回', { exact: true }).waitFor();
  await writerLeaseCard.getByText(childLease.workerId, { exact: true }).waitFor();
  await writerLeaseCard.getByText(`本机独立 Worker · PID ${actualWorker.pid}`, { exact: true }).waitFor(); await writerLeaseCard.getByText(`PID ${core.pid}`, { exact: true }).waitFor();
  await resultPage.evaluate(() => window.scrollTo(0, 0)); await resultPage.screenshot({ path: join(root, `web/qa/worker-real-${process.platform}.png`), fullPage: true });
  await resultPage.getByRole('button', { name: '团队与副 Agent', exact: true }).click();
  const messagePanel = resultPanel.getByRole('region', { name: '团队消息' }); await messagePanel.getByLabel('团队消息', { exact: true }).fill('通过真实代理保存的用户团队资料'); await messagePanel.getByRole('button', { name: '发送团队消息', exact: true }).click(); await messagePanel.getByRole('status').getByText('消息已保存').waitFor();
  await resultPage.reload(); await resultPage.getByRole('button', { name: '研发任务', exact: true }).click(); await resultPage.getByRole('button', { name: /客户端退出不中断/ }).click(); await resultPage.getByRole('button', { name: '团队与副 Agent', exact: true }).click(); await resultPage.getByRole('region', { name: '团队消息' }).getByText('通过真实代理保存的用户团队资料', { exact: true }).waitFor();
  assert.equal((await api(`/tasks/${task.id}/team/messages`)).messages.filter(message => message.content === '通过真实代理保存的用户团队资料' && message.sender === 'USER').length, 1);
  await api(`/tasks/${task.id}/accept`, {}); assert.equal((await api(`/tasks/${task.id}`)).state, 'COMPLETED');
  assert.deepEqual(errors, []);
  report = { date: new Date().toISOString(), version, platform: process.platform, coreIndependentOfWebAndNpm: true, runtimeProxyConfiguration: true, browserWorkflowWithoutBridge: true, sessionWorkflowThroughProxy: true, sessionSearchAndReopenThroughProxy: true, agentRunActivityThroughProxy: true, modelRequestTraceThroughProxy: true, savedNotesSurviveReload: true, sessionClosePreservesRunningTask: true, browserClosePreservesCore: true, desktopUsesExistingCoreWithoutJava: true, desktopExitPreservesCore: true, clientExitPreservesRunningTask: true, modelRequestsBeforeAndAfterReconnect: pendingModelResponses.length, childRequestPreservedOnReconnect: childRequest.id, workerLeasePreservedOnReconnect: childLease.id, workerId: childLease.workerId, workerEpoch: childLease.epoch, workerPid: actualWorker.pid, repositoryBindingId: finished.execution.repositoryBindingId, workerReceiptsVerified: observed.workerLeases.length, parentWaitReleasesModelCapacity: true, teamDependencyAdoptionThroughProxy: true, teamMessagesSurviveReload: true, mcpActualChildSourceThroughProxy: true, teamRootCalls: finished.budget.usedCalls, teamChildRuns: observed.team.agents.map(agent => ({ id: agent.id, agentRunId: agent.agentRunId, state: agent.state, integrationState: agent.integrationState })), externalMcpCalls: teamProtocol.mcpCalls.length, pageErrors: errors, modelErrors };
  Object.assign(report, { corePid: core.pid, workerDeployment: actualWorker.deployment, workerProcessStartedAt: actualWorker.processStartedAt, workerHeartbeatSource: reconnectedWorker.heartbeatSource, workerHeartbeatSequenceOnReconnect: reconnectedWorker.lastHeartbeatSequence });
  Object.assign(report, { productionWebRoot: webDist, localCoreReachableWithOfflineNavigatorHint: true, browserOfflineRecovery });
  Object.assign(report, { reviewerCandidateId: candidate.id, reviewerTrialId: routeTrial.id, reviewerPublishedVersion: reviewerPublication.definition.version,
    candidateRouteSetupScope: 'EXPLICIT_CONFIRMED_SAMPLE_REAL_READ_SEARCH_TRIAL_BEFORE_PUBLICATION; SEPARATE_SAMPLE_BUDGET', routeTrialCalls,
    rootRouteId: route.id, readerRouteId: observed.reader.routeId, writerRouteId: observed.writer.routeId,
    parentWaitBeforeChildFinalResponse: parentWaitObserved, heldChildRequestNumber: 4, verifiedReaderWaitReceipt: wait,
    fixtureDependencyGateTimeoutMs: 14000, fixtureMcpTimeoutMs: mcp.binding.timeoutMs });
} catch (error) {
  failure = error;
} finally {
  confirmParentWait(); releasePendingWriter();
  if (browser) await browser.close();
  if (desktop) await desktop.close();
  for (const response of pendingModelResponses) response.destroy();
  model.closeAllConnections();
  await new Promise(resolveClose => model.close(resolveClose));
  await new Promise(resolveClose => web.close(resolveClose));
  if (baseUrl) { try { await fetch(`${baseUrl}/api/shutdown`, { method: 'POST', headers: { Authorization: `Bearer ${token}` }, signal: AbortSignal.timeout(2000) }); } catch {} }
  for (let attempt = 0; attempt < 250 && !lifecycle.close; attempt++) await new Promise(resolveWait => setTimeout(resolveWait, 100));
  if (!lifecycle.close) {
    lifecycle.forced = true; core.kill();
    for (let attempt = 0; attempt < 50 && !lifecycle.close; attempt++) await new Promise(resolveWait => setTimeout(resolveWait, 100));
  }
  if (!lifecycle.close) { lifecycle.stopUnconfirmed = true; core.stdout.destroy(); core.stderr.destroy(); core.unref(); }
}
const jarUnchanged = sha256(readFileSync(jar)) === jarSha256;
const passed = Boolean(report) && !failure && jarUnchanged && !lifecycle.forced && !lifecycle.stopUnconfirmed
  && lifecycle.exit?.code === 0 && lifecycle.close?.code === 0;
const receipt = { ...report, status: passed ? 'passed' : 'failed', version, directory: dir, jarSha256, jarUnchanged,
  driverSha256: sha256(driverSource), teamFixtureSha256: sha256(teamFixtureSource), themeInitDelivery, lifecycle, routeTrialCalls, modelErrors,
  error: failure ? { name: failure.name, message: failure.message, stack: failure.stack } : null };
writeFileSync(join(dir, 'receipt.json'), JSON.stringify(receipt, null, 2) + '\n', { flag: 'wx' });
if (passed && process.env.WORKBENCH_PRESERVE_QA !== '1') {
  mkdirSync(join(root, 'docs/qa'), { recursive: true });
  writeFileSync(join(root, `docs/qa/standalone-${process.platform}.json`), JSON.stringify(receipt, null, 2) + '\n');
}
console.log(JSON.stringify(receipt, null, 2));
if (failure) throw failure;
assert.equal(passed, true, 'Standalone lifecycle must finish naturally with the original Jar');
