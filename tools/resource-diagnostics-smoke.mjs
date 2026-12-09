import assert from 'node:assert/strict';
import { readModelRequestLeaseSnapshot } from './model-request-reconciliation-fixture.mjs';
import { execFileSync, spawn } from 'node:child_process';
import { createHash, randomBytes } from 'node:crypto';
import { createServer } from 'node:http';
import { existsSync, mkdirSync, mkdtempSync, readFileSync, readdirSync, statSync, writeFileSync } from 'node:fs';
import { createRequire } from 'node:module';
import { dirname, extname, join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import { javaHome } from './java-runtime.mjs';

const root = resolve(dirname(fileURLToPath(import.meta.url)), '..'), windows = process.platform === 'win32';
const modules = createRequire(join(root, 'web/package.json')), { chromium, expect } = modules('@playwright/test');
const version = JSON.parse(readFileSync(join(root, 'package.json'), 'utf8')).version;
const javaRoot = javaHome(root), java = join(javaRoot, 'bin', windows ? 'java.exe' : 'java');
const jar = join(root, `core/target/agent-workbench-core-${version}.jar`);
const webDist = resolve(root, process.env.WORKBENCH_RESOURCE_WEB_DIST || 'web/dist');
if (!existsSync(jar) || !existsSync(join(webDist, 'index.html'))) throw new Error('请先构建当前核心 JAR 和生产 Web。');
mkdirSync(join(root, '.runtime'), { recursive: true });
const directory = mkdtempSync(join(root, '.runtime/resource-diagnostics-')), evidence = join(directory, 'reports'); mkdirSync(evidence);
const token = randomBytes(32).toString('hex'), checks = [], requests = [], modelCalls = [], modelErrors = [], pageErrors = [], browserRequests = [], productionResponses = [], screenshots = [];
const originalProcesses = new Map(), lifecycle = { startedAt: new Date().toISOString(), forced: false }, tasks = [];
const hash = bytes => createHash('sha256').update(bytes).digest('hex');
const scrub = value => JSON.parse(JSON.stringify(value).replaceAll(token, '[LOCAL_CORE_TOKEN_REDACTED]'));
const save = (name, value) => writeFileSync(join(evidence, name), JSON.stringify(scrub(value), null, 2) + '\n', { flag: 'wx' });
const wait = ms => new Promise(done => setTimeout(done, ms));
const pass = name => { checks.push({ name, status: 'passed', at: new Date().toISOString() }); console.log(`PASS ${name}`); };
let phase = 'inputs', core, coreLogs = '', coreError, baseUrl, browser, page, failure, result, first, second, originalHolder, originalLocalHolder, pendingRequest, firstHeldFacts;
let releaseHeld;
const heldGate = new Promise(done => { releaseHeld = done; });
const inputs = { version, platform: process.platform, jar, jarSha256: hash(readFileSync(jar)), webDist, coreUnixDomainTmpdir: windows ? directory : '.',
  productionWeb: readdirSync(webDist, { recursive: true }).filter(file => statSync(join(webDist, file)).isFile()).sort().map(file => ({ file: file.replaceAll('\\', '/'), sha256: hash(readFileSync(join(webDist, file))) })),
  sources: [fileURLToPath(import.meta.url), join(root, 'tools/java-runtime.mjs'), join(root, 'tools/ProcessRecoveryProbe.java'), join(root, 'tools/model-request-reconciliation-fixture.mjs')].map(path => ({ path, sha256: hash(readFileSync(path)) })),
  browserModule: '@playwright/test from web/package.json', browserVersion: modules('@playwright/test/package.json').version,
  fixture: 'PRODUCTION_JAR_AND_PRODUCTION_WEB_WITH_LOCAL_HTTP_RESPONSE_GATE', controlledEntryPoint: false, databaseMutation: false,
  diagnosticScope: 'LOCAL_LEASES_AND_TEAM_DEPENDENCIES; persistent write protection and remote UNKNOWN remain separate original records',
  factsReadScope: 'RESOURCE_DIAGNOSTICS_ARE_ATOMIC; OTHER_TASK_API_READS_ARE_SEQUENTIAL_NOT_A_SHARED_SQLITE_SNAPSHOT', runtimeConfig: { apiBaseUrl: '/service' } };
save('inputs.json', inputs);
for (const item of inputs.sources) writeFileSync(join(evidence, `input-${item.path.split(/[\\/]/).at(-1)}`), readFileSync(item.path), { flag: 'wx' });
const productionFiles = new Map(inputs.productionWeb.map(item => [`/${item.file}`, join(webDist, item.file)]));
productionFiles.set('/', join(webDist, 'index.html'));

async function until(name, action, timeout = 45000) {
  const deadline = Date.now() + timeout;
  while (Date.now() < deadline) { const value = await action(); if (value) return value; await wait(100); }
  throw new Error(`${name} 未在有界期限内达到预期`);
}

async function api(path, body, expected = 200) {
  const method = body === undefined ? 'GET' : 'POST', began = Date.now(); let response, value;
  try {
    response = await fetch(`${baseUrl}/api${path}`, { method, headers: { Authorization: `Bearer ${token}`, 'Content-Type': 'application/json' },
      ...(body === undefined ? {} : { body: JSON.stringify(body) }), signal: AbortSignal.timeout(15000) });
    const text = await response.text(); try { value = JSON.parse(text); } catch { value = text; }
    assert.equal(response.status, expected, `${path}: HTTP ${response.status}: ${JSON.stringify(value).slice(0, 500)}`); return value;
  } finally { requests.push({ path, method, request: body, status: response?.status, expected, durationMs: Date.now() - began, response: value }); }
}

async function facts(taskId) {
  return { task: await api(`/tasks/${taskId}`), executions: (await api(`/tasks/${taskId}/task-executions?limit=100`)).executions,
    actions: (await api(`/tasks/${taskId}/dispatch-actions?limit=100`)).actions, runs: (await api(`/tasks/${taskId}/agent-runs?limit=100`)).runs,
    operations: await api(`/tasks/${taskId}/operations`), leases: (await api(`/tasks/${taskId}/worker-leases?limit=100`)).leases,
    requests: (await api(`/tasks/${taskId}/model-requests?limit=100`)).requests };
}

function remember(value) {
  if (value?.pid > 0 && value.processStartedAt) originalProcesses.set(`${value.pid}@${value.processStartedAt}`, { pid: value.pid, processStartedAt: value.processStartedAt });
}

function probe(mode, pid, birth = 'unused') {
  return JSON.parse(execFileSync(java, ['-Dfile.encoding=UTF-8', '-cp', join(directory, 'probe-classes'), 'ProcessRecoveryProbe', mode, String(pid), birth], { encoding: 'utf8', windowsHide: true, timeout: 15000 }));
}

function assertSource(owner, taskFacts) {
  assert.equal(owner.taskId, taskFacts.task.id); assert.equal(owner.taskExecutionId, taskFacts.task.taskExecutionId);
  assert.equal(owner.ownerId, `agent:${owner.taskId}:${owner.agentRunId}`);
  const run = taskFacts.runs.find(item => item.id === owner.agentRunId); assert.ok(run, 'Resource owner must identify the original run');
  assert.equal(run.taskExecutionId, owner.taskExecutionId); assert.equal(run.taskId, owner.taskId);
  if (owner.operationId) assert.equal(owner.operationId, run.operationId);
  return run;
}

function assertOriginalHolder(snapshot) {
  assert.equal(snapshot.protocolVersion, 1); assert.equal(snapshot.scope, 'LOCAL_LEASES_AND_TEAM_DEPENDENCIES');
  const held = snapshot.holders.items.find(item => item.leaseId === originalHolder.leaseId);
  assert.deepEqual(held, originalHolder, 'The original lease, request and acquisition owner must remain unchanged');
  assert.deepEqual(snapshot.holders.items.find(item => item.leaseId === originalLocalHolder.leaseId), originalLocalHolder, 'The original local process grant remains independent from the remote reservation');
  assert.deepEqual(snapshot.holders.items.filter(item => item.requestId === originalHolder.requestId).map(item => item.leaseId).sort(), [originalHolder.leaseId, originalLocalHolder.leaseId].sort());
  assert.equal(snapshot.used.model, 1); assert.equal(snapshot.used.process, 1); assert.equal(snapshot.used[`route:${first.routeId}`], 1);
  return held;
}

const model = createServer(async (request, response) => {
  try {
    assert.equal(request.method, 'POST'); assert.equal(request.url, '/v1/chat/completions');
    const chunks = []; for await (const bytes of request) chunks.push(bytes); const raw = Buffer.concat(chunks), body = JSON.parse(raw.toString('utf8'));
    assert.equal(body.model, 'resource-http-fixture');
    const prompt = body.messages.filter(message => ['system', 'user'].includes(message.role)).map(message => message.content).join('\n');
    const stage = prompt.match(/阶段 kind=([A-Z_]+)/)?.[1], goal = prompt.includes('RESOURCE_DIAGNOSTICS_QUEUED') ? 'queued' : prompt.includes('RESOURCE_DIAGNOSTICS_HELD') ? 'held' : 'unrecognized';
    const call = { number: modelCalls.length + 1, stage, goal, receivedAt: new Date().toISOString(), inputBytes: raw.length, inputDigest: hash(raw), requestPath: request.url };
    modelCalls.push(call); writeFileSync(join(evidence, `model-${call.number}-request.json`), raw, { flag: 'wx' });
    assert.equal(goal, 'held', 'The queued task must never reach the actual model HTTP server'); assert.ok(modelCalls.length <= 3);
    if (call.number === 1) {
      assert.equal(stage, 'INVESTIGATE'); call.heldAt = new Date().toISOString();
      let timer; try { await Promise.race([heldGate, new Promise((_, reject) => { timer = setTimeout(() => reject(new Error('Original model HTTP response gate exceeded 120 seconds')), 120000); })]); }
      finally { clearTimeout(timer); }
      call.releasedAt = new Date().toISOString();
    }
    const content = stage === 'REVIEW' ? JSON.stringify({ approved: true, issues: [], summary: 'Original resource fixture verification and independent review preserved.' }) : 'Original resource fixture stage completed without file or tool mutations.';
    const payload = JSON.stringify({ id: `resource-http-response-${call.number}`, model: body.model, choices: [{ message: { role: 'assistant', content }, finish_reason: 'stop' }], usage: { prompt_tokens: 10, completion_tokens: 5 } });
    response.writeHead(200, { 'Content-Type': 'application/json', 'x-request-id': `resource-http-provider-${call.number}`, Connection: 'close' });
    await new Promise(done => response.end(payload, done)); call.finishedAt = new Date().toISOString(); call.responseId = `resource-http-response-${call.number}`;
    writeFileSync(join(evidence, `model-${call.number}-response.json`), payload, { flag: 'wx' });
  } catch (error) {
    modelErrors.push({ at: new Date().toISOString(), message: error.message });
    if (!response.headersSent) response.writeHead(500, { 'Content-Type': 'application/json', Connection: 'close' });
    if (!response.writableEnded) response.end(JSON.stringify({ error: { message: error.message } }));
  }
});

const web = createServer(async (request, response) => {
  try {
    const pathname = new URL(request.url, 'http://localhost').pathname;
    if (pathname.startsWith('/service/api/')) {
      const chunks = []; for await (const bytes of request) chunks.push(bytes);
      const upstream = await fetch(`${baseUrl}${request.url.slice('/service'.length)}`, { method: request.method,
        headers: { Authorization: request.headers.authorization || '', 'Content-Type': request.headers['content-type'] || 'application/json' },
        ...(!['GET', 'HEAD'].includes(request.method) ? { body: Buffer.concat(chunks) } : {}), signal: AbortSignal.timeout(15000) });
      response.writeHead(upstream.status, { 'Content-Type': upstream.headers.get('content-type') || 'application/json', 'Cache-Control': 'no-store' });
      response.end(Buffer.from(await upstream.arrayBuffer())); return;
    }
    if (pathname === '/workbench-config.json') { response.writeHead(200, { 'Content-Type': 'application/json', 'Cache-Control': 'no-store' }); response.end(JSON.stringify(inputs.runtimeConfig)); return; }
    const file = productionFiles.get(pathname); if (!file) { response.writeHead(404); response.end(); return; }
    response.writeHead(200, { 'Content-Type': { '.html': 'text/html', '.js': 'text/javascript', '.css': 'text/css', '.json': 'application/json' }[extname(file)] || 'application/octet-stream' }); response.end(readFileSync(file));
  } catch { if (!response.headersSent) response.writeHead(502); response.end(); }
});

async function refreshPanel(panel) {
  const read = page.waitForResponse(response => new URL(response.url()).pathname === '/service/api/resources' && response.status() === 200);
  await panel.getByRole('button', { name: '刷新资源快照', exact: true }).click();
  const snapshot = await (await read).json(); await expect(panel.getByText(/读取时快照/)).toBeVisible(); return snapshot;
}

async function openDetails(summary) {
  if (!await summary.evaluate(element => element.parentElement.open)) await summary.click();
}

try {
  phase = 'independent process probe'; mkdirSync(join(directory, 'probe-classes'));
  execFileSync(join(javaRoot, 'bin', windows ? 'javac.exe' : 'javac'), ['-encoding', 'UTF-8', '-d', join(directory, 'probe-classes'), join(root, 'tools/ProcessRecoveryProbe.java')], { encoding: 'utf8', windowsHide: true, timeout: 30000 });
  phase = 'production Jar startup';
  core = spawn(java, ['-Dfile.encoding=UTF-8', '-Djdk.virtualThreadScheduler.parallelism=2', '-Djdk.virtualThreadScheduler.maxPoolSize=2', `-Djdk.net.unixdomain.tmpdir=${inputs.coreUnixDomainTmpdir}`, '-jar', jar], {
    cwd: directory, windowsHide: true, stdio: ['ignore', 'pipe', 'pipe'], env: { ...process.env, WORKBENCH_CORE_URL: '', WORKBENCH_CORE_TOKEN: '', WORKBENCH_TOKEN: token, WORKBENCH_PORT: '0', WORKBENCH_DATA_DIR: join(directory, 'data'), WORKBENCH_SHARED_CAPACITY_DIR: join(directory, 'data', 'shared-model-capacity'), LOGGING_LEVEL_ROOT: 'INFO' } });
  lifecycle.pid = core.pid; core.once('error', error => { coreError = error; });
  core.once('exit', (code, signal) => { lifecycle.exit = { code, signal, at: new Date().toISOString() }; });
  core.once('close', (code, signal) => { lifecycle.close = { code, signal, at: new Date().toISOString() }; });
  for (const stream of [core.stdout, core.stderr]) stream.on('data', bytes => { coreLogs += bytes.toString('utf8'); });
  await until('原生产 JAR 启动', () => { if (coreError) throw coreError; if (lifecycle.exit) throw new Error('Original production Jar exited during startup'); const port = coreLogs.match(/Tomcat started on port (\d+)/)?.[1]; if (port) { baseUrl = `http://127.0.0.1:${port}`; return true; } });
  remember(probe('identity', core.pid));
  const health = await api('/health'); assert.equal(health.version, version); assert.equal(health.schemaVersion, 20); assert.equal(health.corePid, core.pid);
  assert.equal((await fetch(`${baseUrl}/api/resources?limit=50`, { signal: AbortSignal.timeout(5000) })).status, 401);
  await api('/resources?limit=0', undefined, 400); await api('/resources?limit=201', undefined, 400);
  const worker = await until('原独立 Worker 实际心跳', async () => (await api('/workers')).find(item => item.state === 'RUNNING' && item.heartbeatSource === 'CHILD_PIPE'));
  assert.equal(worker.deployment, 'LOCAL_PROCESS'); assert.notEqual(worker.pid, core.pid); assert.equal(worker.corePid, core.pid); remember(worker);
  assert.deepEqual(probe('identity', worker.pid), { pid: worker.pid, processStartedAt: worker.processStartedAt });
  save('original-processes.json', { health, worker, identities: Array.from(originalProcesses.values()) }); pass('Production Jar and its original independent Worker served authenticated bounded diagnostics');

  phase = 'real task setup'; await new Promise(done => model.listen(0, '127.0.0.1', done));
  const source = join(directory, '中文 空格 resource project'); mkdirSync(source);
  writeFileSync(join(source, '.gitattributes'), '* text eol=lf\n'); writeFileSync(join(source, 'original.txt'), 'original resource fixture\n');
  writeFileSync(join(source, 'verify.mjs'), "import assert from 'node:assert/strict'; import {readFileSync} from 'node:fs'; assert.equal(process.env.WORKBENCH_TOKEN, undefined); assert.equal(readFileSync('original.txt', 'utf8'), 'original resource fixture\\n'); console.log('original resource fixture verified');\n");
  const git = (...args) => execFileSync('git', ['-c', 'core.hooksPath=/dev/null', '-c', 'core.autocrlf=false', '-C', source, ...args], { encoding: 'utf8', windowsHide: true, timeout: 20000 });
  for (const args of [['init', '-b', 'main'], ['config', 'user.name', 'Resource HTTP fixture'], ['config', 'user.email', 'resource-http@example.invalid'], ['add', '.'], ['commit', '-m', 'Original resource fixture']]) git(...args);
  const originalSource = { head: git('rev-parse', 'HEAD').trim(), indexSha256: hash(readFileSync(join(source, '.git/index'))), fileSha256: hash(readFileSync(join(source, 'original.txt'))) };
  const project = await api('/projects', { path: source });
  const route = await api('/routes', { name: 'Actual resource HTTP fixture', engine: 'API', model: 'resource-http-fixture', baseUrl: `http://127.0.0.1:${model.address().port}/v1`, apiKey: 'public-local-resource-fixture-key', enabled: true });
  const createTask = (title, goal) => api('/tasks', { projectId: project.id, routeId: route.id, title, goal, mode: 'LEAD', collaboration: { enabled: false },
    contract: { scope: ['**'], acceptance: ['Preserve the original fixture source and every resource owner identity'], commands: ['node verify.mjs'] }, budget: { maxCalls: 12, reserveCalls: 4 } });
  first = await createTask('原资源持有根', 'RESOURCE_DIAGNOSTICS_HELD: inspect the original source and preserve it without file or tool mutations.'); tasks.push(first.id); await api(`/tasks/${first.id}/approve`, {});
  await until('原根模型请求在真实 HTTP 服务端持有', async () => {
    if (modelErrors.length) throw new Error(JSON.stringify(modelErrors));
    const snapshot = await api('/resources?limit=50'); originalHolder = snapshot.holders.items.find(item => item.owner.taskId === first.id && item.resources.model === 1);
    return originalHolder && modelCalls.length === 1 && modelCalls[0].heldAt && snapshot;
  });
  firstHeldFacts = await facts(first.id); const firstRun = assertSource(originalHolder.owner, firstHeldFacts);
  assert.equal(firstRun.stage, 'analysis'); assert.equal(firstHeldFacts.requests.length, 1); assert.equal(firstHeldFacts.task.budget.usedCalls, 1);
  const originalModelRequest = firstHeldFacts.requests[0], originalOperation = firstHeldFacts.operations.find(item => item.id === firstRun.operationId), originalWorkerLease = firstHeldFacts.leases.find(item => item.id === originalModelRequest.workerLeaseId);
  assert.equal(originalModelRequest.state, 'DISPATCHING'); assert.equal(originalModelRequest.agentRunId, firstRun.id); assert.equal(originalModelRequest.taskExecutionId, originalHolder.owner.taskExecutionId);
  assert.equal(originalModelRequest.inputDigest, modelCalls[0].inputDigest); assert.equal(originalModelRequest.inputBytes, modelCalls[0].inputBytes);
  assert.equal(originalOperation.state, 'DISPATCHED'); assert.equal(originalOperation.agentRunId, firstRun.id); assert.equal(originalOperation.workerLeaseId, originalWorkerLease.id);
  assert.equal(originalWorkerLease.state, 'ACTIVE'); assert.equal(originalWorkerLease.operationId, originalOperation.id); assert.equal(originalWorkerLease.taskExecutionId, originalHolder.owner.taskExecutionId);
  assert.equal(originalModelRequest.workerId, worker.id); assert.equal(originalModelRequest.executorPid, worker.pid); assert.equal(originalWorkerLease.workerId, worker.id);
  assert.equal(originalModelRequest.workerEpoch, worker.epoch); assert.equal(originalOperation.workerEpoch, worker.epoch); assert.equal(originalWorkerLease.epoch, worker.epoch);
  for (const record of [originalModelRequest, originalOperation, originalWorkerLease]) assert.equal(record.processStartedAt, worker.processStartedAt);
  const modelReservations = await readModelRequestLeaseSnapshot(api, first.id);
  assert.equal(modelReservations.reservations.total, 1);
  const originalReservation = modelReservations.reservations.items[0];
  assert.equal(originalReservation.modelRequestId, originalModelRequest.id); assert.equal(originalModelRequest.modelRequestLeaseId, originalHolder.leaseId);
  assert.deepEqual(originalReservation.remoteLease, originalHolder); originalLocalHolder = originalReservation.localProcessLease;
  assert.deepEqual(originalHolder.resources, { model: 1, [`route:${route.id}`]: 1 }); assert.deepEqual(originalLocalHolder.resources, { process: 1 });
  const originalPairSnapshot = await api('/resources?limit=50'); assertOriginalHolder(originalPairSnapshot);
  save('first-held.json', { snapshot: originalPairSnapshot, facts: firstHeldFacts, originalHolder, originalLocalHolder, modelReservations, actualHttp: modelCalls[0], source: originalSource });
  pass('Actual original HTTP bytes matched the root model request, run, attempt, operation and independent Worker lease');

  phase = 'real same-route wait'; second = await createTask('原资源排队根', 'RESOURCE_DIAGNOSTICS_QUEUED: preserve the original source; this task must wait for the occupied route.'); tasks.push(second.id); await api(`/tasks/${second.id}/approve`, {});
  const queuedSnapshot = await until('同路由原申请实际等待', async () => {
    const snapshot = await api('/resources?limit=50'), task = await api(`/tasks/${second.id}`);
    if (['FAILED', 'UNKNOWN', 'WAITING_INPUT', 'CANCELLED'].includes(task.state)) throw new Error(`Queued root became ${task.state}: ${task.error}`);
    pendingRequest = snapshot.waiters.items.find(item => item.owner.taskId === second.id);
    return task.state === 'WAITING_RESOURCE' && pendingRequest && snapshot;
  });
  assertOriginalHolder(queuedSnapshot); const secondWaitingFacts = await facts(second.id); const waitingRun = assertSource(pendingRequest.owner, secondWaitingFacts);
  assert.equal(waitingRun.calls, 0);
  const waitingExecutionId = secondWaitingFacts.task.taskExecutionId, waitingActionId = secondWaitingFacts.task.dispatchActionId;
  assert.equal(secondWaitingFacts.task.budget.usedCalls, 0); assert.equal(secondWaitingFacts.requests.length, 0); assert.equal(modelCalls.length, 1);
  assert.deepEqual(pendingRequest.resources, { model: 1, process: 1, [`route:${route.id}`]: 1 });
  const blocked = queuedSnapshot.blocked.items.find(item => item.requestId === pendingRequest.requestId);
  assert.ok(blocked); assert.deepEqual(blocked.owner, pendingRequest.owner); assert.deepEqual(blocked.missing, { [`route:${route.id}`]: 1 }); assert.equal(blocked.holderCount, 1); assert.deepEqual(blocked.holders, [originalHolder]);
  save('second-waiting.json', { snapshot: queuedSnapshot, first: await facts(first.id), second: secondWaitingFacts, actualHttp: modelCalls });
  pass('Same-route root waited on its original pending request and exact blocking lease without new HTTP or budget');

  phase = 'production browser diagnostics'; await new Promise(done => web.listen(0, '127.0.0.1', done));
  browser = await chromium.launch({ headless: true, ...(process.env.PLAYWRIGHT_CHANNEL ? { channel: process.env.PLAYWRIGHT_CHANNEL } : windows ? { channel: 'msedge' } : {}) });
  page = await browser.newPage({ viewport: { width: 1440, height: 1000 } }); page.on('pageerror', error => pageErrors.push(error.message));
  page.on('request', request => { const url = new URL(request.url()); if (url.pathname.startsWith('/service/api/')) browserRequests.push({ method: request.method(), path: url.pathname + url.search, authorized: request.headers().authorization === `Bearer ${token}` }); });
  page.on('response', response => { const path = new URL(response.url()).pathname; if (productionFiles.has(path)) productionResponses.push({ path, status: response.status() }); });
  await page.goto(`http://127.0.0.1:${web.address().port}`); await page.getByRole('button', { name: '连接设置', exact: true }).click();
  assert.equal(await page.getByLabel('本机核心地址', { exact: true }).inputValue(), '/service'); await page.getByLabel('访问令牌', { exact: true }).fill(token);
  await page.getByRole('button', { name: '连接并验证', exact: true }).click(); await page.getByRole('dialog').waitFor({ state: 'hidden' });
  await page.getByRole('button', { name: '本地核心已连接', exact: true }).waitFor(); await page.getByRole('button', { name: '资源与设置', exact: true }).click(); await page.getByRole('button', { name: '资源与运行状态', exact: true }).click();
  const panel = page.getByRole('region', { name: '资源持有与等待', exact: true }); await expect(panel.getByText(/读取时快照/)).toBeVisible();
  for (const width of [1440, 430]) {
    await page.setViewportSize({ width, height: 1000 }); const snapshot = await refreshPanel(panel); assertOriginalHolder(snapshot);
    assert.equal(snapshot.waiters.items[0].requestId, pendingRequest.requestId);
    const holders = panel.getByRole('region', { name: '已持有租约', exact: true }), waiters = panel.getByRole('region', { name: '待申请动作', exact: true });
    for (const grant of [originalHolder, originalLocalHolder]) {
      const originalCard = holders.locator('.resource-records > li').filter({ has: page.getByText(grant.leaseId, { exact: true }) });
      await expect(originalCard).toHaveCount(1); await expect(originalCard.getByText(grant.owner.agentRunId, { exact: true })).toBeVisible();
      await openDetails(originalCard.getByText('执行来源', { exact: true })); await expect(originalCard.getByText(grant.owner.taskExecutionId, { exact: true })).toBeVisible();
      await openDetails(originalCard.getByText('原租约与申请', { exact: true })); await expect(originalCard.getByText(grant.leaseId, { exact: true })).toBeVisible(); await expect(originalCard.getByText(grant.requestId, { exact: true })).toBeVisible();
    }
    await expect(waiters.getByText(pendingRequest.owner.agentRunId, { exact: true })).toBeVisible();
    await expect(waiters.getByText(`申请 ${pendingRequest.requestId}`, { exact: false })).toBeVisible();
    await expect(panel.getByRole('region', { name: '资源不足原因', exact: true }).getByText('待申请资源不足', { exact: true })).toBeVisible();
    assert.equal(await panel.getByRole('button').count(), 1); assert.equal(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth), true);
    const file = `resource-held-and-waiting-${width}.png`, path = join(evidence, file); await page.screenshot({ path, fullPage: true }); screenshots.push({ file, width, sha256: hash(readFileSync(path)) });
    save(`browser-snapshot-${width}.json`, snapshot);
  }
  assert.ok(browserRequests.every(request => request.method === 'GET'));
  assert.ok(browserRequests.filter(request => request.path.startsWith('/service/api/resources')).every(request => request.authorized)); assert.deepEqual(pageErrors, []);
  assert.ok(productionResponses.some(response => response.path === '/theme-init.js' && response.status === 200)); assert.ok(productionResponses.every(response => response.status === 200));
  pass('Production browser read the actual original holder and pending source at 1440 and 430 pixels without write controls');

  phase = 'cancel only the waiting root'; await api(`/tasks/${second.id}/cancel`, {});
  const secondCancelled = await until('原等待根取消和收尾完成', async () => {
    const current = await facts(second.id); if (current.task.state === 'UNKNOWN') throw new Error(current.task.error || 'Queued cancellation became UNKNOWN');
    const execution = current.executions.find(item => item.id === waitingExecutionId), action = current.actions.find(item => item.id === waitingActionId);
    return current.task.state === 'CANCELLED' && execution?.state === 'CANCELLED' && execution?.endedAt
      && action?.state === 'SETTLED' && action?.executionState === 'CANCELLED' && action?.endedAt
      && current.task.workspaceWrite?.state === 'RELEASED' && current.task.workspaceWrite?.protectionReleased === true && current;
  });
  const afterCancel = await until('原待申请清除而持有不变', async () => { const snapshot = await api('/resources?limit=50'); return snapshot.waiters.total === 0 && snapshot; });
  assertOriginalHolder(afterCancel); assert.equal(afterCancel.blocked.total, 0); assert.equal(secondCancelled.task.budget.usedCalls, 0); assert.equal(secondCancelled.requests.length, 0); assert.equal(modelCalls.length, 1);
  const firstStillHeld = await facts(first.id); assert.equal(firstStillHeld.requests[0].id, originalModelRequest.id); assert.equal(firstStillHeld.requests[0].state, 'DISPATCHING'); assert.equal(firstStillHeld.task.budget.usedCalls, 1);
  assert.equal(firstStillHeld.leases.find(item => item.id === originalWorkerLease.id)?.state, 'ACTIVE'); assert.equal(modelCalls[0].finishedAt, undefined);
  const cancelledUi = await refreshPanel(panel); assertOriginalHolder(cancelledUi); assert.equal(cancelledUi.waiters.total, 0);
  await expect(panel.getByText('本次快照没有待申请动作。', { exact: true })).toBeVisible(); await expect(panel.getByText(pendingRequest.owner.agentRunId, { exact: true })).toHaveCount(0);
  save('waiting-cancelled-holder-preserved.json', { snapshot: afterCancel, first: firstStillHeld, second: secondCancelled, actualHttp: modelCalls, browserSnapshot: cancelledUi });
  pass('Cancelling the waiting root removed only its pending request, with zero budget and the original held HTTP and lease intact');

  phase = 'release original HTTP and settle'; releaseHeld();
  const firstFinished = await until('原 HTTP 全阶段完成并保留根回执', async () => {
    const current = await facts(first.id); if (['FAILED', 'UNKNOWN', 'WAITING_INPUT', 'CANCELLED'].includes(current.task.state)) throw new Error(`${current.task.state}: ${current.task.error}`);
    const execution = current.executions.find(item => item.id === originalHolder.owner.taskExecutionId), action = current.actions.find(item => item.id === firstHeldFacts.task.dispatchActionId);
    return current.task.state === 'AWAITING_ACCEPTANCE' && execution?.state === 'SUCCEEDED' && execution?.endedAt
      && action?.state === 'SETTLED' && action?.executionState === 'SUCCEEDED' && action?.endedAt
      && current.task.workspaceWrite?.state === 'RELEASED' && current.task.workspaceWrite?.protectionReleased === true && current;
  }, 90000);
  assert.equal(firstFinished.task.budget.usedCalls, 3); assert.equal(firstFinished.task.verification.status, 'PASSED'); assert.equal(firstFinished.task.review.status, 'APPROVED');
  assert.deepEqual(modelCalls.map(call => call.stage), ['INVESTIGATE', 'IMPLEMENT', 'REVIEW']); assert.ok(modelCalls.every(call => call.goal === 'held' && call.finishedAt));
  assert.equal(firstFinished.task.taskExecutionId, originalHolder.owner.taskExecutionId); assert.equal(firstFinished.requests.length, 3);
  for (const call of modelCalls) {
    const receipt = firstFinished.requests.find(item => item.inputDigest === call.inputDigest); assert.ok(receipt); assert.equal(receipt.state, 'SUCCEEDED');
    assert.equal(receipt.responseId, call.responseId); assert.equal(receipt.providerRequestId, `resource-http-provider-${call.number}`); assert.equal(receipt.taskExecutionId, originalHolder.owner.taskExecutionId);
  }
  assert.equal(firstFinished.requests.find(item => item.id === originalModelRequest.id)?.state, 'SUCCEEDED');
  assert.equal(firstFinished.operations.find(item => item.id === originalOperation.id)?.state, 'ACKNOWLEDGED');
  const returnedWorkerLease = firstFinished.leases.find(item => item.id === originalWorkerLease.id);
  assert.equal(returnedWorkerLease?.state, 'RELEASED'); assert.equal(returnedWorkerLease?.stopState, 'CONFIRMED'); assert.equal(returnedWorkerLease?.receiptState, 'ACKNOWLEDGED');
  const settled = await until('本机容量及动态资源键实际归零', async () => {
    const snapshot = await api('/resources?limit=50'); return snapshot.holders.total === 0 && snapshot.waiters.total === 0 && snapshot.dependencyWaits.total === 0 && snapshot;
  });
  assert.deepEqual(settled.used, {}); assert.deepEqual(Object.keys(settled.capacities).sort(), ['model', 'process', 'tool']); assert.equal(settled.blocked.total, 0); assert.equal(settled.rejectedCycles.total, 0);
  const finalUi = await refreshPanel(panel); assert.deepEqual(finalUi.used, {}); await expect(panel.getByText('本次快照没有已登记的持有租约。', { exact: true })).toBeVisible();
  assert.equal(git('rev-parse', 'HEAD').trim(), originalSource.head); assert.equal(hash(readFileSync(join(source, '.git/index'))), originalSource.indexSha256); assert.equal(hash(readFileSync(join(source, 'original.txt'))), originalSource.fileSha256);
  assert.deepEqual(modelErrors, []); assert.deepEqual(pageErrors, []); assert.ok(browserRequests.every(request => request.method === 'GET'));
  assert.ok(browserRequests.filter(request => request.path.startsWith('/service/api/resources')).every(request => request.authorized));
  const recovery = await api('/process-recovery'); for (const session of recovery.sessions) { remember(session); for (const process of session.recordedProcesses || []) remember(process); }
  save('original-completed-and-cleared.json', { first: firstFinished, second: await facts(second.id), snapshot: settled, browserSnapshot: finalUi, actualHttp: modelCalls, processRecovery: recovery });
  pass('The original HTTP request completed once; verification and review settled, and all local capacity and dynamic keys cleared');
  result = { firstTaskId: first.id, queuedTaskId: second.id, originalTaskExecutionId: originalHolder.owner.taskExecutionId, originalAgentRunId: originalHolder.owner.agentRunId,
    originalOperationId: originalOperation.id, operationIdAtResourceAcquire: originalHolder.owner.operationId,
    operationSourceRule: 'API grants retain the original acquisition owner; an originally empty operationId is never backfilled',
    originalModelRequestId: originalModelRequest.id, originalWorkerLeaseId: originalWorkerLease.id, originalResourceLeaseId: originalHolder.leaseId,
    originalLocalProcessLeaseId: originalLocalHolder.leaseId, originalResourceRequestId: originalHolder.requestId, cancelledPendingRequestId: pendingRequest.requestId, originalWorkerId: worker.id, originalWorkerPid: worker.pid,
    heldBudget: 1, cancelledBudget: 0, completedBudget: 3, automaticReplay: false, originalSourceUnchanged: true, humanAcceptance: 'AWAITING_ACCEPTANCE', screenshots };
} catch (error) {
  failure = error;
  const original = { at: new Date().toISOString(), phase, error: { name: error.name, message: error.message, stack: error.stack }, checks, actualHttp: modelCalls, pageErrors, modelErrors };
  if (baseUrl && !lifecycle.exit) {
    try { original.resourcesBeforeCleanup = await api('/resources?limit=50'); } catch (readError) { original.resourceReadError = readError.message; }
    for (const task of [first, second].filter(Boolean)) { try { (original.tasksBeforeCleanup ||= []).push(await facts(task.id)); } catch (readError) { (original.readErrors ||= []).push({ taskId: task.id, message: readError.message }); } }
  }
  if (page && !page.isClosed()) { try { await page.screenshot({ path: join(evidence, 'browser-before-cleanup.png'), fullPage: true, mask: [page.getByLabel('访问令牌', { exact: true })] }); } catch {} }
  save('failure-before-cleanup.json', original); console.error(`${phase}: ${error.message.replaceAll(token, '[LOCAL_CORE_TOKEN_REDACTED]')}; original facts preserved at ${evidence}`);
} finally {
  releaseHeld();
  if (browser) { try { await browser.close(); } catch (error) { failure ||= error; } }
  if (baseUrl && !lifecycle.exit) {
    if (failure) for (const taskId of tasks) { try { const task = await api(`/tasks/${taskId}`); if (!['COMPLETED', 'AWAITING_ACCEPTANCE', 'CANCELLED', 'FAILED', 'WAITING_INPUT', 'UNKNOWN'].includes(task.state)) await api(`/tasks/${taskId}/cancel`, {}); } catch {} }
    try { await api('/shutdown', {}); } catch (error) { lifecycle.shutdownError = error.message; }
  }
  if (core && !coreError) {
    try { await until('原核心 exit 和 close 回执', () => lifecycle.exit && lifecycle.close, 30000); }
    catch (error) {
      lifecycle.forced = true; failure ||= error; core.kill('SIGKILL');
      await until('夹具核心强制退出回执', () => lifecycle.close, 5000).catch(() => {});
    }
    if (!lifecycle.close) { lifecycle.stopUnconfirmed = true; core.stdout.destroy(); core.stderr.destroy(); core.unref(); }
  }
  model.closeAllConnections(); if (model.listening) await new Promise(done => model.close(done));
  web.closeAllConnections(); if (web.listening) await new Promise(done => web.close(done));
  const processCleanup = [];
  for (const original of originalProcesses.values()) {
    try {
      let observed = probe('inspect', original.pid, original.processStartedAt);
      if (!observed.originalStopped) { lifecycle.forced = true; failure ||= new Error('An original fixture process remained alive after controlled shutdown'); observed = { beforeForcedStop: observed, ...probe('stop', original.pid, original.processStartedAt) }; }
      processCleanup.push(observed);
    } catch (error) { failure ||= error; processCleanup.push({ ...original, originalStopped: false, error: error.message }); }
  }
  save('original-process-stop.json', processCleanup); writeFileSync(join(evidence, 'core.log'), coreLogs.replaceAll(token, '[LOCAL_CORE_TOKEN_REDACTED]'), { flag: 'wx' });
  const jarUnchanged = existsSync(jar) && hash(readFileSync(jar)) === inputs.jarSha256;
  const webUnchanged = inputs.productionWeb.every(item => existsSync(join(webDist, item.file)) && hash(readFileSync(join(webDist, item.file))) === item.sha256);
  const sourcesUnchanged = inputs.sources.every(item => existsSync(item.path) && hash(readFileSync(item.path)) === item.sha256);
  const passed = Boolean(result) && !failure && jarUnchanged && webUnchanged && sourcesUnchanged && !lifecycle.forced && !lifecycle.stopUnconfirmed
    && lifecycle.exit?.code === 0 && lifecycle.close?.code === 0 && processCleanup.length >= 2 && processCleanup.every(item => item.originalStopped);
  const receipt = { status: passed ? 'passed' : 'failed', recordedAt: new Date().toISOString(), phase, directory, evidenceDirectory: evidence,
    ...result, inputs, jarUnchanged, webUnchanged, sourcesUnchanged, lifecycle, processCleanup, checks, actualHttp: modelCalls, modelErrors, pageErrors, browserRequests, productionResponses,
    error: failure ? { name: failure.name, message: failure.message, stack: failure.stack } : null };
  save('api-transcript.json', requests); save('receipt.json', receipt);
  if (passed && process.env.WORKBENCH_PRESERVE_QA !== '1') { mkdirSync(join(root, 'docs/qa'), { recursive: true }); writeFileSync(join(root, `docs/qa/resource-diagnostics-${process.platform}.json`), JSON.stringify(scrub(receipt), null, 2) + '\n'); }
  console.log(JSON.stringify(scrub({ directory, status: receipt.status, checks, receiptPath: join(evidence, 'receipt.json'), error: receipt.error }), null, 2)); if (!passed) process.exitCode = 1;
}
