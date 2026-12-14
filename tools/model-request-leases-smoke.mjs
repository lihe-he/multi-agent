import assert from 'node:assert/strict';
import { execFileSync, spawn } from 'node:child_process';
import { createHash, randomBytes } from 'node:crypto';
import { createServer } from 'node:http';
import { existsSync, mkdirSync, mkdtempSync, readFileSync, readdirSync, statSync, writeFileSync } from 'node:fs';
import { createRequire } from 'node:module';
import { dirname, extname, join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import { javaHome } from './java-runtime.mjs';
import { zipEntry } from './team-smoke-fixture.mjs';
import { modelRequestReconciliations, readModelRequestLeaseSnapshot } from './model-request-reconciliation-fixture.mjs';

const root = resolve(dirname(fileURLToPath(import.meta.url)), '..'), windows = process.platform === 'win32';
const modules = createRequire(join(root, 'web/package.json')), { chromium, expect } = modules('@playwright/test');
const version = JSON.parse(readFileSync(join(root, 'package.json'), 'utf8')).version;
const javaRoot = javaHome(root), java = join(javaRoot, 'bin', windows ? 'java.exe' : 'java');
const jar = join(root, `core/target/agent-workbench-core-${version}.jar`);
const webDist = resolve(root, process.env.WORKBENCH_MODEL_LEASES_WEB_DIST || 'web/dist');
if (!existsSync(jar) || !existsSync(join(webDist, 'index.html'))) throw new Error('请先构建当前核心 JAR 和生产 Web。');
mkdirSync(join(root, '.runtime'), { recursive: true });
const directory = mkdtempSync(join(root, '.runtime/model-request-leases-')), evidence = join(directory, 'reports'); mkdirSync(evidence);
const token = randomBytes(32).toString('hex'), cores = [], tasks = [], checks = [], transcript = [], modelCalls = [], fixtureErrors = [], pageErrors = [], screenshots = [], browserRequests = [], productionResponses = [];
const identities = new Map(), cleanup = [], hash = bytes => createHash('sha256').update(bytes).digest('hex');
const clone = value => JSON.parse(JSON.stringify(value));
const fixtureModels = Object.freeze({ a: 'model-leases-http-fixture-a', b: 'model-leases-http-fixture-b', c: 'model-leases-http-fixture-c' });
const modelForMarker = Object.freeze({ UNKNOWN_A: fixtureModels.a, UNKNOWN_B: fixtureModels.b, OTHER_ROUTE: fixtureModels.b,
  AFTER_RECONCILE: fixtureModels.a, SAME_ROUTE_WAITER: fixtureModels.a, MODEL_FULL_WAITER: fixtureModels.c });
const scrubText = value => value.replaceAll(token, '[LOCAL_SESSION_TOKEN_REDACTED]');
const scrub = value => JSON.parse(scrubText(JSON.stringify(value)));
const save = (name, value) => writeFileSync(join(evidence, name), JSON.stringify(scrub(value), null, 2) + '\n', { flag: 'wx' });
const wait = ms => new Promise(done => setTimeout(done, ms));
const pass = name => { checks.push({ name, status: 'passed', at: new Date().toISOString() }); console.log(`PASS ${name}`); };
const files = path => readdirSync(path, { recursive: true }).filter(file => statSync(join(path, file)).isFile()).sort();
const sourceFiles = [fileURLToPath(import.meta.url), ...['tools/java-runtime.mjs', 'tools/team-smoke-fixture.mjs', 'tools/model-request-reconciliation-fixture.mjs', 'tools/ProcessRecoveryProbe.java', 'package.json', 'core/pom.xml', 'web/package.json', 'web/package-lock.json', 'web/index.html', 'web/vite.config.ts', 'web/tsconfig.json'].map(file => join(root, file)),
  ...['core/src/main', 'web/src'].flatMap(path => files(join(root, path)).map(file => join(root, path, file)))];
const inputs = { version, platform: process.platform, jar, jarBytes: statSync(jar).size, jarSha256: hash(readFileSync(jar)), webDist,
  productionWeb: files(webDist).map(file => ({ file: file.replaceAll('\\', '/'), bytes: statSync(join(webDist, file)).size, sha256: hash(readFileSync(join(webDist, file))) })),
  sources: sourceFiles.map(path => ({ path, bytes: statSync(path).size, sha256: hash(readFileSync(path)) })),
  fixture: 'PRODUCTION_JAR_WORKER_LOCAL_MODEL_HTTP_AND_PRODUCTION_WEB', databaseMutation: false, controlledEntryPoint: false,
  runtimeConfig: { apiBaseUrl: '/service' }, browserVersion: modules('@playwright/test/package.json').version,
  coverage: { scope: 'SINGLE_DATA_DIR', providerStateProbed: false, billingProbed: false, localProcessRestored: false, completeExternalWaitGraph: false },
  apiBodyEvidence: 'EXACT_HTTP_ENTITIES_HASHED_BEFORE_JSON_PARSING; SAVED_TOKENS_REDACTED; AUTHORIZATION_NOT_SAVED',
  limitations: ['Local HTTP response loss does not prove that provider execution or billing stopped', 'Snapshots from separate endpoints are not one atomic store/RM/OS snapshot', 'Returned process history is bounded; it does not prove a complete original descendant tree', 'Legacy unresolved database admission is covered by core tests, not by mutation of this HTTP fixture database'] };
save('inputs.json', inputs);
for (const path of sourceFiles.slice(0, 5)) writeFileSync(join(evidence, `input-${path.split(/[\\/]/).at(-1)}`), readFileSync(path), { flag: 'wx' });
const productionFiles = new Map(inputs.productionWeb.map(item => [`/${item.file}`, join(webDist, item.file)])); productionFiles.set('/', join(webDist, 'index.html'));
let phase = 'inputs', baseUrl, current, browser, page, panel, modelPanel, failure, result, project;

async function until(name, action, timeout = 45000) {
  const deadline = Date.now() + timeout;
  while (Date.now() < deadline) { if (fixtureErrors.length) throw new Error(JSON.stringify(fixtureErrors)); const value = await action(); if (value) return value; await wait(150); }
  throw new Error(`${name} 未在有界期限内达到预期`);
}
async function api(path, body, expected = 200) {
  const method = body === undefined ? 'GET' : 'POST', started = Date.now(), requestText = body === undefined ? '' : JSON.stringify(body);
  let response, value, responseBytes;
  try {
    response = await fetch(`${baseUrl}/api${path}`, { method, headers: { Authorization: `Bearer ${token}`, 'Content-Type': 'application/json' },
      ...(body === undefined ? {} : { body: requestText }), signal: AbortSignal.timeout(15000) });
    responseBytes = Buffer.from(await response.arrayBuffer()); const text = responseBytes.toString('utf8'); try { value = JSON.parse(text); } catch { value = text; }
    assert.equal(response.status, expected, `${path}: HTTP ${response.status}: ${JSON.stringify(value).slice(0, 700)}`); return value;
  } finally {
    transcript.push({ at: new Date().toISOString(), coreNumber: current?.number, path, method, request: body, status: response?.status, expected, durationMs: Date.now() - started, response: value,
      requestWire: { bytes: Buffer.byteLength(requestText), sha256: hash(requestText), text: requestText },
      responseWire: responseBytes ? { bytes: responseBytes.length, sha256: hash(responseBytes), text: responseBytes.toString('utf8'), contentType: response.headers.get('content-type') } : null });
  }
}
async function facts(taskId) {
  const [task, executions, actions, runs, operations, workers, requests, leases] = await Promise.all([api(`/tasks/${taskId}`), api(`/tasks/${taskId}/task-executions?limit=100`), api(`/tasks/${taskId}/dispatch-actions?limit=100`), api(`/tasks/${taskId}/agent-runs?limit=100`), api(`/tasks/${taskId}/operations`), api(`/tasks/${taskId}/worker-leases?limit=100`), api(`/tasks/${taskId}/model-requests?limit=100`), readModelRequestLeaseSnapshot(api, taskId)]);
  for (const value of [executions, actions, runs, workers, requests]) assert.notEqual(value.hasMore, true);
  return { task, executions: executions.executions, actions: actions.actions, runs: runs.runs, operations, workerLeases: workers.leases, requests: requests.requests, leases };
}
function remember(value) {
  if (value?.pid > 0 && value.processStartedAt) identities.set(`${value.pid}@${value.processStartedAt}`, { pid: value.pid, processStartedAt: value.processStartedAt });
}
function probe(mode, identity) {
  return JSON.parse(execFileSync(java, ['-Dfile.encoding=UTF-8', '-cp', join(directory, 'probe-classes'), 'ProcessRecoveryProbe', mode, String(identity.pid), identity.processStartedAt || 'unused'], { encoding: 'utf8', windowsHide: true, timeout: 15000 }));
}
async function startCore() {
  const instance = { number: cores.length + 1, logs: '', startedAt: new Date().toISOString(), forced: false }; cores.push(instance); current = instance;
  instance.core = spawn(java, ['-Dfile.encoding=UTF-8', '-Djdk.virtualThreadScheduler.parallelism=2', '-Djdk.virtualThreadScheduler.maxPoolSize=2', `-Djdk.net.unixdomain.tmpdir=${windows ? directory : '.'}`, '-jar', jar], {
    cwd: directory, windowsHide: true, stdio: ['ignore', 'pipe', 'pipe'], env: { ...process.env, WORKBENCH_CORE_URL: '', WORKBENCH_CORE_TOKEN: '', WORKBENCH_TOKEN: token, WORKBENCH_PORT: '0', WORKBENCH_DATA_DIR: join(directory, 'data'), WORKBENCH_SHARED_CAPACITY_DIR: join(directory, 'data', 'shared-model-capacity'), LOGGING_LEVEL_ROOT: 'INFO' } });
  instance.core.once('error', error => { instance.error = error.message; });
  instance.core.once('exit', (code, signal) => { instance.exit = { code, signal, at: new Date().toISOString() }; });
  instance.core.once('close', (code, signal) => { instance.close = { code, signal, at: new Date().toISOString() }; });
  for (const stream of [instance.core.stdout, instance.core.stderr]) stream.on('data', bytes => { instance.logs += bytes.toString('utf8'); });
  await until(`生产核心 ${instance.number} 启动`, () => { if (instance.error || instance.exit) throw new Error(instance.error || `Core ${instance.number} exited during startup`); const port = instance.logs.match(/Tomcat started on port (\d+)/)?.[1]; if (port) { baseUrl = `http://127.0.0.1:${port}`; instance.baseUrl = baseUrl; return true; } });
  instance.identity = probe('identity', { pid: instance.core.pid }); remember(instance.identity);
  instance.health = await api('/health'); assert.equal(instance.health.version, version); assert.equal(instance.health.schemaVersion, 20); assert.equal(instance.health.corePid, instance.core.pid);
  instance.worker = await until('真实独立 Worker 心跳', async () => (await api('/workers')).find(worker => worker.state === 'RUNNING' && worker.corePid === instance.core.pid && worker.heartbeatSource === 'CHILD_PIPE'));
  assert.equal(instance.worker.deployment, 'LOCAL_PROCESS'); assert.notEqual(instance.worker.pid, instance.core.pid); remember(instance.worker);
  assert.deepEqual(probe('identity', instance.worker), { pid: instance.worker.pid, processStartedAt: instance.worker.processStartedAt });
  save(`core-${instance.number}-started.json`, { identity: instance.identity, worker: instance.worker, health: instance.health }); return instance;
}
async function stopCore(instance) {
  assert.equal(current, instance); instance.shutdownRequestedAt = new Date().toISOString();
  await api('/shutdown', {}); await until(`核心 ${instance.number} 自然 exit/close`, () => instance.exit && instance.close, 45000);
  assert.deepEqual([instance.exit.code, instance.exit.signal, instance.close.code, instance.close.signal], [0, null, 0, null]);
  const observed = probe('inspect', instance.identity); assert.equal(observed.originalStopped, true);
  save(`core-${instance.number}-natural-stop.json`, { identity: instance.identity, exit: instance.exit, close: instance.close, observed });
}

const model = createServer(async (request, response) => {
  let call;
  try {
    assert.equal(request.method, 'POST'); assert.equal(request.url, '/v1/chat/completions');
    const chunks = []; for await (const bytes of request) chunks.push(bytes); const raw = Buffer.concat(chunks), body = JSON.parse(raw.toString('utf8'));
    const prompt = body.messages.filter(message => ['system', 'user'].includes(message.role)).map(message => message.content).join('\n');
    const marker = prompt.match(/MODEL_LEASES_(UNKNOWN_A|UNKNOWN_B|OTHER_ROUTE|AFTER_RECONCILE|SAME_ROUTE_WAITER|MODEL_FULL_WAITER):/)?.[1]; assert.ok(marker);
    assert.equal(body.model, modelForMarker[marker], `The actual HTTP body must keep the model fixed for ${marker}`);
    assert.equal(marker.endsWith('_WAITER'), false, 'A cancelled capacity waiter must never send an HTTP model request');
    const stage = prompt.match(/阶段 kind=([A-Z_]+)/)?.[1];
    call = { number: modelCalls.length + 1, marker, model: body.model, stage, receivedAt: new Date().toISOString(), inputBytes: raw.length, inputDigest: hash(raw) }; modelCalls.push(call);
    writeFileSync(join(evidence, `model-${call.number}-request.json`), raw, { flag: 'wx' });
    if (marker.startsWith('UNKNOWN_')) {
      assert.equal(stage, 'INVESTIGATE'); assert.equal(modelCalls.filter(item => item.marker === marker).length, 1, 'An UNKNOWN request must never be replayed');
      call.disconnectedAt = new Date().toISOString(); call.responseBytes = 0; response.destroy(); return;
    }
    const content = stage === 'REVIEW' ? JSON.stringify({ approved: true, issues: [], summary: 'Original model request leases and fixed source retained.' }) : 'Original source retained without file or tool mutations.';
    const payload = JSON.stringify({ id: `model-leases-response-${call.number}`, model: body.model, choices: [{ message: { role: 'assistant', content }, finish_reason: 'stop' }], usage: { prompt_tokens: 10, completion_tokens: 5 } });
    response.writeHead(200, { 'Content-Type': 'application/json', 'x-request-id': `model-leases-provider-${call.number}`, Connection: 'close' });
    await new Promise(done => response.end(payload, done)); call.finishedAt = new Date().toISOString(); call.responseBytes = Buffer.byteLength(payload); call.responseDigest = hash(payload);
    writeFileSync(join(evidence, `model-${call.number}-response.json`), payload, { flag: 'wx' });
  } catch (error) {
    fixtureErrors.push({ at: new Date().toISOString(), callNumber: call?.number, message: error.message });
    if (!response.headersSent) response.writeHead(500, { 'Content-Type': 'application/json', Connection: 'close' });
    if (!response.destroyed && !response.writableEnded) response.end(JSON.stringify({ error: { message: error.message } }));
  }
});
const web = createServer(async (request, response) => {
  try {
    const pathname = new URL(request.url, 'http://localhost').pathname;
    if (pathname.startsWith('/service/api/')) {
      const chunks = []; for await (const bytes of request) chunks.push(bytes);
      const upstream = await fetch(`${baseUrl}${request.url.slice('/service'.length)}`, { method: request.method, headers: { Authorization: request.headers.authorization || '', 'Content-Type': request.headers['content-type'] || 'application/json' }, ...(!['GET', 'HEAD'].includes(request.method) ? { body: Buffer.concat(chunks) } : {}), signal: AbortSignal.timeout(15000) });
      response.writeHead(upstream.status, { 'Content-Type': upstream.headers.get('content-type') || 'application/json', 'Cache-Control': 'no-store' }); response.end(Buffer.from(await upstream.arrayBuffer())); return;
    }
    if (pathname === '/workbench-config.json') { response.writeHead(200, { 'Content-Type': 'application/json', 'Cache-Control': 'no-store' }); response.end(JSON.stringify(inputs.runtimeConfig)); return; }
    const file = productionFiles.get(pathname); if (!file) { response.writeHead(404); response.end(); return; }
    response.writeHead(200, { 'Content-Type': { '.html': 'text/html', '.js': 'text/javascript', '.css': 'text/css', '.json': 'application/json' }[extname(file)] || 'application/octet-stream' }); response.end(readFileSync(file));
  } catch { if (!response.headersSent) response.writeHead(502); response.end(); }
});

async function createTask(marker, routeId) {
  const task = await api('/tasks', { projectId: project.id, routeId, title: `模型预约 ${marker}`, goal: `MODEL_LEASES_${marker}: preserve original source, original request identity and known or unknown outcomes without retry.`, mode: 'LEAD', collaboration: { enabled: false },
    contract: { scope: ['**'], acceptance: ['Preserve original source and immutable request and resource identities'], commands: ['node verify.mjs'] }, budget: { maxCalls: 12, reserveCalls: 4 } });
  tasks.push(task.id); assert.equal(task.state, 'DRAFT'); return task;
}
async function reservations() {
  const snapshot = await api('/resources/model-request-leases?limit=50');
  assert.equal(snapshot.protocolVersion, 1); assert.equal(snapshot.scope, 'PERSISTED_API_MODEL_RESERVATIONS'); assert.equal(snapshot.taskId, '');
  assert.equal(snapshot.admission.blocked, false); assert.equal(snapshot.recovery.state, 'READY');
  assert.deepEqual(snapshot.coverage, { atomicWithResourceManager: false, atomicWithExternalWaits: false, osProcessesProbed: false, providerStateProbed: false, billingProbed: false, localProcessRestored: false, scope: 'SINGLE_DATA_DIR' });
  assert.equal(snapshot.issues.total, 0);
  for (const section of [snapshot.reservations, snapshot.issues]) { assert.equal(section.hasMore, false); assert.equal(section.total, section.items.length); assert.equal(section.returned, section.items.length); }
  return snapshot;
}
async function unknownTask(task, marker) {
  await until('响应丢失后的原任务 UNKNOWN 与本地租约收尾', async () => {
    const detail = await api(`/tasks/${task.id}`); if (detail.state !== 'UNKNOWN') return false;
    const leases = await readModelRequestLeaseSnapshot(api, task.id), original = leases.reservations.items[0];
    if (leases.reservations.total !== 1 || original.state !== 'UNKNOWN') return false;
    const rm = await api('/resources?limit=50'); return !rm.holders.items.some(item => item.leaseId === original.localProcessLease.leaseId);
  });
  const value = await facts(task.id), records = value.leases.reservations.items; assert.equal(records.length, 1); const original = records[0];
  assert.equal(original.state, 'UNKNOWN'); assert.equal(original.taskId, task.id); assert.equal(original.routeId, task.routeId);
  assert.equal(value.requests.length, 1); const request = value.requests[0], wire = modelCalls.find(item => item.marker === marker);
  assert.equal(request.state, 'UNKNOWN'); assert.equal(request.remoteOutcome, 'UNKNOWN'); assert.equal(request.modelRequestLeaseId, original.id); assert.equal(original.modelRequestId, request.id);
  assert.equal(request.inputDigest, wire.inputDigest); assert.equal(request.inputBytes, wire.inputBytes); assert.equal(wire.responseBytes, 0); assert.ok(wire.disconnectedAt);
  assert.equal(value.task.budget.usedCalls, 1); assert.equal(value.task.workspaceWrite.protectionReleased, false);
  const rm = await api('/resources?limit=50'); assert.deepEqual(rm.holders.items.find(item => item.leaseId === original.id), original.remoteLease);
  assert.equal(rm.holders.items.some(item => item.leaseId === original.localProcessLease.leaseId), false);
  const run = value.runs.find(item => item.id === original.agentRunId), operation = value.operations.find(item => item.id === original.source.operationId), worker = value.workerLeases.find(item => item.id === request.workerLeaseId);
  assert.ok(run && operation && worker); assert.equal(run.calls, 1); assert.equal(run.id, request.agentRunId); assert.equal(original.taskExecutionId, run.taskExecutionId);
  assert.equal(run.operationId, operation.id); assert.equal(operation.agentRunId, run.id);
  assert.equal(original.source.operationId, operation.id); assert.equal(original.source.workerLeaseId, worker.id); assert.equal(original.source.workerId, worker.workerId);
  assert.equal(original.source.workerEpoch, worker.epoch); assert.equal(original.source.executorPid, worker.executorPid); assert.equal(original.source.processStartedAt, worker.processStartedAt);
  assert.equal(original.remoteLease.owner.ownerId, `agent:${task.id}:${run.id}`); assert.deepEqual(original.remoteLease.resources, { model: 1, [`route:${task.routeId}`]: 1 });
  assert.deepEqual(original.localProcessLease.resources, { process: 1 }); assert.equal(original.remoteLease.requestId, original.localProcessLease.requestId);
  assert.deepEqual(original.remoteLease.owner, original.localProcessLease.owner); assert.equal(original.remoteLease.grantedAt, original.localProcessLease.grantedAt);
  assert.ok(original.localProcessLease.sequence < original.remoteLease.sequence); assert.notEqual(original.remoteLease.leaseId, original.localProcessLease.leaseId);
  return { facts: value, reservation: original, resources: rm, wire };
}
async function queuedTask(task, requiredMissing) {
  const rm = await until('整组模型申请实际等待', async () => { const snapshot = await api('/resources?limit=50'), detail = await api(`/tasks/${task.id}`), waiter = snapshot.waiters.items.find(item => item.owner.taskId === task.id); return detail.state === 'WAITING_RESOURCE' && waiter && snapshot; });
  const waiter = rm.waiters.items.find(item => item.owner.taskId === task.id), blocked = rm.blocked.items.find(item => item.requestId === waiter.requestId), value = await facts(task.id);
  assert.deepEqual(waiter.resources, { model: 1, process: 1, [`route:${task.routeId}`]: 1 }); assert.equal(rm.waiters.items.filter(item => item.owner.taskId === task.id).length, 1);
  assert.equal(rm.holders.items.some(item => item.owner.taskId === task.id), false); assert.equal(value.task.budget.usedCalls, 0); assert.equal(value.requests.length, 0); assert.ok(value.runs.every(item => item.calls === 0));
  assert.equal(value.leases.reservations.total, 0); assert.equal(blocked.missing[requiredMissing], 1); return { resources: rm, waiter, facts: value };
}
async function cancelWaiter(task) {
  await api(`/tasks/${task.id}/cancel`, {}); await until('等待者取消且原申请移除', async () => { const detail = await api(`/tasks/${task.id}`), rm = await api('/resources?limit=50'); return detail.state === 'CANCELLED' && !rm.waiters.items.some(item => item.owner.taskId === task.id) && detail; });
  const value = await facts(task.id); assert.equal(value.task.budget.usedCalls, 0); assert.equal(value.requests.length, 0); assert.equal(value.leases.reservations.total, 0); return value;
}
async function finishTask(task) {
  await until('正常任务验证审查与根收尾', async () => { const detail = await api(`/tasks/${task.id}`); if (['FAILED', 'UNKNOWN', 'WAITING_INPUT', 'CANCELLED'].includes(detail.state)) throw new Error(`${detail.state}: ${detail.error}`); return detail.state === 'AWAITING_ACCEPTANCE' && detail.workspaceWrite.protectionReleased && detail; }, 90000);
  const value = await facts(task.id); assert.equal(value.leases.reservations.total, 0); assert.equal(value.task.verification.status, 'PASSED'); assert.equal(value.task.review.status, 'APPROVED');
  assert.equal(value.requests.length, 3); assert.ok(value.requests.every(item => item.state === 'SUCCEEDED' && item.modelRequestLeaseId));
  const rm = await api('/resources?limit=50'); assert.equal(rm.holders.items.some(item => item.owner.taskId === task.id), false); return value;
}

async function openProductionPanel() {
  if (!web.listening) await new Promise(done => web.listen(0, '127.0.0.1', done));
  browser = await chromium.launch({ headless: true, ...(process.env.PLAYWRIGHT_CHANNEL ? { channel: process.env.PLAYWRIGHT_CHANNEL } : windows ? { channel: 'msedge' } : {}) });
  page = await browser.newPage({ viewport: { width: 1440, height: 1000 } }); page.on('pageerror', error => pageErrors.push(error.message));
  page.on('request', request => { const url = new URL(request.url()); if (url.pathname.startsWith('/service/api/')) browserRequests.push({ method: request.method(), path: url.pathname + url.search, body: request.method() === 'POST' ? request.postDataJSON() : null, authorized: request.headers().authorization === `Bearer ${token}` }); });
  page.on('response', response => { const path = new URL(response.url()).pathname; if (productionFiles.has(path)) productionResponses.push({ path, status: response.status() }); });
  await page.goto(`http://127.0.0.1:${web.address().port}`); await page.getByRole('button', { name: '连接设置', exact: true }).click();
  assert.equal(await page.getByLabel('本机核心地址', { exact: true }).inputValue(), '/service'); await page.getByLabel('访问令牌', { exact: true }).fill(token);
  await page.getByRole('button', { name: '连接并验证', exact: true }).click(); await page.getByRole('dialog').waitFor({ state: 'hidden' });
  await page.getByRole('button', { name: '本地核心已连接', exact: true }).waitFor(); await page.getByRole('button', { name: '资源与设置', exact: true }).click(); await page.getByRole('button', { name: '资源与运行状态', exact: true }).click();
  panel = page.getByRole('region', { name: '资源持有与等待', exact: true }); modelPanel = panel.getByRole('region', { name: '未决模型调用', exact: true });
}
async function openReservationDetails(card, title) {
  const details = card.locator('details').filter({ has: page.getByText(title, { exact: true }) });
  const summary = details.locator('summary');
  await expect(summary).toBeVisible();
  if (!await details.evaluate(element => element.open)) await summary.press('Enter');
  await expect(details).toHaveJSProperty('open', true);
  return details;
}
async function captureReservations(name, expectedRecords) {
  const refresh = panel.getByRole('button', { name: '刷新资源快照', exact: true });
  const ledger = modelPanel.getByText(/^模型账本组装时间/);
  const snapshotUrl = new URL('/service/api/resources/model-request-leases?limit=50', page.url()).href;
  await expect(ledger).toBeVisible();
  await expect(refresh).toBeEnabled();
  for (const width of [1440, 430]) {
    await page.setViewportSize({ width, height: 1000 });
    const [response] = await Promise.all([
      page.waitForResponse(value => value.url() === snapshotUrl && value.request().method() === 'GET'),
      refresh.click(),
    ]);
    assert.equal(response.status(), 200);
    const snapshot = await response.json();
    assert.equal(snapshot.reservations.hasMore, false);
    assert.equal(snapshot.reservations.total, expectedRecords.length);
    assert.deepEqual(snapshot.reservations.items.map(item => item.id).sort(), expectedRecords.map(item => item.id).sort());
    await expect(refresh).toBeEnabled();
    await expect(ledger).toContainText(snapshot.coreSessionId);
    await expect(modelPanel).toBeVisible(); const section = modelPanel.getByRole('region', { name: '未释放模型预约', exact: true });
    for (const original of expectedRecords) {
      assert.deepEqual(snapshot.reservations.items.find(item => item.id === original.id), original);
      const card = section.locator('li').filter({ has: page.locator('dd').filter({ hasText: new RegExp(`^${original.id}$`) }) });
      await expect(card).toHaveCount(1); await expect(card.getByText(original.modelRequestId, { exact: true })).toBeVisible();
      const source = await openReservationDetails(card, '执行来源');
      await expect(source.getByText(original.taskExecutionId, { exact: true })).toBeVisible();
      const remote = await openReservationDetails(card, '原模型与路由授予');
      await expect(remote.getByText(original.remoteLease.leaseId, { exact: true })).toBeVisible();
      await expect(remote.getByText(original.remoteLease.requestId, { exact: true })).toBeVisible();
      const local = await openReservationDetails(card, '历史本地进程授予');
      await expect(local.getByText(original.localProcessLease.requestId, { exact: true })).toBeVisible();
      await expect(card.getByText(original.remoteLease.requestId, { exact: true })).toHaveCount(2);
      await expect(card.getByText(original.localProcessLease.leaseId, { exact: true })).toBeVisible();
    }
    assert.equal(await modelPanel.getByRole('button').count(), 0); assert.equal(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth), true);
    const file = `${name}-${width}.png`; await page.screenshot({ path: join(evidence, file), fullPage: true }); screenshots.push({ file, width, coreNumber: current.number, sha256: hash(readFileSync(join(evidence, file))) }); save(`${name}-${width}.json`, snapshot);
  }
}
async function checkOriginalProcesses(firstCore) {
  const initial = await api('/process-recovery'), processChecks = [];
  for (const session of initial.sessions) {
    assert.equal(session.ownerCorePid, firstCore.identity.pid); remember(session);
    const before = await api(`/process-recovery/${session.id}`); let stopped = before;
    if (!before.observedProcessesStopped) { await api(`/process-recovery/${session.id}/stop`, {}); stopped = await until('原记录进程停止', async () => { const value = await api(`/process-recovery/${session.id}`); return value.observedProcessesStopped && value; }); }
    const independent = [];
    for (const identity of stopped.recordedProcesses || []) if (identity.pid > 0 && identity.processStartedAt) { remember(identity); const value = probe('inspect', identity); assert.equal(value.originalStopped, true); independent.push(value); }
    const reconciled = await api(`/process-recovery/${session.id}/reconcile`, { processesStopped: true, coverageChecked: true,
      note: `Dedicated core ${firstCore.identity.pid} exited naturally. Its original Worker and returned PID/birth identities were independently checked; bounded process history is not a complete descendant proof. Local HTTP closure does not establish provider execution or billing cessation.` });
    processChecks.push({ before, stopped, independent, reconciled });
  }
  assert.equal(probe('inspect', firstCore.worker).originalStopped, true);
  const workerSession = await api(`/process-recovery/${firstCore.worker.processSessionId}`); assert.equal(workerSession.pid, firstCore.worker.pid); assert.equal(workerSession.processStartedAt, firstCore.worker.processStartedAt); assert.equal(workerSession.observedProcessesStopped, true);
  return { pendingSessions: initial.sessions.length, pendingHistoryTruncated: initial.hasMore === true, processChecks, originalWorkerSession: workerSession, independentCoverage: 'RETURNED_RECORDED_IDENTITIES_ONLY' };
}
function unchangedUnknown(original, next) {
  assert.deepEqual(next.requests, original.requests); assert.deepEqual(next.task.budget, original.task.budget);
  assert.equal(next.task.state, 'UNKNOWN'); assert.equal(next.task.workspaceWrite.protectionReleased, false);
  assert.equal(next.requests[0].usage.cost, 'UNKNOWN'); assert.equal(next.requests[0].state, 'UNKNOWN');
}
async function exportTask(task, filename) {
  const response = await fetch(`${baseUrl}/api/tasks/${task.id}/export`, { headers: { Authorization: `Bearer ${token}` }, signal: AbortSignal.timeout(15000) }); assert.equal(response.status, 200);
  const bytes = Buffer.from(await response.arrayBuffer()); writeFileSync(join(evidence, filename), bytes, { flag: 'wx' });
  return { file: filename, bytes: bytes.length, sha256: hash(bytes), modelRequestLeases: JSON.parse(zipEntry(bytes, 'model-request-leases.json').toString('utf8')),
    modelRequests: JSON.parse(zipEntry(bytes, 'model-requests.json').toString('utf8')) };
}

