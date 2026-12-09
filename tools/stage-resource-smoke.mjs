import assert from 'node:assert/strict';
import { modelRequestReconciliationBody, readModelRequestLeaseSnapshot } from './model-request-reconciliation-fixture.mjs';
import { execFileSync, spawn } from 'node:child_process';
import { createHash, randomBytes, randomUUID } from 'node:crypto';
import { createServer } from 'node:http';
import { existsSync, mkdirSync, mkdtempSync, readFileSync, readdirSync, statSync, writeFileSync } from 'node:fs';
import { createRequire } from 'node:module';
import { dirname, extname, join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import { javaHome } from './java-runtime.mjs';
import { zipEntry } from './team-smoke-fixture.mjs';

const root = resolve(dirname(fileURLToPath(import.meta.url)), '..'), windows = process.platform === 'win32';
const modules = createRequire(join(root, 'web/package.json')), { chromium, expect } = modules('@playwright/test');
const version = JSON.parse(readFileSync(join(root, 'package.json'), 'utf8')).version;
const javaRoot = javaHome(root), java = join(javaRoot, 'bin', windows ? 'java.exe' : 'java');
const jar = join(root, `core/target/agent-workbench-core-${version}.jar`);
const webDist = resolve(root, process.env.WORKBENCH_STAGE_RESOURCE_WEB_DIST || 'web/dist');
if (!existsSync(jar) || !existsSync(join(webDist, 'index.html'))) throw new Error('请先构建当前核心 JAR 和生产 Web。');
mkdirSync(join(root, '.runtime'), { recursive: true });
const directory = mkdtempSync(join(root, '.runtime/stage-resource-')), evidence = join(directory, 'reports'); mkdirSync(evidence);
const token = randomBytes(32).toString('hex'), cores = [], tasks = [], checks = [], transcript = [], calls = [], modelErrors = [], pageErrors = [], screenshots = [], browserRequests = [], productionResponses = [];
const identities = new Map(), held = new Map(), gates = new Map(), cleanup = [];
const hash = bytes => createHash('sha256').update(bytes).digest('hex');
const clone = value => JSON.parse(JSON.stringify(value));
const scrub = value => JSON.parse(JSON.stringify(value).replaceAll(token, '[LOCAL_CORE_TOKEN_REDACTED]'));
const save = (name, value) => writeFileSync(join(evidence, name), JSON.stringify(scrub(value), null, 2) + '\n', { flag: 'wx' });
const wait = ms => new Promise(done => setTimeout(done, ms));
const pass = name => { checks.push({ name, status: 'passed', at: new Date().toISOString() }); console.log(`PASS ${name}`); };
let phase = 'inputs', baseUrl, current, browser, page, failure, result, resource, resourceKey, project, route, actor, original, recoveryWait, unknownBefore, originalLease, originalModelReservation;
const inputs = { version, platform: process.platform, jar, jarSha256: hash(readFileSync(jar)), webDist,
  productionWeb: readdirSync(webDist, { recursive: true }).filter(file => statSync(join(webDist, file)).isFile()).sort().map(file => ({ file: file.replaceAll('\\', '/'), sha256: hash(readFileSync(join(webDist, file))) })),
  sources: [fileURLToPath(import.meta.url), join(root, 'tools/java-runtime.mjs'), join(root, 'tools/team-smoke-fixture.mjs'), join(root, 'tools/ProcessRecoveryProbe.java'), join(root, 'tools/model-request-reconciliation-fixture.mjs')].map(path => ({ path, sha256: hash(readFileSync(path)) })),
  fixture: 'PRODUCTION_JAR_WORKER_HTTP_WORKFLOW_AND_PRODUCTION_WEB', databaseMutation: false, controlledEntryPoint: false,
  reservationScope: 'LOCAL_CORE_LOGICAL_RESERVATIONS', reservationLifetime: 'WORKFLOW_NODE_ATTEMPT',
  recoveryClaim: 'ORIGINAL_DECLARED_AND_SINGLE_API_REMOTE_RESERVATION; DIFFERENT_ROUTE_GLOBAL_CAPACITY_IS_OUTSIDE_THIS_FIXTURE',
  limitations: ['No OS/database/port lock or external target authorization', 'No cross-core coordination or natural database/model deadlock proof', 'Provider socket closure does not prove remote billing cessation'],
  factsReadScope: 'RM_DIAGNOSTICS_ATOMIC; TASK_ENDPOINTS_SEQUENTIAL_NOT_ONE_SQLITE_SNAPSHOT', runtimeConfig: { apiBaseUrl: '/service' },
  browserVersion: modules('@playwright/test/package.json').version, schedulerParallelism: 2, schedulerMaxPoolSize: 2 };
save('inputs.json', inputs);
for (const source of inputs.sources) writeFileSync(join(evidence, `input-${source.path.split(/[\\/]/).at(-1)}`), readFileSync(source.path), { flag: 'wx' });
const productionFiles = new Map(inputs.productionWeb.map(item => [`/${item.file}`, join(webDist, item.file)])); productionFiles.set('/', join(webDist, 'index.html'));

async function until(name, action, timeout = 45000) {
  const deadline = Date.now() + timeout;
  while (Date.now() < deadline) { if (modelErrors.length) throw new Error(JSON.stringify(modelErrors)); const value = await action(); if (value) return value; await wait(100); }
  throw new Error(`${name} 未在有界期限内达到预期`);
}

async function api(path, body, expected = 200) {
  const method = body === undefined ? 'GET' : 'POST', started = Date.now(); let response, value;
  try {
    response = await fetch(`${baseUrl}/api${path}`, { method, headers: { Authorization: `Bearer ${token}`, 'Content-Type': 'application/json' },
      ...(body === undefined ? {} : { body: JSON.stringify(body) }), signal: AbortSignal.timeout(15000) });
    const text = await response.text(); try { value = JSON.parse(text); } catch { value = text; }
    assert.equal(response.status, expected, `${path}: HTTP ${response.status}: ${JSON.stringify(value).slice(0, 700)}`); return value;
  } finally { transcript.push({ at: new Date().toISOString(), coreNumber: current?.number, path, method, request: body, status: response?.status, expected, durationMs: Date.now() - started, response: value }); }
}

async function facts(taskId) {
  const runs = (await api(`/tasks/${taskId}/workflow-runs`)).runs, attempts = [];
  for (const run of runs) attempts.push(...(await api(`/tasks/${taskId}/workflow-runs/${run.id}/attempts?limit=100`)).attempts);
  return { task: await api(`/tasks/${taskId}`), workflowRuns: runs, attempts,
    resourceLeases: attempts.flatMap(attempt => attempt.workflowResourceLeases || []),
    executions: (await api(`/tasks/${taskId}/task-executions?limit=100`)).executions,
    actions: (await api(`/tasks/${taskId}/dispatch-actions?limit=100`)).actions,
    agentRuns: (await api(`/tasks/${taskId}/agent-runs?limit=100`)).runs,
    operations: await api(`/tasks/${taskId}/operations`), workerLeases: (await api(`/tasks/${taskId}/worker-leases?limit=100`)).leases,
    requests: (await api(`/tasks/${taskId}/model-requests?limit=100`)).requests, modelRequestLeases: await readModelRequestLeaseSnapshot(api, taskId) };
}

function remember(value) {
  if (value?.pid > 0 && value.processStartedAt) identities.set(`${value.pid}@${value.processStartedAt}`, { pid: value.pid, processStartedAt: value.processStartedAt });
}
function probe(mode, identity) {
  return JSON.parse(execFileSync(java, ['-Dfile.encoding=UTF-8', '-cp', join(directory, 'probe-classes'), 'ProcessRecoveryProbe', mode, String(identity.pid), identity.processStartedAt || 'unused'], { encoding: 'utf8', windowsHide: true, timeout: 15000 }));
}
async function startCore() {
  const instance = { number: cores.length + 1, logs: '', startedAt: new Date().toISOString(), forced: false };
  cores.push(instance); current = instance;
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
  assert.equal(instance.exit.code, 0); assert.equal(instance.exit.signal, null); assert.equal(instance.close.code, 0);
  const observed = probe('inspect', instance.identity); assert.equal(observed.originalStopped, true);
  save(`core-${instance.number}-natural-stop.json`, { identity: instance.identity, exit: instance.exit, close: instance.close, observed });
}
function deferred(key) { let release; const promise = new Promise(done => { release = done; }); const gate = { promise, release }; gates.set(key, gate); return gate; }
deferred('normal'); deferred('after-recovery');

const model = createServer(async (request, response) => {
  let call;
  try {
    assert.equal(request.method, 'POST'); assert.equal(request.url, '/v1/chat/completions');
    const chunks = []; for await (const bytes of request) chunks.push(bytes); const raw = Buffer.concat(chunks), body = JSON.parse(raw.toString('utf8'));
    assert.equal(body.model, 'stage-resource-http-fixture');
    const prompt = body.messages.filter(message => ['system', 'user'].includes(message.role)).map(message => message.content).join('\n');
    const marker = ['NORMAL', 'CANCEL_WAIT', 'UNKNOWN', 'RECOVERY_WAIT'].find(value => prompt.includes(`STAGE_RESOURCE_${value}:`));
    assert.ok(marker, 'Every actual HTTP request must identify its original fixture task'); assert.notEqual(marker, 'CANCEL_WAIT');
    call = { number: calls.length + 1, marker, stage: prompt.match(/阶段 kind=([A-Z_]+)/)?.[1],
      nodeId: prompt.match(/\n节点：([^\n]+)/)?.[1], receivedAt: new Date().toISOString(), inputBytes: raw.length, inputDigest: hash(raw) };
    calls.push(call); writeFileSync(join(evidence, `model-${call.number}-request.json`), raw, { flag: 'wx' });
    if (call.nodeId === 'inspect' && ['NORMAL', 'UNKNOWN', 'RECOVERY_WAIT'].includes(marker)) {
      assert.equal(calls.filter(value => value.marker === marker && value.nodeId === 'inspect').length, 1, 'The original node request must never replay');
      held.set(marker, { response, call }); call.heldAt = new Date().toISOString();
      if (marker === 'UNKNOWN') return;
      const gate = gates.get(marker === 'NORMAL' ? 'normal' : 'after-recovery');
      let timer;
      try { await Promise.race([gate.promise, new Promise((_, reject) => { timer = setTimeout(() => reject(new Error(`HTTP gate ${marker} exceeded its bounded fixture lifetime`)), 240000); })]); }
      finally { clearTimeout(timer); }
    }
    const content = call.stage === 'REVIEW' ? JSON.stringify({ approved: true, issues: [], summary: 'Original logical reservation fixture verification preserved.' }) : `Source remains unchanged. Completed ${call.nodeId || call.stage} with the original fixture evidence.`;
    const payload = JSON.stringify({ id: `stage-resource-response-${call.number}`, model: body.model, choices: [{ message: { role: 'assistant', content }, finish_reason: 'stop' }], usage: { prompt_tokens: 10, completion_tokens: 5 } });
    response.writeHead(200, { 'Content-Type': 'application/json', 'x-request-id': `stage-resource-provider-${call.number}`, Connection: 'close' });
    await new Promise(done => response.end(payload, done)); call.finishedAt = new Date().toISOString(); call.responseId = `stage-resource-response-${call.number}`;
    writeFileSync(join(evidence, `model-${call.number}-response.json`), payload, { flag: 'wx' });
  } catch (error) {
    modelErrors.push({ at: new Date().toISOString(), callNumber: call?.number, message: error.message });
    if (!response.headersSent) response.writeHead(500, { 'Content-Type': 'application/json', Connection: 'close' });
    if (!response.destroyed && !response.writableEnded) response.end(JSON.stringify({ error: { message: error.message } }));
  }
});

const web = createServer(async (request, response) => {
  try {
    const pathname = new URL(request.url, 'http://localhost').pathname;
    if (pathname.startsWith('/service/api/')) {
      const chunks = []; for await (const bytes of request) chunks.push(bytes);
      const upstream = await fetch(`${baseUrl}${request.url.slice('/service'.length)}`, { method: request.method, headers: { Authorization: request.headers.authorization || '', 'Content-Type': request.headers['content-type'] || 'application/json' },
        ...(!['GET', 'HEAD'].includes(request.method) ? { body: Buffer.concat(chunks) } : {}), signal: AbortSignal.timeout(15000) });
      response.writeHead(upstream.status, { 'Content-Type': upstream.headers.get('content-type') || 'application/json', 'Cache-Control': 'no-store' }); response.end(Buffer.from(await upstream.arrayBuffer())); return;
    }
    if (pathname === '/workbench-config.json') { response.writeHead(200, { 'Content-Type': 'application/json', 'Cache-Control': 'no-store' }); response.end(JSON.stringify(inputs.runtimeConfig)); return; }
    const file = productionFiles.get(pathname); if (!file) { response.writeHead(404); response.end(); return; }
    response.writeHead(200, { 'Content-Type': { '.html': 'text/html', '.js': 'text/javascript', '.css': 'text/css', '.json': 'application/json' }[extname(file)] || 'application/octet-stream' }); response.end(readFileSync(file));
  } catch { if (!response.headersSent) response.writeHead(502); response.end(); }
});

async function createWorkflow(twoNodes = false) {
  const node = { id: 'inspect', kind: 'INVESTIGATE', title: 'Inspect under declared logical capacity', role: actor.role,
    goal: 'Inspect the declared goal and original evidence without changing source files.', definitionId: actor.id, definitionVersion: actor.version, dependencies: [],
    inputs: ['goal', 'contract', 'context', 'baseline'], outputs: ['inspect:result'], scope: actor.scope, permissions: ['read'], maxCalls: 2, timeoutSeconds: 600,
    acceptance: ['Preserve original source and request identity'], termination: 'Stop when the retained source evidence is reported.', resources: [resource.id] };
  const nodes = [node];
  if (twoNodes) nodes.push({ ...node, id: 'followup', title: 'Advance only after original logical release', dependencies: ['inspect'], inputs: ['goal', 'inspect:result'], outputs: ['followup:result'], resources: [] });
  const dsl = { dslVersion: 1, inputs: ['goal', 'contract', 'context', 'baseline'], maxParallel: 1, nodes };
  const saved = await api('/workflows', { name: twoNodes ? 'Actual post-reconciliation continuation' : 'Actual declared reservation lifecycle', projectId: project.id, dsl });
  return { definitionId: saved.definition.id, version: saved.version.version, digest: saved.version.digest };
}
async function readiness(selection) {
  return api('/workflows/readiness', { projectId: project.id, routeId: route.id, locks: { engine: 'API', model: route.model, routeId: route.id }, selection });
}
async function createTask(marker, selection) {
  const ready = await readiness(selection); assert.deepEqual(ready.blockers, []);
  const task = await api('/tasks', { projectId: project.id, routeId: route.id, title: `原节点预约 ${marker}`, goal: `STAGE_RESOURCE_${marker}: inspect the original source and retain all execution evidence.`, mode: 'LEAD', collaboration: { enabled: false },
    contract: { scope: ['**'], acceptance: ['Preserve original source, declared logical lease and actual HTTP identity'], commands: ['node verify.mjs'] }, budget: { maxCalls: 16, reserveCalls: 4 },
    workflow: { ...selection, rootRouteVersion: ready.rootRoute.version, allowedRouteVersions: {} } });
  tasks.push(task.id); assert.equal(task.state, 'DRAFT');
  const binding = task.workflow.bindings.find(value => value.nodeId === 'inspect'); assert.deepEqual(binding.resources, ready.nodes.find(value => value.id === 'inspect').resources);
  assert.equal(binding.resourceScope, 'WORKFLOW_NODE_ATTEMPT'); assert.equal(binding.resources[0].version, resource.version); return task;
}
function assertLeaseSource(record, state, currentFacts, snapshot) {
  assert.equal(record.state, state); assert.equal(record.scope, 'WORKFLOW_NODE_ATTEMPT'); assert.equal(record.taskId, currentFacts.task.id);
  const attempt = currentFacts.attempts.find(value => value.id === record.id), run = currentFacts.agentRuns.find(value => value.id === record.agentRunId);
  assert.ok(attempt && run); assert.equal(record.id, record.workflowNodeAttemptId); assert.equal(record.agentRunId, attempt.agentRunId);
  for (const field of ['taskId', 'projectId', 'taskExecutionId', 'dispatchActionId', 'workflowRunId', 'nodeId']) assert.equal(record[field], attempt[field]);
  assert.equal(record.snapshotDigest, currentFacts.task.workflow.snapshotDigest); assert.deepEqual(record.bindings, currentFacts.task.workflow.bindings.find(value => value.nodeId === record.nodeId).resources);
  if (record.lease) {
    assert.deepEqual(record.lease.resources, { [resourceKey]: 1 }); assert.equal(record.lease.owner.ownerId, `agent:${record.taskId}:${record.agentRunId}`);
    assert.equal(record.lease.owner.operationId, ''); assert.equal(record.lease.owner.taskExecutionId, record.taskExecutionId);
    const holder = snapshot.holders.items.find(value => value.leaseId === record.lease.leaseId); assert.deepEqual(holder, record.lease);
    assert.equal(snapshot.used[resourceKey], 1); assert.equal(snapshot.capacities[resourceKey], 1);
  }
  return attempt;
}
async function heldFacts(task, marker) {
  return until(`原 ${marker} 节点预约和真实请求`, async () => {
    const currentFacts = await facts(task.id), record = currentFacts.resourceLeases.find(value => value.nodeId === 'inspect');
    if (['FAILED', 'WAITING_INPUT', 'CANCELLED', 'UNKNOWN'].includes(currentFacts.task.state)) throw new Error(`${marker}: ${currentFacts.task.state}: ${currentFacts.task.error}`);
    return record?.state === 'HELD' && held.has(marker) && currentFacts;
  });
}
function assertHttpSource(currentFacts, marker) {
  const call = held.get(marker).call, request = currentFacts.requests.find(value => value.inputDigest === call.inputDigest);
  assert.ok(request); assert.equal(request.state, 'DISPATCHING'); assert.equal(request.inputBytes, call.inputBytes);
  const workerLease = currentFacts.workerLeases.find(value => value.id === request.workerLeaseId);
  const operation = currentFacts.operations.find(value => value.id === workerLease?.operationId);
  assert.ok(operation && workerLease); assert.equal(operation.state, 'DISPATCHED'); assert.equal(operation.kind, 'WORKFLOW_MODEL'); assert.equal(workerLease.state, 'ACTIVE');
  assert.equal(request.agentRunId, currentFacts.resourceLeases.find(value => value.nodeId === 'inspect').agentRunId);
  for (const value of [request, operation, workerLease]) { assert.equal(value.workerId, current.worker.id); assert.equal(value.processStartedAt, current.worker.processStartedAt); }
  assert.equal(request.executorPid, current.worker.pid); assert.equal(workerLease.epoch, current.worker.epoch); assert.equal(request.workerEpoch, current.worker.epoch);
  return { call, request, operation, workerLease };
}
function assertModelReservation(currentFacts, state, snapshot, localHeld) {
  assert.equal(currentFacts.modelRequestLeases.reservations.total, 1);
  const reservation = currentFacts.modelRequestLeases.reservations.items[0];
  assert.equal(reservation.id, originalModelReservation.id); assert.equal(reservation.modelRequestId, originalModelReservation.modelRequestId); assert.equal(reservation.state, state);
  assert.deepEqual(reservation.remoteLease, originalModelReservation.remoteLease); assert.deepEqual(reservation.localProcessLease, originalModelReservation.localProcessLease);
  assert.deepEqual(reservation.source, originalModelReservation.source);
  assert.equal(currentFacts.requests.find(item => item.id === reservation.modelRequestId)?.modelRequestLeaseId, reservation.id);
  assert.deepEqual(snapshot.holders.items.find(item => item.leaseId === reservation.id), reservation.remoteLease);
  const local = snapshot.holders.items.find(item => item.leaseId === reservation.localProcessLease.leaseId);
  if (localHeld) assert.deepEqual(local, reservation.localProcessLease); else assert.equal(local, undefined, 'Historical local process grants are not restored or retained after the original scope ends');
  return reservation;
}
async function waitingFacts(task, holder) {
  return until('竞争节点整组等待原预约', async () => {
    const currentFacts = await facts(task.id), record = currentFacts.resourceLeases.find(value => value.nodeId === 'inspect'), snapshot = await api('/resources?limit=50');
    if (['FAILED', 'UNKNOWN', 'WAITING_INPUT', 'CANCELLED'].includes(currentFacts.task.state)) throw new Error(`${currentFacts.task.state}: ${currentFacts.task.error}`);
    const waiter = snapshot.waiters.items.find(value => value.owner.taskId === task.id && value.resources[resourceKey] === 1);
    if (record?.state !== 'WAITING' || !waiter) return false;
    assert.equal(record.lease, undefined); assert.equal(currentFacts.requests.length, 0); assert.equal(currentFacts.task.budget.usedCalls, 0);
    assert.equal(snapshot.holders.items.find(value => value.leaseId === holder.leaseId)?.leaseId, holder.leaseId);
    assert.deepEqual(snapshot.holders.items.find(value => value.leaseId === holder.leaseId), holder);
    const blocked = snapshot.blocked.items.find(value => value.requestId === waiter.requestId); assert.ok(blocked); assert.equal(blocked.missing[resourceKey], 1);
    assert.equal(currentFacts.operations.filter(value => value.agentRunId === record.agentRunId).length, 0, 'WAITING cannot dispatch WORKFLOW_SNAPSHOT');
    assert.equal(currentFacts.agentRuns.find(value => value.id === record.agentRunId).calls, 0);
    return { facts: currentFacts, record, snapshot, waiter };
  });
}
async function finishTask(task) {
  const finished = await until('原任务验证、审查与根收尾', async () => {
    const value = await facts(task.id); if (['FAILED', 'UNKNOWN', 'WAITING_INPUT', 'CANCELLED'].includes(value.task.state)) throw new Error(`${value.task.state}: ${value.task.error}`);
    return value.task.state === 'AWAITING_ACCEPTANCE' && value.executions.find(item => item.id === value.task.taskExecutionId)?.state === 'SUCCEEDED'
      && value.actions.find(item => item.id === value.task.dispatchActionId)?.state === 'SETTLED' && value.task.workspaceWrite?.protectionReleased === true && value;
  }, 90000);
  assert.equal(finished.task.verification.status, 'PASSED'); assert.equal(finished.task.review.status, 'APPROVED');
  assert.ok(finished.attempts.every(value => value.state === 'SUCCEEDED')); assert.ok(finished.resourceLeases.every(value => value.state === 'RELEASED'));
  const snapshot = await until('本机预约自然释放', async () => { const value = await api('/resources?limit=50'); return value.holders.total === 0 && value.waiters.total === 0 && value; });
  assert.deepEqual(snapshot.used, {}); assert.equal(snapshot.capacities[resourceKey], 1); assert.equal(snapshot.blocked.total, 0);
  return { facts: finished, snapshot };
}
async function exportTask(task, name) {
  const response = await fetch(`${baseUrl}/api/tasks/${task.id}/export`, { headers: { Authorization: `Bearer ${token}` }, signal: AbortSignal.timeout(15000) }); assert.equal(response.status, 200);
  const bytes = Buffer.from(await response.arrayBuffer()); writeFileSync(join(evidence, name), bytes, { flag: 'wx' });
  return { file: name, bytes: bytes.length, sha256: hash(bytes), records: JSON.parse(zipEntry(bytes, 'workflow-resource-leases.json').toString('utf8')), modelRequestLeases: JSON.parse(zipEntry(bytes, 'model-request-leases.json').toString('utf8')) };
}

try {
  phase = 'independent process probe'; mkdirSync(join(directory, 'probe-classes'));
  execFileSync(join(javaRoot, 'bin', windows ? 'javac.exe' : 'javac'), ['-encoding', 'UTF-8', '-d', join(directory, 'probe-classes'), join(root, 'tools/ProcessRecoveryProbe.java')], { encoding: 'utf8', windowsHide: true, timeout: 30000 });
  const firstCore = await startCore(); assert.equal((await fetch(`${baseUrl}/api/stage-resources`, { signal: AbortSignal.timeout(5000) })).status, 401);
  await new Promise(done => model.listen(0, '127.0.0.1', done));
  const source = join(directory, '中文 空格 stage resource project'); mkdirSync(source);
  writeFileSync(join(source, '.gitattributes'), '* text eol=lf\n'); writeFileSync(join(source, 'original.txt'), 'original stage resource fixture\n');
  writeFileSync(join(source, 'verify.mjs'), "import assert from 'node:assert/strict'; import {readFileSync} from 'node:fs'; assert.equal(process.env.WORKBENCH_TOKEN, undefined); assert.equal(readFileSync('original.txt','utf8'), 'original stage resource fixture\\n'); console.log('original stage resource verified');\n");
  const git = (...args) => execFileSync('git', ['-c', 'core.hooksPath=/dev/null', '-c', 'core.autocrlf=false', '-C', source, ...args], { encoding: 'utf8', windowsHide: true, timeout: 20000 });
  for (const args of [['init', '-b', 'main'], ['config', 'user.name', 'Stage resource HTTP fixture'], ['config', 'user.email', 'stage-resource@example.invalid'], ['add', '.'], ['commit', '-m', 'Original stage resource fixture']]) git(...args);
  const sourceBefore = { head: git('rev-parse', 'HEAD').trim(), indexSha256: hash(readFileSync(join(source, '.git/index'))), originalSha256: hash(readFileSync(join(source, 'original.txt'))) };
  project = await api('/projects', { path: source }); route = await api('/routes', { name: 'Actual stage-resource HTTP fixture', engine: 'API', model: 'stage-resource-http-fixture', baseUrl: `http://127.0.0.1:${model.address().port}/v1`, apiKey: 'public-local-stage-resource-fixture-key', enabled: true });
  actor = (await api(`/agent-definitions?projectId=${project.id}`)).find(value => value.id === 'agent-research' && value.enabled); assert.ok(actor);

  phase = 'explicit registry and nonallocating readiness';
  const beforePreview = await api('/resources?limit=50');
  const registration = { id: randomUUID(), name: 'Shared fixture integration lane', description: 'Only explicit logical capacity within the original core; no OS or external lock.', capacity: 1, projectIds: [project.id] };
  resource = await api('/stage-resources', registration); resourceKey = `declared:${resource.id}`;
  assert.equal(resource.id, registration.id); assert.equal(resource.scope, 'LOCAL_CORE_LOGICAL_RESERVATIONS'); assert.equal(resource.version, 1);
  await api('/stage-resources', registration, 409); await api(`/stage-resources/${resource.id}/enabled`, { expectedVersion: 99, enabled: false }, 409);
  const selection = await createWorkflow();
  resource = await api(`/stage-resources/${resource.id}/enabled`, { expectedVersion: 1, enabled: false }); assert.equal(resource.version, 2);
  assert.ok((await readiness(selection)).blockers.length > 0);
  resource = await api(`/stage-resources/${resource.id}/enabled`, { expectedVersion: 2, enabled: true }); assert.equal(resource.version, 3);
  const ready = await readiness(selection); assert.deepEqual(ready.blockers, []); assert.equal(ready.nodes[0].resources[0].version, resource.version); assert.equal(ready.nodes[0].resourceScope, 'WORKFLOW_NODE_ATTEMPT');
  const registry = await api(`/stage-resources?projectId=${project.id}`); assert.equal(registry.scope, 'LOCAL_CORE_LOGICAL_RESERVATIONS'); assert.deepEqual(registry.definitions, [resource]);
  const normal = await createTask('NORMAL', selection), cancelled = await createTask('CANCEL_WAIT', selection);
  const afterPreview = await api('/resources?limit=50'); assert.deepEqual(afterPreview.used, beforePreview.used); assert.equal(afterPreview.holders.total, 0); assert.equal(afterPreview.waiters.total, 0); assert.equal(calls.length, 0);
  assert.equal((await facts(normal.id)).resourceLeases.length, 0); save('registry-readiness-and-fixed-snapshot.json', { registration, resource, registry, ready, normal, beforePreview, afterPreview });
  pass('Explicit registry and immutable fixed Workflow bindings were previewed without leases, HTTP or budget');

  phase = 'actual normal node hold'; await api(`/tasks/${normal.id}/approve`, {});
  const normalHeld = await heldFacts(normal, 'NORMAL'), normalRecord = normalHeld.resourceLeases.find(value => value.nodeId === 'inspect'), normalSnapshot = await api('/resources?limit=50');
  assertLeaseSource(normalRecord, 'HELD', normalHeld, normalSnapshot); const normalHttp = assertHttpSource(normalHeld, 'NORMAL');
  assert.equal(normalHeld.task.budget.usedCalls, 1); save('normal-held-original-http.json', { facts: normalHeld, snapshot: normalSnapshot, http: normalHttp });
  await api(`/stage-resources/${resource.id}/enabled`, { expectedVersion: resource.version, enabled: false }, 409);
  await api(`/tasks/${cancelled.id}/approve`, {}); const waiting = await waitingFacts(cancelled, normalRecord.lease), operationsAtWait = waiting.facts.operations.map(value => value.id).sort();
  save('same-declaration-waiting.json', waiting); pass('Actual Workflow node held its declaration while another original node waited before its first operation');
  phase = 'cancel only ungranted competing node'; await api(`/tasks/${cancelled.id}/cancel`, {});
  const cancelledFacts = await until('原等待节点取消完整收尾', async () => { const value = await facts(cancelled.id); return value.task.state === 'CANCELLED' && value.actions.find(item => item.id === value.task.dispatchActionId)?.state === 'SETTLED' && value.resourceLeases[0]?.state === 'RELEASED' && value; });
  assert.equal(cancelledFacts.resourceLeases[0].neverGranted, true); assert.equal(cancelledFacts.resourceLeases[0].lease, undefined);
  assert.equal(cancelledFacts.requests.length, 0); assert.equal(cancelledFacts.task.budget.usedCalls, 0); assert.deepEqual(cancelledFacts.operations.map(value => value.id).sort(), operationsAtWait);
  const afterCancellation = await api('/resources?limit=50'); assert.deepEqual(afterCancellation.holders.items.find(value => value.leaseId === normalRecord.lease.leaseId), normalRecord.lease);
  assert.equal(afterCancellation.waiters.total, 0); assert.equal(calls.length, 1); assert.equal((await facts(normal.id)).requests[0].state, 'DISPATCHING');
  save('waiting-cancelled-original-holder-preserved.json', { facts: cancelledFacts, snapshot: afterCancellation, holder: normalRecord, actualHttp: calls });
  pass('Waiting cancellation persisted neverGranted with zero HTTP, zero budget and no new node operation while preserving the original holder');
  phase = 'normal complete settlement'; gates.get('normal').release(); const normalFinished = await finishTask(normal);
  assert.deepEqual(normalFinished.facts.resourceLeases[0].lease, normalRecord.lease); assert.equal(normalFinished.facts.resourceLeases[0].previousState, 'HELD');
  save('normal-settlement.json', { ...normalFinished, export: await exportTask(normal, 'normal-task.zip') }); pass('Known node, Worker and root settlement released the original declaration');

  phase = 'real HTTP disconnect creates UNKNOWN'; original = await createTask('UNKNOWN', selection); await api(`/tasks/${original.id}/approve`, {});
  const beforeDisconnect = await heldFacts(original, 'UNKNOWN'), heldRecord = beforeDisconnect.resourceLeases.find(value => value.nodeId === 'inspect');
  originalLease = clone(heldRecord.lease); const originalHttp = assertHttpSource(beforeDisconnect, 'UNKNOWN'); assertLeaseSource(heldRecord, 'HELD', beforeDisconnect, await api('/resources?limit=50'));
  assert.equal(beforeDisconnect.modelRequestLeases.reservations.total, 1); originalModelReservation = clone(beforeDisconnect.modelRequestLeases.reservations.items[0]);
  assert.equal(originalModelReservation.modelRequestId, originalHttp.request.id); assertModelReservation(beforeDisconnect, 'HELD', await api('/resources?limit=50'), true);
  save('unknown-original-dispatched-before-disconnect.json', { facts: beforeDisconnect, http: originalHttp, snapshot: await api('/resources?limit=50') });
  held.get('UNKNOWN').call.disconnectedAt = new Date().toISOString(); held.get('UNKNOWN').response.destroy();
  unknownBefore = await until('原真实请求与节点 UNKNOWN', async () => { const value = await facts(original.id), modelReservation = value.modelRequestLeases.reservations.items.find(item => item.id === originalModelReservation.id); return value.task.state === 'UNKNOWN' && value.resourceLeases[0]?.state === 'UNKNOWN' && value.requests.find(item => item.id === originalHttp.request.id)?.state === 'UNKNOWN' && modelReservation?.state === 'UNKNOWN' && !(await api('/resources?limit=50')).holders.items.some(item => item.leaseId === originalModelReservation.localProcessLease.leaseId) && value; });
  assert.equal(unknownBefore.requests.length, 1); assert.equal(unknownBefore.task.budget.usedCalls, 1); assert.deepEqual(unknownBefore.resourceLeases[0].lease, originalLease);
  assertLeaseSource(unknownBefore.resourceLeases[0], 'UNKNOWN', unknownBefore, await api('/resources?limit=50'));
  assertModelReservation(unknownBefore, 'UNKNOWN', await api('/resources?limit=50'), false);
  save('unknown-before-natural-core-stop.json', { facts: unknownBefore, snapshot: await api('/resources?limit=50'), originalHttp, originalCore: firstCore.identity, originalWorker: firstCore.worker });
  pass('A fully received original HTTP request became UNKNOWN after its response socket closed and retained its exact declared lease');

  phase = 'natural core shutdown and true restart'; await stopCore(firstCore); const secondCore = await startCore(); assert.notEqual(secondCore.identity.pid, firstCore.identity.pid);
  const afterRestart = await facts(original.id), restoredSnapshot = await api('/resources?limit=50');
  assert.equal(afterRestart.task.state, 'UNKNOWN'); assert.deepEqual(afterRestart.resourceLeases[0].lease, originalLease); assertLeaseSource(afterRestart.resourceLeases[0], 'UNKNOWN', afterRestart, restoredSnapshot);
  assertModelReservation(afterRestart, 'UNKNOWN', restoredSnapshot, false); assert.deepEqual(afterRestart.modelRequestLeases.reservations.items, unknownBefore.modelRequestLeases.reservations.items);
  assert.deepEqual(afterRestart.task.budget, unknownBefore.task.budget); assert.deepEqual(afterRestart.requests.map(value => [value.id, value.state]), unknownBefore.requests.map(value => [value.id, value.state]));
  assert.equal(calls.filter(value => value.marker === 'UNKNOWN').length, 1); assert.equal(restoredSnapshot.used[resourceKey], 1);
  assert.notEqual(secondCore.worker.id, firstCore.worker.id); save('restarted-original-lease-restored.json', { facts: afterRestart, snapshot: restoredSnapshot, recovery: await api('/process-recovery'), oldWorker: firstCore.worker, newWorker: secondCore.worker });
  pass('A new real core restored the original declared and remote model leases by exact identity, without the historical local process grant, replay or budget refund');

  phase = 'actual old process stop and historical coverage';
  const processChecks = [];
  const recovery = await api('/process-recovery');
  for (const session of recovery.sessions) {
    assert.equal(session.ownerCorePid, firstCore.identity.pid, 'Only the dedicated original core process ledger may be reconciled');
    remember(session); for (const value of session.recordedProcesses || []) remember(value);
    const initial = await api(`/process-recovery/${session.id}`); let stopped = initial;
    if (!initial.observedProcessesStopped) { await api(`/process-recovery/${session.id}/stop`, {}); stopped = await until('原已记录进程实际停止', async () => { const value = await api(`/process-recovery/${session.id}`); return value.observedProcessesStopped && value; }); }
    assert.equal(stopped.observedProcessesStopped, true);
    const independent = [];
    for (const value of stopped.recordedProcesses || []) { if (value.pid > 0 && value.processStartedAt) { const observed = probe('inspect', value); assert.equal(observed.originalStopped, true); independent.push(observed); } }
    const note = `Dedicated original core ${firstCore.identity.pid} exited naturally; recorded original PID/birth observations independently stopped; fixture launched only its recorded Worker and local verification commands. HTTP socket closed after exact original input was received; no remote billing claim.`;
    const reconciled = await api(`/process-recovery/${session.id}/reconcile`, { processesStopped: true, coverageChecked: true, note });
    processChecks.push({ initial, stopped, independent, reconciled });
  }
  const originalWorkerStopped = probe('inspect', firstCore.worker); assert.equal(originalWorkerStopped.originalStopped, true);
  const oldWorkerSession = await api(`/process-recovery/${firstCore.worker.processSessionId}`); assert.equal(oldWorkerSession.pid, firstCore.worker.pid); assert.equal(oldWorkerSession.processStartedAt, firstCore.worker.processStartedAt); assert.equal(oldWorkerSession.observedProcessesStopped, true);
  assert.equal((await api('/process-recovery')).dispatchAllowed, true); assert.deepEqual((await facts(original.id)).resourceLeases[0].lease, originalLease);
  save('original-process-stop-coverage.json', { recoveryBefore: recovery, processChecks, originalWorkerStopped, oldWorkerSession, recoveryAfter: await api('/process-recovery') });
  pass('Actual original Worker stop and observed process coverage were checked separately from logical release and external effects');

  phase = 'restored declaration blocks another actual task'; const continuationSelection = await createWorkflow(true); recoveryWait = await createTask('RECOVERY_WAIT', continuationSelection); await api(`/tasks/${recoveryWait.id}/approve`, {});
  const restoredWait = await waitingFacts(recoveryWait, originalLease); assert.equal(calls.filter(value => value.marker === 'RECOVERY_WAIT').length, 0);
  save('restored-original-holder-blocked-competition.json', restoredWait);

  phase = 'final core production browser'; await new Promise(done => web.listen(0, '127.0.0.1', done));
  browser = await chromium.launch({ headless: true, ...(process.env.PLAYWRIGHT_CHANNEL ? { channel: process.env.PLAYWRIGHT_CHANNEL } : windows ? { channel: 'msedge' } : {}) });
  page = await browser.newPage({ viewport: { width: 1440, height: 1000 } }); page.on('pageerror', error => pageErrors.push(error.message));
  page.on('request', request => { const url = new URL(request.url()); if (url.pathname.startsWith('/service/api/')) browserRequests.push({ method: request.method(), path: url.pathname + url.search, authorized: request.headers().authorization === `Bearer ${token}` }); });
  page.on('response', response => { const path = new URL(response.url()).pathname; if (productionFiles.has(path)) productionResponses.push({ path, status: response.status() }); });
  await page.goto(`http://127.0.0.1:${web.address().port}`); await page.getByRole('button', { name: '连接设置', exact: true }).click();
  assert.equal(await page.getByLabel('本机核心地址', { exact: true }).inputValue(), '/service'); await page.getByLabel('访问令牌', { exact: true }).fill(token);
  await page.getByRole('button', { name: '连接并验证', exact: true }).click(); await page.getByRole('dialog').waitFor({ state: 'hidden' });
  await page.getByRole('button', { name: '本地核心已连接', exact: true }).waitFor(); await page.getByRole('button', { name: '资源与设置', exact: true }).click(); await page.getByRole('button', { name: '资源与运行状态', exact: true }).click();
  const panel = page.getByRole('region', { name: '资源持有与等待', exact: true });
  for (const width of [1440, 430]) {
    await page.setViewportSize({ width, height: 1000 }); const response = page.waitForResponse(value => new URL(value.url()).pathname === '/service/api/resources' && value.status() === 200);
    await panel.getByRole('button', { name: '刷新资源快照', exact: true }).click(); const snapshot = await (await response).json();
    assert.deepEqual(snapshot.holders.items.find(value => value.leaseId === originalLease.leaseId), originalLease); assert.equal(snapshot.waiters.items.find(value => value.requestId === restoredWait.waiter.requestId)?.owner.taskId, recoveryWait.id);
    const declaredCard = panel.getByRole('region', { name: '已持有租约', exact: true }).locator('.resource-records > li').filter({ has: page.getByText(originalLease.leaseId, { exact: true }) });
    await expect(declaredCard).toHaveCount(1); await expect(declaredCard.getByText(originalLease.owner.agentRunId, { exact: true })).toBeVisible();
    await expect(panel.getByRole('region', { name: '待申请动作', exact: true }).getByText(restoredWait.waiter.owner.agentRunId, { exact: true })).toBeVisible();
    assert.equal(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth), true);
    const file = `restored-declaration-and-waiting-${width}.png`; await page.screenshot({ path: join(evidence, file), fullPage: true }); screenshots.push({ file, width, coreNumber: secondCore.number, sha256: hash(readFileSync(join(evidence, file))) }); save(`browser-restored-${width}.json`, snapshot);
  }
  assert.deepEqual(pageErrors, []); assert.ok(browserRequests.every(value => value.method === 'GET')); assert.ok(browserRequests.filter(value => value.path.startsWith('/service/api/resources')).every(value => value.authorized));
  assert.ok(productionResponses.some(value => value.path === '/theme-init.js' && value.status === 200)); assert.ok(productionResponses.every(value => value.status === 200));
  pass('Final restarted production core and production Web showed the original restored holder and actual waiting task at 1440 and 430 pixels');

  phase = 'explicit original task reconciliation';
  const reconciliation = await modelRequestReconciliationBody(api, original.id, { processesStopped: true, sideEffectsChecked: true, note: `Original Worker ${firstCore.worker.pid}@${firstCore.worker.processStartedAt} independently stopped; original core exited naturally; local HTTP service received original input ${originalHttp.call.inputDigest} then closed its response without sending output. Source and fixture external effects checked. Release this task's original declared reservation and explicitly listed original model reservation; preserve the UNKNOWN request and debited budget. Provider billing remains outside this evidence.` });
  assert.equal(reconciliation.modelRequestReconciliations.length, 1); assert.equal(reconciliation.modelRequestReconciliations[0].modelRequestLeaseId, originalModelReservation.id);
  const reconciled = await api(`/tasks/${original.id}/reconcile`, reconciliation); assert.equal(reconciled.state, 'PAUSED');
  const originalReleased = await facts(original.id); assert.equal(originalReleased.resourceLeases[0].state, 'RELEASED'); assert.equal(originalReleased.resourceLeases[0].previousState, 'UNKNOWN'); assert.deepEqual(originalReleased.resourceLeases[0].lease, originalLease);
  assert.equal(originalReleased.resourceLeases[0].reconciliation.note, reconciliation.note); assert.deepEqual(originalReleased.task.budget, unknownBefore.task.budget);
  assert.deepEqual(originalReleased.requests.map(value => [value.id, value.state]), unknownBefore.requests.map(value => [value.id, value.state]));
  assert.equal(originalReleased.modelRequestLeases.reservations.total, 0); assert.equal((await api('/resources?limit=50')).holders.items.some(item => item.leaseId === originalModelReservation.id), false);
  const nextHeld = await heldFacts(recoveryWait, 'RECOVERY_WAIT'), nextRecord = nextHeld.resourceLeases.find(value => value.nodeId === 'inspect'); assert.notEqual(nextRecord.lease.leaseId, originalLease.leaseId);
  assertLeaseSource(nextRecord, 'HELD', nextHeld, await api('/resources?limit=50')); assertHttpSource(nextHeld, 'RECOVERY_WAIT');
  await api(`/tasks/${original.id}/reconcile`, reconciliation, 409); assert.deepEqual((await facts(original.id)).resourceLeases[0], originalReleased.resourceLeases[0]);
  save('explicit-original-release-and-next-holder.json', { original: originalReleased, next: nextHeld, snapshot: await api('/resources?limit=50'), reconciliation });
  pass('Only explicit reconciliation of the original stopped task released its exact UNKNOWN reservation and admitted the waiting node without replay');
  phase = 'dependent node continuation and final original export'; gates.get('after-recovery').release(); const continued = await finishTask(recoveryWait);
  assert.ok(continued.facts.attempts.some(value => value.nodeId === 'followup' && value.state === 'SUCCEEDED')); assert.equal(calls.filter(value => value.marker === 'UNKNOWN').length, 1);
  const originalExport = await exportTask(original, 'original-unknown-task.zip'); assert.deepEqual(originalExport.records, originalReleased.resourceLeases);
  const releasedModelReservation = originalExport.modelRequestLeases.find(item => item.id === originalModelReservation.id); assert.ok(releasedModelReservation); assert.equal(releasedModelReservation.state, 'RELEASED');
  assert.deepEqual(releasedModelReservation.remoteLease, originalModelReservation.remoteLease); assert.deepEqual(releasedModelReservation.localProcessLease, originalModelReservation.localProcessLease);
  save('continued-and-original-export.json', { continued, originalExport, original: await facts(original.id), actualHttp: calls });
  assert.equal(git('rev-parse', 'HEAD').trim(), sourceBefore.head); assert.equal(hash(readFileSync(join(source, '.git/index'))), sourceBefore.indexSha256); assert.equal(hash(readFileSync(join(source, 'original.txt'))), sourceBefore.originalSha256); assert.equal(git('status', '--porcelain'), '');
  assert.deepEqual(modelErrors, []); assert.deepEqual(pageErrors, []);
  pass('Dependent Workflow node advanced after the original release while UNKNOWN request identity, debited budget and export evidence remained intact');
  await browser.close(); browser = undefined; await stopCore(secondCore);
  result = { normalTaskId: normal.id, cancelledWaitingTaskId: cancelled.id, originalUnknownTaskId: original.id, admittedTaskId: recoveryWait.id,
    originalResourceLease: originalLease, originalModelRequestId: originalHttp.request.id, originalOperationId: originalHttp.operation.id,
    originalWorker: firstCore.worker, restartedWorker: secondCore.worker, originalBudget: unknownBefore.task.budget, screenshots, sourceBefore,
    originalModelReservation, automaticReplay: false, remoteUnknownOccupancyRestorationVerified: true, remoteUnknownScope: 'ONE_ORIGINAL_WORKFLOW_API_REQUEST_SAME_DATA_DIR', originalSourceUnchanged: true, naturalCoreStops: true };
} catch (error) {
  failure = error; const originalFacts = { at: new Date().toISOString(), phase, error: { name: error.name, message: error.message, stack: error.stack }, checks, actualHttp: calls, modelErrors, pageErrors };
  if (baseUrl && !current?.exit) {
    try { originalFacts.snapshot = await api('/resources?limit=50'); originalFacts.processRecovery = await api('/process-recovery'); } catch (readError) { originalFacts.readError = readError.message; }
    for (const taskId of tasks) { try { (originalFacts.tasks ||= []).push(await facts(taskId)); } catch (readError) { (originalFacts.readErrors ||= []).push({ taskId, error: readError.message }); } }
  }
  if (page && !page.isClosed()) { try { await page.screenshot({ path: join(evidence, 'browser-before-cleanup.png'), fullPage: true, mask: [page.getByLabel('访问令牌', { exact: true })] }); } catch {} }
  save('failure-before-cleanup.json', originalFacts); console.error(`${phase}: ${error.message.replaceAll(token, '[LOCAL_CORE_TOKEN_REDACTED]')}; facts preserved at ${evidence}`);
} finally {
  for (const gate of gates.values()) gate.release(); for (const value of held.values()) if (!value.response.writableEnded && !value.response.destroyed) value.response.destroy();
  if (browser) { try { await browser.close(); } catch (error) { failure ||= error; } }
  if (current?.core && !current.exit && !current.error) {
    if (failure && baseUrl) for (const taskId of tasks) { try { const task = await api(`/tasks/${taskId}`); if (!['COMPLETED', 'AWAITING_ACCEPTANCE', 'CANCELLED', 'FAILED', 'UNKNOWN', 'WAITING_INPUT', 'PAUSED'].includes(task.state)) await api(`/tasks/${taskId}/cancel`, {}); } catch {} }
    try { await stopCore(current); } catch (error) { failure ||= error; current.forced = true; current.core.kill('SIGKILL'); await until('失败夹具核心清理退出', () => current.close, 5000).catch(() => {}); }
    if (!current.close) { current.core.stdout.destroy(); current.core.stderr.destroy(); current.core.unref(); }
  }
  model.closeAllConnections(); if (model.listening) await new Promise(done => model.close(done)); web.closeAllConnections(); if (web.listening) await new Promise(done => web.close(done));
  for (const identity of identities.values()) {
    try { let observed = probe('inspect', identity); if (!observed.originalStopped) { failure ||= new Error('An original fixture identity remained alive after controlled shutdown'); observed = { beforeForcedStop: observed, ...probe('stop', identity), forced: true }; } cleanup.push(observed); }
    catch (error) { failure ||= error; cleanup.push({ ...identity, originalStopped: false, error: error.message }); }
  }
  for (const core of cores) writeFileSync(join(evidence, `core-${core.number}.log`), core.logs.replaceAll(token, '[LOCAL_CORE_TOKEN_REDACTED]'), { flag: 'wx' });
  const jarUnchanged = existsSync(jar) && hash(readFileSync(jar)) === inputs.jarSha256;
  const webUnchanged = inputs.productionWeb.every(value => existsSync(join(webDist, value.file)) && hash(readFileSync(join(webDist, value.file))) === value.sha256);
  const sourcesUnchanged = inputs.sources.every(value => existsSync(value.path) && hash(readFileSync(value.path)) === value.sha256);
  const passed = Boolean(result) && !failure && jarUnchanged && webUnchanged && sourcesUnchanged && cores.length === 2
    && cores.every(value => !value.forced && value.exit?.code === 0 && value.close?.code === 0) && cleanup.length >= 4 && cleanup.every(value => value.originalStopped && !value.forced);
  const receipt = { status: passed ? 'passed' : 'failed', recordedAt: new Date().toISOString(), phase, directory, evidenceDirectory: evidence, ...result,
    inputs, jarUnchanged, webUnchanged, sourcesUnchanged, coreLifecycle: cores.map(({ core, logs, ...value }) => value), cleanup, checks, actualHttp: calls, modelErrors, pageErrors, browserRequests, productionResponses,
    error: failure ? { name: failure.name, message: failure.message, stack: failure.stack } : null };
  save('api-transcript.json', transcript); save('receipt.json', receipt);
  if (passed && process.env.WORKBENCH_PRESERVE_QA !== '1') { mkdirSync(join(root, 'docs/qa'), { recursive: true }); writeFileSync(join(root, `docs/qa/stage-resource-${process.platform}.json`), JSON.stringify(scrub(receipt), null, 2) + '\n'); }
  console.log(JSON.stringify(scrub({ status: receipt.status, directory, checks, receiptPath: join(evidence, 'receipt.json'), error: receipt.error }), null, 2)); if (!passed) process.exitCode = 1;
}