try {
  phase = 'independent PID and birth probe'; mkdirSync(join(directory, 'probe-classes'));
  execFileSync(join(javaRoot, 'bin', windows ? 'javac.exe' : 'javac'), ['-encoding', 'UTF-8', '-d', join(directory, 'probe-classes'), join(root, 'tools/ProcessRecoveryProbe.java')], { encoding: 'utf8', windowsHide: true, timeout: 30000 });
  save('process-probe-classes.json', files(join(directory, 'probe-classes')).map(file => ({ file, sha256: hash(readFileSync(join(directory, 'probe-classes', file))) })));
  await new Promise(done => model.listen(0, '127.0.0.1', done)); const firstCore = await startCore();
  const source = join(directory, '中文 空格 model leases project'); mkdirSync(source);
  writeFileSync(join(source, '.gitattributes'), '* text eol=lf\n'); writeFileSync(join(source, 'original.txt'), 'original model leases fixture\n');
  writeFileSync(join(source, 'verify.mjs'), "import assert from 'node:assert/strict'; import {readFileSync} from 'node:fs'; assert.equal(process.env.WORKBENCH_TOKEN, undefined); assert.equal(readFileSync('original.txt','utf8'), 'original model leases fixture\\n'); console.log('original model leases verified');\n");
  const git = (...args) => execFileSync('git', ['-c', 'core.hooksPath=/dev/null', '-c', 'core.autocrlf=false', '-C', source, ...args], { encoding: 'utf8', windowsHide: true, timeout: 20000 });
  for (const args of [['init', '-b', 'main'], ['config', 'user.name', 'Model leases HTTP fixture'], ['config', 'user.email', 'model-leases@example.invalid'], ['add', '.'], ['commit', '-m', 'Original model leases fixture']]) git(...args);
  const sourceBefore = { head: git('rev-parse', 'HEAD').trim(), indexSha256: hash(readFileSync(join(source, '.git/index'))), originalSha256: hash(readFileSync(join(source, 'original.txt'))) };
  project = await api('/projects', { path: source });
  const routeBody = { engine: 'API', baseUrl: `http://127.0.0.1:${model.address().port}/v1`, apiKey: 'public-local-model-leases-fixture-key', enabled: true };
  const routeA = await api('/routes', { ...routeBody, model: fixtureModels.a, name: 'Original model lease route A' }), routeB = await api('/routes', { ...routeBody, model: fixtureModels.b, name: 'Original model lease route B' }), routeC = await api('/routes', { ...routeBody, model: fixtureModels.c, name: 'Original model lease route C' });
  assert.deepEqual([routeA.model, routeB.model, routeC.model], [fixtureModels.a, fixtureModels.b, fixtureModels.c]);
  assert.equal(new Set([routeA.model, routeB.model, routeC.model]).size, 3);
  const taskA = await createTask('UNKNOWN_A', routeA.id), taskB = await createTask('UNKNOWN_B', routeB.id), other = await createTask('OTHER_ROUTE', routeB.id), same = await createTask('SAME_ROUTE_WAITER', routeA.id), full = await createTask('MODEL_FULL_WAITER', routeC.id), after = await createTask('AFTER_RECONCILE', routeA.id);
  save('original-tasks-routes-and-source.json', { sourceBefore, project, routes: [routeA, routeB, routeC], tasks: [taskA, taskB, other, same, full, after] });

  phase = 'authenticated bounded read-only endpoints';
  const unauthenticated = await fetch(`${baseUrl}/api/resources/model-request-leases?limit=50`, { signal: AbortSignal.timeout(5000) }); assert.equal(unauthenticated.status, 401);
  const origin = await fetch(`${baseUrl}/api/resources/model-request-leases?limit=50`, { headers: { Authorization: `Bearer ${token}`, Origin: 'https://external.example.invalid' }, signal: AbortSignal.timeout(5000) }); assert.equal(origin.status, 403);
  await api('/resources/model-request-leases?limit=0', undefined, 400); await api('/resources/model-request-leases?limit=201', undefined, 400); await api('/resources/model-request-leases?limit=1.5', undefined, 400);
  const noStore = await fetch(`${baseUrl}/api/resources/model-request-leases?limit=50`, { headers: { Authorization: `Bearer ${token}` }, signal: AbortSignal.timeout(5000) }); assert.equal(noStore.status, 200); assert.equal(noStore.headers.get('cache-control'), 'no-store');
  assert.equal((await reservations()).reservations.total, 0); pass('Production Jar and original independent Worker served authenticated bounded persisted reservation diagnostics');

  phase = 'first actual UNKNOWN and independent route'; await api(`/tasks/${taskA.id}/approve`, {}); const originalA = await unknownTask(taskA, 'UNKNOWN_A');
  assert.equal(originalA.resources.used.model, 1); assert.equal(originalA.resources.used.process || 0, 0); assert.equal(originalA.resources.used[`route:${routeA.id}`], 1);
  await api(`/tasks/${other.id}/approve`, {}); const otherFinished = await finishTask(other), normalExport = await exportTask(other, 'other-route-success.zip');
  assert.equal(normalExport.modelRequestLeases.length, 3); assert.ok(normalExport.modelRequestLeases.every(item => item.state === 'RELEASED'));
  assert.deepEqual((await readModelRequestLeaseSnapshot(api, taskA.id)).reservations.items, [originalA.reservation]);
  save('first-unknown-and-other-route-complete.json', { originalA, otherFinished, normalExport, global: await reservations() });
  pass('A fully received request with no response retained its original remote lease and budget; another route completed and released all three normal request pairs');

  phase = 'same-route real aggregate waiter'; await api(`/tasks/${same.id}/approve`, {}); const sameWaiting = await queuedTask(same, `route:${routeA.id}`), sameCancelled = await cancelWaiter(same);
  assert.deepEqual((await readModelRequestLeaseSnapshot(api, taskA.id)).reservations.items, [originalA.reservation]); save('same-route-wait-and-cancel.json', { waiting: sameWaiting, cancelled: sameCancelled, original: await facts(taskA.id) });
  pass('The same route waited as one full aggregate without partial grants or model budget; cancellation removed only its own request');

  phase = 'second UNKNOWN and model-full waiter'; await api(`/tasks/${taskB.id}/approve`, {}); const originalB = await unknownTask(taskB, 'UNKNOWN_B');
  await api(`/tasks/${full.id}/approve`, {}); const fullWaiting = await queuedTask(full, 'model'); assert.equal(fullWaiting.resources.used.model, 2); assert.equal(fullWaiting.resources.used.process || 0, 0);
  assert.equal(fullWaiting.resources.used[`route:${routeC.id}`] || 0, 0); const fullCancelled = await cancelWaiter(full);
  const beforeRestart = await reservations(); assert.deepEqual(beforeRestart.reservations.items.map(item => item.id).sort(), [originalA.reservation.id, originalB.reservation.id].sort());
  save('two-unknowns-and-global-model-wait.json', { originalA, originalB, waiting: fullWaiting, cancelled: fullCancelled, snapshot: beforeRestart });
  pass('Two original UNKNOWN requests occupied the global model limit; a free third route still waited atomically and cancelled without HTTP or budget');

  phase = 'production reservation diagnostics'; await openProductionPanel(); await captureReservations('original-unknowns', [originalA.reservation, originalB.reservation]);
  assert.ok(browserRequests.every(item => item.method === 'GET')); save('diagnostic-browser-reads-before-actions.json', browserRequests);
  pass('The production resource page read both immutable request and paired grant sources at 1440 and 430 pixels with no release controls');
  await browser.close(); browser = undefined;

  phase = 'natural shutdown and exact remote recovery'; await stopCore(firstCore); const secondCore = await startCore(), processEvidence = await checkOriginalProcesses(firstCore);
  const restoredA = await facts(taskA.id), restoredB = await facts(taskB.id); unchangedUnknown(originalA.facts, restoredA); unchangedUnknown(originalB.facts, restoredB);
  assert.deepEqual(restoredA.leases.reservations.items, [originalA.reservation]); assert.deepEqual(restoredB.leases.reservations.items, [originalB.reservation]);
  const restoredRm = await api('/resources?limit=50'); assert.equal(restoredRm.used.model, 2); assert.equal(restoredRm.used.process || 0, 0);
  for (const original of [originalA.reservation, originalB.reservation]) { assert.deepEqual(restoredRm.holders.items.find(item => item.leaseId === original.id), original.remoteLease); assert.equal(restoredRm.holders.items.some(item => item.leaseId === original.localProcessLease.leaseId), false); }
  assert.equal(modelCalls.filter(item => item.marker.startsWith('UNKNOWN_')).length, 2); save('natural-restart-exact-original-remote-restoration.json', { originalA, originalB, restoredA, restoredB, resources: restoredRm, processEvidence });
  pass('The identical DATA_DIR restored exact remote identities and original UNKNOWN facts after natural shutdown, without local process leases or old HTTP replay');

  phase = 'exact original-task reconciliation validation';
  const note = 'Dedicated local server recorded the complete original request and intentionally returned no response. Original core and Worker PID/birth identities stopped; source and effect scope were checked. This records the local fixture check, not provider execution or billing cessation.';
  const entriesA = await modelRequestReconciliations(api, taskA.id, note), entriesB = await modelRequestReconciliations(api, taskB.id, note), bodyA = { processesStopped: true, sideEffectsChecked: true, note, modelRequestReconciliations: entriesA };
  assert.equal(entriesA.length, 1); assert.equal(entriesB.length, 1);
  const beforeInvalid = { a: await facts(taskA.id), b: await facts(taskB.id), resources: await api('/resources?limit=50') };
  const invalidBodies = [
    { ...bodyA, modelRequestReconciliations: [] },
    { ...bodyA, modelRequestReconciliations: [...entriesA, ...entriesA] },
    { ...bodyA, modelRequestReconciliations: entriesB },
    { ...bodyA, modelRequestReconciliations: entriesA.map(item => ({ ...item, expectedVersion: item.expectedVersion + 1 })) },
    { ...bodyA, modelRequestReconciliations: entriesA.map(item => ({ ...item, modelRequestId: entriesB[0].modelRequestId })) },
  ];
  for (const body of invalidBodies) {
    await api(`/tasks/${taskA.id}/reconcile`, body, 409);
    const actual = { a: await facts(taskA.id), b: await facts(taskB.id), resources: await api('/resources?limit=50') };
    assert.deepEqual(actual.a.task, beforeInvalid.a.task); assert.deepEqual(actual.b.task, beforeInvalid.b.task);
    assert.deepEqual(actual.a.operations, beforeInvalid.a.operations); assert.deepEqual(actual.b.operations, beforeInvalid.b.operations);
    assert.deepEqual(actual.a.requests, beforeInvalid.a.requests); assert.deepEqual(actual.b.requests, beforeInvalid.b.requests);
    assert.deepEqual(actual.a.leases.reservations.items, beforeInvalid.a.leases.reservations.items); assert.deepEqual(actual.b.leases.reservations.items, beforeInvalid.b.leases.reservations.items);
    assert.deepEqual(actual.resources.holders.items, beforeInvalid.resources.holders.items);
  }
  save('invalid-reconciliation-set-preserves-all-original-facts.json', { invalidBodies, before: beforeInvalid, afterA: await facts(taskA.id), afterB: await facts(taskB.id) });
  pass('Missing, duplicate, cross-task, stale-version and mismatched request confirmations were rejected before changing original effects, writers, requests or remote capacity');

  phase = 'production original-task explicit reconciliation'; await openProductionPanel(); await captureReservations('restored-unknowns', [originalA.reservation, originalB.reservation]);
  await page.getByRole('button', { name: '研发任务', exact: true }).click(); await page.getByRole('button').filter({ has: page.getByText(taskA.title, { exact: true }) }).click();
  await page.getByRole('button', { name: '核对未知操作', exact: true }).click(); const dialog = page.getByRole('dialog', { name: '核对结果未知的操作', exact: true });
  await expect(dialog.getByText(originalA.reservation.modelRequestId, { exact: true })).toBeVisible();
  const requestConfirmation = `我已逐项核对原模型请求 ${originalA.reservation.modelRequestId}、租约 ${originalA.reservation.id}、版本 ${originalA.reservation.version}`;
  await dialog.getByRole('checkbox', { name: requestConfirmation, exact: false }).check(); await dialog.getByLabel(`请求核对依据 · ${originalA.reservation.id}`, { exact: true }).fill(note);
  await dialog.getByRole('checkbox', { name: '我已确认相关执行与子进程停止', exact: false }).check(); await dialog.getByRole('checkbox', { name: '我已核对未确认操作的实际副作用', exact: false }).check(); await dialog.getByLabel('核对依据', { exact: true }).fill(note);
  const readyFile = 'actual-original-task-confirmation-430.png'; assert.equal(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth), true); await page.screenshot({ path: join(evidence, readyFile), fullPage: true }); screenshots.push({ file: readyFile, width: 430, coreNumber: current.number, sha256: hash(readFileSync(join(evidence, readyFile))) });
  const reconciliationResponse = page.waitForResponse(response => new URL(response.url()).pathname === `/service/api/tasks/${taskA.id}/reconcile` && response.request().method() === 'POST');
  await dialog.getByRole('button', { name: '记录人工核对', exact: true }).click(); const uiResponse = await reconciliationResponse; assert.equal(uiResponse.status(), 200); assert.deepEqual(uiResponse.request().postDataJSON(), bodyA); await expect(dialog).toBeHidden();
  const reconciledA = await facts(taskA.id), stillB = await facts(taskB.id); assert.equal(reconciledA.task.state, 'PAUSED'); assert.equal(reconciledA.task.workspaceWrite.protectionReleased, true); assert.equal(reconciledA.leases.reservations.total, 0);
  assert.deepEqual(reconciledA.requests, originalA.facts.requests); assert.deepEqual(reconciledA.task.budget, originalA.facts.task.budget); assert.deepEqual(stillB.leases.reservations.items, [originalB.reservation]); unchangedUnknown(originalB.facts, stillB);
  const remainingRm = await api('/resources?limit=50'); assert.equal(remainingRm.used.model, 1); assert.deepEqual(remainingRm.holders.items.find(item => item.leaseId === originalB.reservation.id), originalB.reservation.remoteLease); assert.equal(remainingRm.holders.items.some(item => item.leaseId === originalA.reservation.id), false);
  save('production-dialog-exact-original-reconciliation.json', { expectedBody: bodyA, browserActions: browserRequests.filter(item => item.method !== 'GET'), reconciledA, stillB, resources: remainingRm });
  pass('The actual production task dialog loaded and explicitly confirmed its exact original request, lease and version; only that task released while the other UNKNOWN remained held');

  phase = 'new request after explicit release and complete history'; await api(`/tasks/${after.id}/approve`, {}); const afterFinished = await finishTask(after), reconciledExport = await exportTask(taskA, 'original-unknown-reconciled.zip');
  assert.equal(reconciledExport.modelRequestLeases.length, 1); const history = reconciledExport.modelRequestLeases[0]; assert.equal(history.id, originalA.reservation.id); assert.equal(history.modelRequestId, originalA.reservation.modelRequestId); assert.equal(history.state, 'RELEASED');
  assert.deepEqual(history.remoteLease, originalA.reservation.remoteLease); assert.deepEqual(history.localProcessLease, originalA.reservation.localProcessLease); assert.deepEqual(history.source, originalA.reservation.source); assert.deepEqual(reconciledExport.modelRequests, reconciledA.requests);
  assert.equal(modelCalls.filter(item => item.marker === 'UNKNOWN_A').length, 1); assert.equal(modelCalls.filter(item => item.marker === 'AFTER_RECONCILE').length, 3);
  await api(`/tasks/${taskB.id}/reconcile`, { processesStopped: true, sideEffectsChecked: true, note, modelRequestReconciliations: await modelRequestReconciliations(api, taskB.id, note) });
  assert.equal((await reservations()).reservations.total, 0); const finalResources = await api('/resources?limit=50'); assert.equal(finalResources.holders.total, 0); assert.equal(finalResources.waiters.total, 0);
  save('new-requests-and-immutable-released-history.json', { afterFinished, reconciledExport, finalResources, originalB: await facts(taskB.id) });
  pass('A new task used the explicitly released capacity once; ZIP retained original paired grants and released history, with original UNKNOWN, budget and unknown cost unchanged');

  phase = 'final source and natural lifecycle'; assert.equal(git('rev-parse', 'HEAD').trim(), sourceBefore.head); assert.equal(hash(readFileSync(join(source, '.git/index'))), sourceBefore.indexSha256); assert.equal(hash(readFileSync(join(source, 'original.txt'))), sourceBefore.originalSha256); assert.equal(git('status', '--porcelain'), '');
  assert.deepEqual(pageErrors, []); assert.deepEqual(fixtureErrors, []);
  assert.ok(browserRequests.filter(item => item.path.startsWith('/service/api/resources') || item.path.includes('/model-request-leases') || item.method === 'POST').every(item => item.authorized));
  assert.equal(browserRequests.filter(item => item.method !== 'GET').length, 1); assert.equal(browserRequests.find(item => item.method === 'POST').path, `/service/api/tasks/${taskA.id}/reconcile`);
  assert.ok(productionResponses.some(item => item.path === '/theme-init.js' && item.status === 200)); assert.ok(productionResponses.every(item => item.status === 200));
  await browser.close(); browser = undefined; await stopCore(secondCore);
  result = { originalSourceUnchanged: true, sourceBefore, taskIds: { unknownA: taskA.id, unknownB: taskB.id, other: other.id, sameWaiter: same.id, modelFullWaiter: full.id, after: after.id }, originalRemoteLeaseIds: [originalA.reservation.id, originalB.reservation.id], originalWorker: firstCore.worker, restartedWorker: secondCore.worker, processEvidence, screenshots,
    remoteLeaseIdentityRestorationVerified: true, localProcessRestored: false, oldHttpReplay: false, unknownRefund: false, naturalCoreStops: true };
  pass('Original source HEAD, index and file bytes stayed fixed; both production cores ended with natural exit and close evidence');
} catch (error) {
  failure = error; const original = { at: new Date().toISOString(), phase, error: { name: error.name, message: error.message, stack: error.stack }, checks, modelCalls, fixtureErrors, pageErrors };
  save('failure-at-catch.json', original);
  if (baseUrl && !current?.exit) {
    const reads = await Promise.allSettled([api('/resources/model-request-leases?limit=200'), api('/resources?limit=200'), api('/process-recovery'), ...tasks.map(taskId => facts(taskId))]);
    reads.forEach((read, index) => { const label = ['modelLeases', 'resources', 'processRecovery', ...tasks][index]; if (read.status === 'fulfilled') (original.observations ||= []).push({ label, value: read.value }); else (original.readErrors ||= []).push({ label, error: read.reason.message }); });
  }
  if (page && !page.isClosed()) { try { await page.screenshot({ path: join(evidence, 'browser-before-cleanup.png'), fullPage: true, mask: [page.getByLabel('访问令牌', { exact: true })] }); } catch {} }
  save('failure-before-cleanup.json', original); console.error(`${phase}: ${scrubText(error.message)}; facts preserved at ${evidence}`);
} finally {
  if (browser) { try { await browser.close(); } catch (error) { failure ||= error; } }
  if (current?.core && !current.exit && !current.error) {
    if (failure && baseUrl) for (const taskId of tasks) { try { const task = await api(`/tasks/${taskId}`); if (!['COMPLETED', 'AWAITING_ACCEPTANCE', 'CANCELLED', 'FAILED', 'UNKNOWN', 'WAITING_INPUT', 'PAUSED'].includes(task.state)) await api(`/tasks/${taskId}/cancel`, {}); } catch {} }
    try { await stopCore(current); } catch (error) { failure ||= error; current.forced = true; current.core.kill('SIGKILL'); await until('失败夹具核心清理退出', () => current.close, 5000).catch(() => {}); }
    if (!current.close) { current.core.stdout.destroy(); current.core.stderr.destroy(); current.core.unref(); }
  }
  for (const fixture of [model, web]) { fixture.closeAllConnections(); if (fixture.listening) await new Promise(done => fixture.close(done)); }
  for (const identity of identities.values()) {
    try { let observed = probe('inspect', identity); if (!observed.originalStopped) { failure ||= new Error('An original fixture identity remained alive after controlled shutdown'); observed = { beforeForcedStop: observed, ...probe('stop', identity), forced: true }; } cleanup.push(observed); }
    catch (error) { failure ||= error; cleanup.push({ ...identity, originalStopped: false, error: error.message }); }
  }
  for (const instance of cores) writeFileSync(join(evidence, `core-${instance.number}.log`), scrubText(instance.logs), { flag: 'wx' });
  const jarUnchanged = existsSync(jar) && hash(readFileSync(jar)) === inputs.jarSha256;
  const webUnchanged = inputs.productionWeb.every(item => existsSync(join(webDist, item.file)) && hash(readFileSync(join(webDist, item.file))) === item.sha256);
  const sourcesUnchanged = inputs.sources.every(item => existsSync(item.path) && hash(readFileSync(item.path)) === item.sha256);
  const passed = Boolean(result) && !failure && jarUnchanged && webUnchanged && sourcesUnchanged && cores.length === 2 && cores.every(item => !item.forced && item.exit?.code === 0 && item.exit?.signal === null && item.close?.code === 0 && item.close?.signal === null) && cleanup.length >= 4 && cleanup.every(item => item.originalStopped && !item.forced);
  const receipt = { status: passed ? 'passed' : 'failed', recordedAt: new Date().toISOString(), phase, directory, evidenceDirectory: evidence, outputManifest: 'output-manifest.json', ...result, inputs, jarUnchanged, webUnchanged, sourcesUnchanged,
    coreLifecycle: cores.map(({ core, logs, ...item }) => item), cleanup, checks, modelCalls, fixtureErrors, pageErrors, browserRequests, productionResponses, error: failure ? { name: failure.name, message: failure.message, stack: failure.stack } : null };
  save('api-transcript.json', transcript); save('receipt.json', receipt);
  save('output-manifest.json', { algorithm: 'SHA-256', recordedAt: new Date().toISOString(), scope: 'ALL_SAVED_REPORT_FILES_EXCEPT_THIS_MANIFEST; HASHES_BIND_SAVED_REDACTED_BYTES', files: files(evidence).filter(file => file !== 'output-manifest.json').map(file => ({ file: file.replaceAll('\\', '/'), bytes: statSync(join(evidence, file)).size, sha256: hash(readFileSync(join(evidence, file))) })) });
  if (passed && process.env.WORKBENCH_PRESERVE_QA !== '1') { mkdirSync(join(root, 'docs/qa'), { recursive: true }); writeFileSync(join(root, `docs/qa/model-request-leases-${process.platform}.json`), JSON.stringify(scrub(receipt), null, 2) + '\n'); }
  console.log(JSON.stringify(scrub({ status: receipt.status, directory, checks, receiptPath: join(evidence, 'receipt.json'), error: receipt.error }), null, 2)); if (!passed) process.exitCode = 1;
}
