import assert from 'node:assert/strict';
import { execFileSync, spawn } from 'node:child_process';
import { createHash, randomBytes } from 'node:crypto';
import { createServer } from 'node:http';
import { existsSync, mkdirSync, mkdtempSync, readFileSync, readdirSync, statSync, writeFileSync } from 'node:fs';
import { dirname, join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import { javaHome } from './java-runtime.mjs';
import { modelRequestReconciliations, readModelRequestLeaseSnapshot } from './model-request-reconciliation-fixture.mjs';
import { zipEntry } from './team-smoke-fixture.mjs';

const root = resolve(dirname(fileURLToPath(import.meta.url)), '..');
const windows = process.platform === 'win32';
const version = JSON.parse(readFileSync(join(root, 'package.json'), 'utf8')).version;
const javaRoot = javaHome(root), java = join(javaRoot, 'bin', windows ? 'java.exe' : 'java');
const jar = resolve(root, process.env.WORKBENCH_SHARED_CAPACITY_JAR || `core/target/agent-workbench-core-${version}.jar`);
if (!existsSync(jar)) throw new Error('请先构建当前生产核心 JAR。');
mkdirSync(join(root, '.runtime'), { recursive: true });
const directory = mkdtempSync(join(root, '.runtime/shared-model-capacity-'));
const evidence = join(directory, 'reports'), sharedDirectory = join(directory, 'shared-capacity');
mkdirSync(evidence); mkdirSync(sharedDirectory);
const token = randomBytes(32).toString('hex');
const cores = [], tasks = [], checks = [], transcript = [], calls = [], fixtureErrors = [], cleanup = [], repositories = [];
const identities = new Map(), hash = bytes => createHash('sha256').update(bytes).digest('hex');
const wait = ms => new Promise(done => setTimeout(done, ms));
const scrubText = value => value.replaceAll(token, '[LOCAL_SESSION_TOKEN_REDACTED]');
const scrub = value => JSON.parse(scrubText(JSON.stringify(value)));
function redactCredentials(value) {
  if (Array.isArray(value)) return value.map(redactCredentials);
  if (value && typeof value === 'object') return Object.fromEntries(Object.entries(value).map(([key, item]) => [key,
    /^(api[_-]?key|authorization|access[_-]?token|secret|password)$/i.test(key) ? '[CREDENTIAL_REDACTED]' : redactCredentials(item)]));
  return value;
}
function safeWireText(text) {
  try { return JSON.stringify(redactCredentials(JSON.parse(text))); }
  catch { return scrubText(text); }
}
const save = (name, value) => writeFileSync(join(evidence, name), JSON.stringify(scrub(value), null, 2) + '\n', { flag: 'wx' });
const files = path => readdirSync(path, { recursive: true }).filter(file => statSync(join(path, file)).isFile()).sort();
const pass = name => { checks.push({ name, status: 'passed', at: new Date().toISOString() }); console.log(`PASS ${name}`); };
const helperFiles = ['tools/java-runtime.mjs', 'tools/model-request-reconciliation-fixture.mjs', 'tools/team-smoke-fixture.mjs', 'tools/ProcessRecoveryProbe.java'];
const sourceFiles = [fileURLToPath(import.meta.url), ...helperFiles.map(path => join(root, path)), join(root, 'package.json'), join(root, 'core/pom.xml'),
  ...files(join(root, 'core/src/main')).map(path => join(root, 'core/src/main', path))];
const inputs = {
  version, platform: process.platform, jar, jarBytes: statSync(jar).size, jarSha256: hash(readFileSync(jar)),
  sources: sourceFiles.map(path => ({ path, bytes: statSync(path).size, sha256: hash(readFileSync(path)) })),
  fixture: 'FINAL_PRODUCTION_JAR_THREE_SIMULTANEOUS_CORES_REAL_WORKERS_GIT_AND_LOCAL_MODEL_HTTP',
  databaseMutation: false, controlledEntryPoint: false, sharedDirectory,
  environment: { WORKBENCH_SHARED_CAPACITY_DIR: sharedDirectory, distinctDataDirectories: true, expectedSchemaVersion: 20 },
  coverage: { sameHost: true, independentDataDirectories: 3, maximumSimultaneousCores: 3, ownerNaturalRestart: true,
    providerStateProbed: false, billingProbed: false, completeExternalWaitGraph: false, localProcessRestored: false, browserTested: false },
  apiBodyEvidence: 'EXACT_HTTP_ENTITIES_HASHED_BEFORE_JSON_PARSING; SAVED_TOKEN_REDACTED; AUTHORIZATION_NOT_SAVED',
  limitations: ['Local HTTP response loss does not establish provider execution or billing cessation',
    'Process non-retention uses bounded real diagnostic samples, not continuous OS observation',
    'Separate API endpoints are not one atomic store/RM/OS/shared-ledger snapshot',
    'Only returned recorded process identities are independently checked; a complete historical descendant tree is not claimed',
    'SQLite transaction and projection fault injection belongs to core tests; this fixture uses only production HTTP APIs']
};
save('inputs.json', inputs);
writeFileSync(join(directory, 'fixture.json'), JSON.stringify({ kind: inputs.fixture, directory, sharedDirectory }) + '\n', { flag: 'wx' });
for (const source of [sourceFiles[0], ...helperFiles.map(path => join(root, path))]) {
  writeFileSync(join(evidence, `input-${source.split(/[\\/]/).at(-1)}`), readFileSync(source), { flag: 'wx' });
}
let phase = 'inputs', failure, result, wireSequence = 0;

async function until(name, action, timeout = 45000, checkFixture = true) {
  const deadline = Date.now() + timeout;
  while (Date.now() < deadline) {
    if (checkFixture && fixtureErrors.length) throw new Error(JSON.stringify(fixtureErrors));
    const value = await action();
    if (value) return value;
    await wait(150);
  }
  throw new Error(`${name} 未在有界期限内达到预期`);
}

async function api(core, path, body, expected = 200, options = {}) {
  const method = body === undefined ? 'GET' : 'POST';
  const requestText = body === undefined ? '' : JSON.stringify(body);
  const record = { number: ++wireSequence, at: new Date().toISOString(), coreNumber: core.number, dataLabel: core.label,
    path, method, expected, request: redactCredentials(body), requestWire: { bytes: Buffer.byteLength(requestText), sha256: hash(requestText), text: safeWireText(requestText) } };
  const started = Date.now();
  try {
    const headers = { 'Content-Type': 'application/json', ...(options.authenticated === false ? {} : { Authorization: `Bearer ${token}` }), ...options.headers };
    const response = await fetch(`${core.baseUrl}/api${path}`, { method, headers,
      ...(body === undefined ? {} : { body: requestText }), signal: AbortSignal.timeout(15000) });
    const bytes = Buffer.from(await response.arrayBuffer());
    record.status = response.status;
    record.responseWire = { bytes: bytes.length, sha256: hash(bytes), contentType: response.headers.get('content-type'),
      cacheControl: response.headers.get('cache-control'), text: options.binary ? null : safeWireText(bytes.toString('utf8')) };
    if (options.binary) record.response = { binary: true };
    else {
      try { record.response = JSON.parse(bytes.toString('utf8')); }
      catch { record.response = bytes.toString('utf8'); }
    }
    assert.equal(response.status, expected, `${core.label} ${path}: HTTP ${response.status}: ${JSON.stringify(record.response).slice(0, 700)}`);
    return options.binary ? bytes : record.response;
  } catch (error) {
    record.error = { name: error.name, message: error.message };
    throw error;
  } finally {
    record.durationMs = Date.now() - started;
    transcript.push(record);
  }
}

const coreApi = core => (path, body, expected) => api(core, path, body, expected);

async function facts(core, taskId) {
  const [task, executions, actions, runs, operations, workers, requests, leases] = await Promise.all([
    api(core, `/tasks/${taskId}`), api(core, `/tasks/${taskId}/task-executions?limit=100`), api(core, `/tasks/${taskId}/dispatch-actions?limit=100`),
    api(core, `/tasks/${taskId}/agent-runs?limit=100`), api(core, `/tasks/${taskId}/operations`), api(core, `/tasks/${taskId}/worker-leases?limit=100`),
    api(core, `/tasks/${taskId}/model-requests?limit=100`), readModelRequestLeaseSnapshot(coreApi(core), taskId)
  ]);
  for (const value of [executions, actions, runs, workers, requests]) assert.notEqual(value.hasMore, true);
  return { task, executions: executions.executions, actions: actions.actions, runs: runs.runs, operations,
    workerLeases: workers.leases, requests: requests.requests, leases };
}

async function shared(core, limit = 200) {
  const snapshot = await api(core, `/resources/shared-model-capacity?limit=${limit}`);
  assert.equal(snapshot.protocolVersion, 1);
  assert.equal(snapshot.scope, 'SAME_HOST_SHARED_API_CAPACITY');
  assert.equal(snapshot.modelCapacity, 2); assert.equal(snapshot.serviceCapacity, 1);
  assert.match(snapshot.localDataIdentity, /^[0-9a-f]{64}$/);
  assert.ok(snapshot.coreSessionId); assert.ok(snapshot.ledgerId);
  assert.ok(snapshot.usedModel >= 0 && snapshot.usedModel <= 2);
  assert.equal(snapshot.total, snapshot.usedModel);
  assert.equal(snapshot.returned, snapshot.items.length);
  assert.equal(snapshot.hasMore, snapshot.total > snapshot.returned);
  if (limit === 200) assert.equal(snapshot.hasMore, false);
  const buckets = new Set();
  for (const item of snapshot.items) {
    assert.match(item.capacityKey, /^service:[0-9a-f]{64}$/);
    assert.equal(buckets.has(item.capacityKey), false, '每个实际 endpoint/model 桶至多占用一个请求');
    buckets.add(item.capacityKey);
  }
  return snapshot;
}

function remember(value) {
  if (value?.pid > 0 && value.processStartedAt) identities.set(`${value.pid}@${value.processStartedAt}`, { pid: value.pid, processStartedAt: value.processStartedAt });
}

function probe(mode, identity) {
  return JSON.parse(execFileSync(java, ['-Dfile.encoding=UTF-8', '-cp', join(directory, 'probe-classes'), 'ProcessRecoveryProbe',
    mode, String(identity.pid), identity.processStartedAt || 'unused'], { encoding: 'utf8', windowsHide: true, timeout: 15000 }));
}

async function startCore(label, data = join(directory, `data-${label}`)) {
  const core = { number: cores.length + 1, label, data, sharedDirectory, logs: '', startedAt: new Date().toISOString(), forced: false };
  cores.push(core);
  core.process = spawn(java, ['-Dfile.encoding=UTF-8', '-Djdk.virtualThreadScheduler.parallelism=2', '-Djdk.virtualThreadScheduler.maxPoolSize=2',
    `-Djdk.net.unixdomain.tmpdir=${windows ? directory : '.'}`, '-jar', jar], {
    cwd: directory, windowsHide: true, stdio: ['ignore', 'pipe', 'pipe'],
    env: { ...process.env, WORKBENCH_CORE_URL: '', WORKBENCH_CORE_TOKEN: '', WORKBENCH_TOKEN: token, WORKBENCH_PORT: '0',
      WORKBENCH_DATA_DIR: data, WORKBENCH_SHARED_CAPACITY_DIR: sharedDirectory, LOGGING_LEVEL_ROOT: 'INFO' }
  });
  core.process.once('error', error => { core.error = error.message; });
  core.process.once('exit', (code, signal) => { core.exit = { code, signal, at: new Date().toISOString() }; });
  core.process.once('close', (code, signal) => { core.close = { code, signal, at: new Date().toISOString() }; });
  for (const stream of [core.process.stdout, core.process.stderr]) stream.on('data', bytes => { core.logs += bytes.toString('utf8'); });
  await new Promise((done, reject) => { core.process.once('spawn', done); core.process.once('error', reject); });
  core.identity = probe('identity', { pid: core.process.pid }); remember(core.identity);
  await until(`生产核心 ${core.number} 启动`, () => {
    if (core.error || core.exit) throw new Error(core.error || `${label} exited during startup`);
    const port = core.logs.match(/Tomcat started on port (\d+)/)?.[1];
    if (!port) return false;
    core.baseUrl = `http://127.0.0.1:${port}`;
    return true;
  });
  core.health = await api(core, '/health');
  assert.equal(core.health.status, 'UP'); assert.equal(core.health.version, version);
  assert.equal(core.health.schemaVersion, 20); assert.equal(core.health.corePid, core.process.pid);
  core.worker = await until(`${label} 真实独立 Worker 心跳`, async () => (await api(core, '/workers'))
    .find(worker => worker.state === 'RUNNING' && worker.corePid === core.process.pid && worker.heartbeatSource === 'CHILD_PIPE'));
  assert.equal(core.worker.deployment, 'LOCAL_PROCESS'); assert.notEqual(core.worker.pid, core.process.pid);
  remember(core.worker);
  assert.deepEqual(probe('identity', core.worker), { pid: core.worker.pid, processStartedAt: core.worker.processStartedAt });
  core.initialShared = await shared(core);
  save(`core-${core.number}-started.json`, { identity: core.identity, worker: core.worker, health: core.health, data, shared: core.initialShared });
  return core;
}

async function stopCore(core) {
  core.shutdownRequestedAt ||= new Date().toISOString();
  if (!core.exit) await api(core, '/shutdown', {});
  await until(`核心 ${core.number} 自然 exit/close`, () => core.exit && core.close, 45000, false);
  assert.deepEqual([core.exit.code, core.exit.signal, core.close.code, core.close.signal], [0, null, 0, null]);
  core.naturalStop = { core: probe('inspect', core.identity), worker: await until('原 Worker 自然退出', () => {
    const observation = probe('inspect', core.worker);
    return observation.originalStopped && observation;
  }, 30000, false) };
  assert.equal(core.naturalStop.core.originalStopped, true);
  assert.equal(core.naturalStop.worker.originalStopped, true);
  save(`core-${core.number}-natural-stop.json`, { identity: core.identity, worker: core.worker,
    shutdownRequestedAt: core.shutdownRequestedAt, exit: core.exit, close: core.close, observed: core.naturalStop });
}

function createRepository(label) {
  const path = join(directory, `中文 空格 shared model ${label}`); mkdirSync(path);
  writeFileSync(join(path, '.gitattributes'), '* text eol=lf\n');
  writeFileSync(join(path, 'original.txt'), 'original shared model capacity fixture\n');
  writeFileSync(join(path, 'verify.mjs'), "import assert from 'node:assert/strict'; import {readFileSync} from 'node:fs'; assert.equal(process.env.WORKBENCH_TOKEN, undefined); assert.equal(readFileSync('original.txt','utf8'), 'original shared model capacity fixture\\n'); console.log('original shared capacity verified');\n");
  const git = (...args) => execFileSync('git', ['-c', 'core.hooksPath=/dev/null', '-c', 'core.autocrlf=false', '-C', path, ...args],
    { encoding: 'utf8', windowsHide: true, timeout: 20000 });
  for (const args of [['init', '-b', 'main'], ['config', 'user.name', 'Shared model capacity HTTP fixture'],
    ['config', 'user.email', 'shared-capacity@example.invalid'], ['add', '.'], ['commit', '-m', 'Original shared model capacity fixture']]) git(...args);
  const source = { path, git, before: { head: git('rev-parse', 'HEAD').trim(), indexSha256: hash(readFileSync(join(path, '.git/index'))),
    originalSha256: hash(readFileSync(join(path, 'original.txt'))), verifySha256: hash(readFileSync(join(path, 'verify.mjs'))) } };
  repositories.push(source); return source;
}

async function createRoute(core, color, provider, completeEndpoint = false) {
  const baseUrl = `http://127.0.0.1:${model.address().port}/${color}/v1${completeEndpoint ? '/chat/completions' : ''}`;
  return api(core, '/routes', { name: `${core.label} ${color} ${provider}`, engine: 'API', provider, model: 'shared-capacity-http-fixture',
    baseUrl, apiKey: 'public-local-shared-capacity-fixture-key', enabled: true });
}

async function createTask(core, project, route, marker) {
  const task = await api(core, '/tasks', { projectId: project.id, routeId: route.id, title: `共享模型容量 ${marker}`,
    goal: `SHARED_CAPACITY_${marker}: retain original source, exact request and grant identities, and the known or unknown outcome without automatic replay.`,
    mode: 'LEAD', collaboration: { enabled: false },
    contract: { scope: ['**'], acceptance: ['Preserve original source and immutable model request and resource identities'], commands: ['node verify.mjs'] },
    budget: { maxCalls: 12, reserveCalls: 4 } });
  assert.equal(task.state, 'DRAFT'); tasks.push({ taskId: task.id, marker, data: core.data, coreNumber: core.number }); return task;
}

const model = createServer(async (request, response) => {
  let call;
  try {
    assert.equal(request.method, 'POST');
    assert.match(request.url, /^\/(red|blue|green)\/v1\/chat\/completions$/);
    const chunks = []; for await (const bytes of request) chunks.push(bytes);
    const raw = Buffer.concat(chunks), body = JSON.parse(raw.toString('utf8'));
    assert.equal(body.model, 'shared-capacity-http-fixture');
    const prompt = body.messages.filter(message => ['system', 'user'].includes(message.role)).map(message => message.content).join('\n');
    const marker = prompt.match(/SHARED_CAPACITY_(UNKNOWN_RED|UNKNOWN_BLUE|ALIAS_WAITER|GLOBAL_WAITER|AFTER_RELEASE):/)?.[1];
    assert.ok(marker, '每条实际模型请求须有原任务标记');
    call = { number: calls.length + 1, marker, endpoint: request.url, stage: prompt.match(/阶段 kind=([A-Z_]+)/)?.[1],
      receivedAt: new Date().toISOString(), inputBytes: raw.length, inputDigest: hash(raw) };
    calls.push(call);
    writeFileSync(join(evidence, `model-${call.number}-request.json`), scrubText(raw.toString('utf8')), { flag: 'wx' });
    assert.equal(marker.endsWith('_WAITER'), false, '已取消的容量等待任务不得发出 HTTP');
    if (marker.startsWith('UNKNOWN_')) {
      assert.equal(call.stage, 'INVESTIGATE');
      assert.equal(calls.filter(value => value.marker === marker).length, 1, 'UNKNOWN 原请求不得重放');
      assert.equal(request.url.startsWith(marker === 'UNKNOWN_RED' ? '/red/' : '/blue/'), true);
      call.disconnectedAt = new Date().toISOString(); call.responseBytes = 0; response.destroy(); return;
    }
    assert.equal(marker, 'AFTER_RELEASE'); assert.equal(request.url, '/red/v1/chat/completions');
    const content = call.stage === 'REVIEW' ? JSON.stringify({ approved: true, issues: [], summary: 'Original source and shared model capacity evidence retained.' })
      : 'Original source retained; the observed local fixture does not establish external provider outcome or billing.';
    const payload = JSON.stringify({ id: `shared-capacity-response-${call.number}`, model: body.model,
      choices: [{ message: { role: 'assistant', content }, finish_reason: 'stop' }], usage: { prompt_tokens: 10, completion_tokens: 5 } });
    response.writeHead(200, { 'Content-Type': 'application/json', 'x-request-id': `shared-capacity-provider-${call.number}`, Connection: 'close' });
    await new Promise(done => response.end(payload, done));
    call.finishedAt = new Date().toISOString(); call.responseBytes = Buffer.byteLength(payload); call.responseDigest = hash(payload);
    writeFileSync(join(evidence, `model-${call.number}-response.json`), payload, { flag: 'wx' });
  } catch (error) {
    fixtureErrors.push({ at: new Date().toISOString(), callNumber: call?.number, message: error.message, stack: error.stack });
    if (!response.headersSent) response.writeHead(500, { 'Content-Type': 'application/json', Connection: 'close' });
    if (!response.destroyed && !response.writableEnded) response.end(JSON.stringify({ error: { message: error.message } }));
  }
});

async function unknownTask(core, task, marker) {
  await until(`${marker} 原请求 UNKNOWN 与本地进程授予收尾`, async () => {
    const detail = await api(core, `/tasks/${task.id}`);
    if (detail.state !== 'UNKNOWN') return false;
    const leases = await readModelRequestLeaseSnapshot(coreApi(core), task.id);
    if (leases.reservations.total !== 1 || leases.reservations.items[0].state !== 'UNKNOWN') return false;
    const rm = await api(core, '/resources?limit=200');
    return !rm.holders.items.some(item => item.leaseId === leases.reservations.items[0].localProcessLease.leaseId);
  });
  const value = await facts(core, task.id), reservation = value.leases.reservations.items[0];
  assert.equal(value.requests.length, 1); assert.equal(value.task.budget.usedCalls, 1);
  assert.equal(value.task.workspaceWrite.protectionReleased, false);
  const request = value.requests[0], wire = calls.find(item => item.marker === marker);
  assert.equal(request.state, 'UNKNOWN'); assert.equal(request.remoteOutcome, 'UNKNOWN'); assert.equal(request.usage.cost, 'UNKNOWN');
  assert.equal(request.modelRequestLeaseId, reservation.id); assert.equal(reservation.modelRequestId, request.id);
  assert.equal(request.inputDigest, wire.inputDigest); assert.equal(request.inputBytes, wire.inputBytes);
  assert.equal(wire.responseBytes, 0); assert.ok(wire.disconnectedAt);
  const run = value.runs.find(item => item.id === reservation.agentRunId);
  const operation = value.operations.find(item => item.id === reservation.source.operationId);
  const worker = value.workerLeases.find(item => item.id === request.workerLeaseId);
  assert.ok(run && operation && worker); assert.equal(run.calls, 1);
  assert.equal(run.id, request.agentRunId); assert.equal(run.operationId, operation.id); assert.equal(operation.agentRunId, run.id);
  assert.equal(reservation.taskExecutionId, run.taskExecutionId);
  for (const [sourceField, workerField] of [['workerLeaseId', 'id'], ['workerId', 'workerId'], ['workerEpoch', 'epoch'],
    ['executorPid', 'executorPid'], ['processStartedAt', 'processStartedAt']]) assert.equal(reservation.source[sourceField], worker[workerField]);
  const rm = await api(core, '/resources?limit=200'), snapshot = await shared(core);
  assert.deepEqual(rm.holders.items.find(item => item.leaseId === reservation.id), reservation.remoteLease);
  assert.equal(rm.used.process || 0, 0);
  const entry = snapshot.items.find(item => item.leaseId === reservation.id);
  assert.ok(entry); assert.equal(entry.state, 'UNKNOWN'); assert.equal(entry.dataIdentity, core.initialShared.localDataIdentity);
  assert.equal(entry.ownerCoreSessionId, core.initialShared.coreSessionId);
  assert.equal(entry.modelRequestId, request.id); assert.deepEqual(entry.remoteLease, reservation.remoteLease);
  return { facts: value, reservation, sharedEntry: entry, shared: snapshot, resources: rm, wire };
}

async function waitingTask(core, task, marker, usedModel) {
  await until(`${marker} 原整组请求在共享容量上实际等待`, async () => {
    const detail = await api(core, `/tasks/${task.id}`), rm = await api(core, '/resources?limit=200');
    return detail.state === 'WAITING_RESOURCE' && rm.waiters.items.some(item => item.owner.taskId === task.id);
  });
  const samples = [];
  for (let index = 0; index < 8; index++) {
    const rm = await api(core, '/resources?limit=200'), detail = await api(core, `/tasks/${task.id}`);
    samples.push({ at: new Date().toISOString(), taskState: detail.state, resources: rm,
      waiters: rm.waiters.items.filter(item => item.owner.taskId === task.id), holders: rm.holders.items.filter(item => item.owner.taskId === task.id) });
    await wait(125);
  }
  const clean = samples.filter(sample => sample.taskState === 'WAITING_RESOURCE' && sample.waiters.length === 1
    && sample.holders.length === 0 && (sample.resources.used.process || 0) === 0);
  assert.ok(clean.length >= 3, '共享容量等待须反复归还本地 process，不能持续占有');
  for (const sample of clean) assert.deepEqual(sample.waiters[0].resources, { model: 1, process: 1, [`route:${task.routeId}`]: 1 });
  const value = await facts(core, task.id), snapshot = await shared(core);
  assert.equal(value.task.state, 'WAITING_RESOURCE'); assert.equal(value.task.budget.usedCalls, 0);
  assert.equal(value.requests.length, 0); assert.equal(value.leases.reservations.total, 0);
  assert.ok(value.runs.length > 0 && value.runs.every(item => item.calls === 0));
  assert.equal(calls.some(item => item.marker === marker), false);
  assert.equal(snapshot.usedModel, usedModel);
  assert.equal(snapshot.items.some(item => item.dataIdentity === snapshot.localDataIdentity), false);
  return { facts: value, shared: snapshot, cleanSamples: clean.length, samples };
}

async function cancelWaiter(core, task, marker) {
  await api(core, `/tasks/${task.id}/cancel`, {});
  await until(`${marker} 取消且移除原申请`, async () => {
    const detail = await api(core, `/tasks/${task.id}`), rm = await api(core, '/resources?limit=200');
    return detail.state === 'CANCELLED' && !rm.waiters.items.some(item => item.owner.taskId === task.id)
      && !rm.holders.items.some(item => item.owner.taskId === task.id);
  });
  const value = await facts(core, task.id);
  assert.equal(value.task.budget.usedCalls, 0); assert.equal(value.requests.length, 0);
  assert.equal(value.leases.reservations.total, 0); assert.ok(value.runs.every(item => item.calls === 0));
  assert.equal(calls.some(item => item.marker === marker), false);
  return value;
}

function unchangedUnknown(original, next) {
  assert.deepEqual(next.requests, original.requests); assert.deepEqual(next.task.budget, original.task.budget);
  assert.deepEqual(next.leases.reservations.items, original.leases.reservations.items);
  assert.equal(next.task.state, 'UNKNOWN'); assert.equal(next.task.workspaceWrite.protectionReleased, false);
}

async function checkOriginalProcesses(core, originalCore) {
  const processChecks = [];
  for (let batch = 0; batch < 10; batch++) {
    const snapshot = await api(core, '/process-recovery');
    if (snapshot.pendingCount === 0) return { processChecks, originalWorker: probe('inspect', originalCore.worker), coverage: 'RETURNED_RECORDED_IDENTITIES_ONLY' };
    assert.ok(snapshot.sessions.length > 0);
    for (const session of snapshot.sessions) {
      assert.equal(session.ownerCorePid, originalCore.identity.pid); remember(session);
      const detail = await api(core, `/process-recovery/${session.id}`);
      assert.equal(detail.observedProcessesStopped, true, '旧核心自然退出后原记录进程必须停止');
      const observations = [];
      for (const identity of detail.recordedProcesses || []) if (identity.pid > 0 && identity.processStartedAt) {
        remember(identity); const observed = probe('inspect', identity);
        assert.equal(observed.originalStopped, true); observations.push(observed);
      }
      const reconciled = await api(core, `/process-recovery/${session.id}/reconcile`, { processesStopped: true, coverageChecked: true,
        note: 'Dedicated original core and Worker exited naturally. Returned PID/birth identities were independently checked; this bounded history does not establish a complete descendant tree or remote provider termination.' });
      processChecks.push({ detail, observations, reconciled });
    }
  }
  throw new Error('旧进程核对在有界批次内未完成');
}

async function exportTask(core, task, filename) {
  const bytes = await api(core, `/tasks/${task.id}/export`, undefined, 200, { binary: true });
  writeFileSync(join(evidence, filename), bytes, { flag: 'wx' });
  return { filename, bytes: bytes.length, sha256: hash(bytes),
    requests: JSON.parse(zipEntry(bytes, 'model-requests.json').toString('utf8')),
    leases: JSON.parse(zipEntry(bytes, 'model-request-leases.json').toString('utf8')) };
}

try {
  phase = 'independent PID and birth probe'; mkdirSync(join(directory, 'probe-classes'));
  execFileSync(join(javaRoot, 'bin', windows ? 'javac.exe' : 'javac'), ['-encoding', 'UTF-8', '-d', join(directory, 'probe-classes'),
    join(root, 'tools/ProcessRecoveryProbe.java')], { encoding: 'utf8', windowsHide: true, timeout: 30000 });
  save('process-probe-classes.json', files(join(directory, 'probe-classes')).map(file => ({ file, sha256: hash(readFileSync(join(directory, 'probe-classes', file))) })));
  await new Promise(done => model.listen(0, '127.0.0.1', done));

  phase = 'three simultaneous production cores';
  const startups = await Promise.allSettled(['owner', 'second', 'third'].map(label => startCore(label)));
  const failed = startups.find(start => start.status === 'rejected');
  if (failed) throw failed.reason;
  const [owner, second, third] = startups.map(start => start.value);
  assert.equal(cores.filter(core => !core.exit).length, 3);
  assert.equal(new Set(cores.map(core => core.data)).size, 3);
  assert.equal(new Set(cores.map(core => core.initialShared.localDataIdentity)).size, 3);
  assert.equal(new Set(cores.map(core => core.initialShared.ledgerId)).size, 1);
  const projects = [];
  for (const core of [owner, second, third]) {
    const source = createRepository(core.label);
    projects.push(await api(core, '/projects', { path: source.path }));
  }
  const red = await createRoute(owner, 'red', 'owner-provider');
  const alias = await createRoute(second, 'red', 'different-provider', true);
  const blue = await createRoute(second, 'blue', 'blue-provider');
  const green = await createRoute(third, 'green', 'green-provider');
  const later = await createRoute(third, 'red', 'post-reconciliation-provider');
  assert.notEqual(red.id, alias.id); assert.notEqual(red.provider, alias.provider); assert.notEqual(red.baseUrl, alias.baseUrl);
  const redTask = await createTask(owner, projects[0], red, 'UNKNOWN_RED');
  const aliasTask = await createTask(second, projects[1], alias, 'ALIAS_WAITER');
  const blueTask = await createTask(second, projects[1], blue, 'UNKNOWN_BLUE');
  const fullTask = await createTask(third, projects[2], green, 'GLOBAL_WAITER');
  const afterTask = await createTask(third, projects[2], later, 'AFTER_RELEASE');
  save('original-projects-routes-tasks.json', { projects, routes: [red, alias, blue, green, later],
    tasks: { redTask, aliasTask, blueTask, fullTask, afterTask }, repositories: repositories.map(({ git, ...source }) => source) });
  pass('Three simultaneous production cores and independent Workers opened three DATA_DIRs and one explicit shared capacity directory');

  phase = 'authenticated bounded shared diagnostics';
  await api(owner, '/resources/shared-model-capacity?limit=50', undefined, 401, { authenticated: false });
  await api(owner, '/resources/shared-model-capacity?limit=50', undefined, 403, { headers: { Origin: 'https://external.example.invalid' } });
  for (const limit of ['0', '201', '1.5']) await api(owner, `/resources/shared-model-capacity?limit=${limit}`, undefined, 400);
  await shared(owner);
  assert.equal(transcript.at(-1).responseWire.cacheControl, 'no-store');
  pass('The shared diagnostic endpoint required local bearer authentication and origin checks, bounded its limit and prohibited caching');

  phase = 'same endpoint/model service capacity across directories and route providers';
  await api(owner, `/tasks/${redTask.id}/approve`, {});
  const originalRed = await unknownTask(owner, redTask, 'UNKNOWN_RED');
  assert.equal(originalRed.shared.usedModel, 1);
  await api(second, `/tasks/${aliasTask.id}/approve`, {});
  const aliasWaiting = await waitingTask(second, aliasTask, 'ALIAS_WAITER', 1);
  assert.equal(aliasWaiting.shared.items[0].capacityKey, originalRed.sharedEntry.capacityKey);
  assert.equal(aliasWaiting.shared.items[0].leaseId, originalRed.reservation.id);
  const aliasCancelled = await cancelWaiter(second, aliasTask, 'ALIAS_WAITER');
  unchangedUnknown(originalRed.facts, await facts(owner, redTask.id));
  assert.deepEqual((await shared(second)).items, [originalRed.sharedEntry]);
  save('same-endpoint-alias-wait-cancel.json', { originalRed, aliasWaiting, aliasCancelled });
  pass('Different route IDs, provider labels and endpoint spellings shared one service slot; cancellation sent no HTTP, spent no budget and removed only its waiter');

  phase = 'global model two with a third independent endpoint';
  await api(second, `/tasks/${blueTask.id}/approve`, {});
  const originalBlue = await unknownTask(second, blueTask, 'UNKNOWN_BLUE');
  assert.equal(originalBlue.shared.usedModel, 2);
  assert.notEqual(originalBlue.sharedEntry.capacityKey, originalRed.sharedEntry.capacityKey);
  const capped = await shared(third, 1); assert.equal(capped.hasMore, true); assert.equal(capped.total, 2);
  await api(third, `/tasks/${fullTask.id}/approve`, {});
  const globalWaiting = await waitingTask(third, fullTask, 'GLOBAL_WAITER', 2);
  assert.ok(globalWaiting.samples.some(sample => (sample.resources.used.model || 0) === 0 && (sample.resources.used.process || 0) === 0));
  const globalCancelled = await cancelWaiter(third, fullTask, 'GLOBAL_WAITER');
  const twoOriginals = await shared(third);
  assert.deepEqual(twoOriginals.items.map(item => item.leaseId).sort(), [originalRed.reservation.id, originalBlue.reservation.id].sort());
  save('global-model-two-third-wait-cancel.json', { originalBlue, capped, globalWaiting, globalCancelled, twoOriginals });
  pass('Two real UNKNOWN service requests filled global model capacity across cores; a free third endpoint waited without HTTP, budget or sustained local process ownership');

  phase = 'owner natural shutdown while peers retain original UNKNOWN';
  await stopCore(owner);
  const afterOwnerStop = await shared(second);
  assert.equal(afterOwnerStop.usedModel, 2);
  assert.deepEqual(afterOwnerStop.items.find(item => item.leaseId === originalRed.reservation.id), originalRed.sharedEntry);
  assert.equal(calls.filter(item => item.marker === 'UNKNOWN_RED').length, 1);
  await api(third, `/tasks/${afterTask.id}/approve`, {});
  const whileOwnerStopped = await waitingTask(third, afterTask, 'AFTER_RELEASE', 2);
  const reopened = await startCore('owner-reopened', owner.data);
  assert.equal(reopened.initialShared.localDataIdentity, owner.initialShared.localDataIdentity);
  assert.notEqual(reopened.initialShared.coreSessionId, owner.initialShared.coreSessionId);
  const processEvidence = await checkOriginalProcesses(reopened, owner);
  assert.equal(processEvidence.originalWorker.originalStopped, true);
  const restoredRed = await facts(reopened, redTask.id), restoredBlue = await facts(second, blueTask.id);
  unchangedUnknown(originalRed.facts, restoredRed); unchangedUnknown(originalBlue.facts, restoredBlue);
  const restoredResources = await api(reopened, '/resources?limit=200');
  assert.equal(restoredResources.used.model, 1); assert.equal(restoredResources.used.process || 0, 0);
  assert.deepEqual(restoredResources.holders.items.find(item => item.leaseId === originalRed.reservation.id), originalRed.reservation.remoteLease);
  assert.equal(restoredResources.holders.items.some(item => item.leaseId === originalRed.reservation.localProcessLease.leaseId), false);
  assert.deepEqual((await shared(reopened)).items.find(item => item.leaseId === originalRed.reservation.id), originalRed.sharedEntry);
  const afterOwnerRestart = await waitingTask(third, afterTask, 'AFTER_RELEASE', 2);
  save('natural-owner-restart-preserves-original-unknown.json', { afterOwnerStop, whileOwnerStopped, processEvidence, restoredRed, restoredBlue,
    restoredResources, afterOwnerRestart, originalOwnerCore: owner.initialShared.coreSessionId, replacementCore: reopened.initialShared.coreSessionId });
  pass('The owner core and Worker exited naturally; peers retained its UNKNOWN slot and the same DATA_DIR restored exact original remote identity without HTTP replay');

  phase = 'foreign owner and stale identity reconciliation rejection';
  const note = 'Dedicated local server retained the complete original model request and deliberately lost its response. Original core and Worker PID/birth identities stopped and source scope was checked. This releases only the original local shared reservation; provider execution and billing remain unknown.';
  const blueNote = 'Dedicated local server retained the complete original blue request and deliberately lost its response. The blue task runner completed UNKNOWN cleanup and its local process grant is absent; the independent Worker service remains running. Source scope was checked. This releases only the original local shared reservation; provider execution and billing remain unknown.';
  const redEntries = await modelRequestReconciliations(coreApi(reopened), redTask.id, note);
  const blueEntries = await modelRequestReconciliations(coreApi(second), blueTask.id, blueNote);
  assert.equal(redEntries.length, 1); assert.equal(blueEntries.length, 1);
  const redBody = { processesStopped: true, sideEffectsChecked: true, note, modelRequestReconciliations: redEntries };
  const beforeInvalid = { red: await facts(reopened, redTask.id), blue: await facts(second, blueTask.id), shared: await shared(second) };
  await api(second, `/tasks/${redTask.id}/reconcile`, redBody, 404);
  await api(second, `/tasks/${blueTask.id}/reconcile`, redBody, 409);
  const invalidEntries = [[], [...redEntries, ...redEntries], blueEntries,
    redEntries.map(item => ({ ...item, expectedVersion: item.expectedVersion + 1 })),
    redEntries.map(item => ({ ...item, modelRequestId: blueEntries[0].modelRequestId })),
    redEntries.map(item => ({ ...item, modelRequestLeaseId: blueEntries[0].modelRequestLeaseId }))];
  for (const entries of invalidEntries) await api(reopened, `/tasks/${redTask.id}/reconcile`, { ...redBody, modelRequestReconciliations: entries }, 409);
  const afterInvalid = { red: await facts(reopened, redTask.id), blue: await facts(second, blueTask.id), shared: await shared(second) };
  for (const color of ['red', 'blue']) {
    assert.deepEqual(afterInvalid[color].task, beforeInvalid[color].task);
    assert.deepEqual(afterInvalid[color].requests, beforeInvalid[color].requests);
    assert.deepEqual(afterInvalid[color].operations, beforeInvalid[color].operations);
    assert.deepEqual(afterInvalid[color].leases.reservations.items, beforeInvalid[color].leases.reservations.items);
  }
  assert.deepEqual(afterInvalid.shared.items, beforeInvalid.shared.items);
  assert.equal(calls.some(item => item.marker === 'AFTER_RELEASE'), false);
  save('foreign-directory-and-invalid-original-set-rejected.json', { redBody, invalidEntries, before: beforeInvalid, after: afterInvalid });
  pass('Non-owners could not reconcile the original task or apply its entries to their task; missing, duplicate, cross-task and stale identities changed no original facts or shared slots');

  phase = 'original identity reconciliation releases exactly once';
  await api(reopened, `/tasks/${redTask.id}/reconcile`, redBody);
  await until('释放原红桶后的新任务完成真实验证与独立审查', async () => {
    const task = await api(third, `/tasks/${afterTask.id}`);
    if (['FAILED', 'UNKNOWN', 'WAITING_INPUT', 'CANCELLED'].includes(task.state)) throw new Error(`${task.state}: ${task.error}`);
    return task.state === 'AWAITING_ACCEPTANCE' && task.workspaceWrite.protectionReleased;
  }, 90000);
  const afterFinished = await facts(third, afterTask.id), reconciledRed = await facts(reopened, redTask.id), stillBlue = await facts(second, blueTask.id);
  assert.equal(reconciledRed.task.state, 'PAUSED'); assert.equal(reconciledRed.task.workspaceWrite.protectionReleased, true);
  assert.equal(reconciledRed.leases.reservations.total, 0);
  assert.deepEqual(reconciledRed.requests, originalRed.facts.requests); assert.deepEqual(reconciledRed.task.budget, originalRed.facts.task.budget);
  unchangedUnknown(originalBlue.facts, stillBlue);
  assert.equal(afterFinished.task.verification.status, 'PASSED'); assert.equal(afterFinished.task.review.status, 'APPROVED');
  assert.equal(afterFinished.requests.length, 3); assert.ok(afterFinished.requests.every(item => item.state === 'SUCCEEDED' && item.modelRequestLeaseId));
  assert.equal(afterFinished.leases.reservations.total, 0);
  assert.equal(calls.filter(item => item.marker === 'AFTER_RELEASE').length, 3);
  const remainingShared = await shared(third);
  assert.equal(remainingShared.usedModel, 1); assert.deepEqual(remainingShared.items, [originalBlue.sharedEntry]);
  const redExport = await exportTask(reopened, redTask, 'original-red-reconciled.zip');
  assert.equal(redExport.leases.length, 1);
  const history = redExport.leases[0];
  assert.equal(history.id, originalRed.reservation.id); assert.equal(history.modelRequestId, originalRed.reservation.modelRequestId);
  assert.equal(history.state, 'RELEASED'); assert.equal(history.releaseReason, 'USER_RECONCILED');
  assert.equal(history.version, redEntries[0].expectedVersion + 1);
  assert.deepEqual(history.remoteLease, originalRed.reservation.remoteLease);
  assert.deepEqual(history.localProcessLease, originalRed.reservation.localProcessLease);
  assert.deepEqual(history.source, originalRed.reservation.source); assert.deepEqual(redExport.requests, originalRed.facts.requests);
  await api(reopened, `/tasks/${redTask.id}/reconcile`, redBody, 409);
  const repeatedExport = await exportTask(reopened, redTask, 'original-red-after-duplicate-rejection.zip');
  assert.deepEqual(repeatedExport.leases, redExport.leases); assert.deepEqual(repeatedExport.requests, redExport.requests);
  assert.deepEqual((await shared(second)).items, remainingShared.items);
  save('original-release-once-and-new-request-complete.json', { reconciledRed, stillBlue, afterFinished, remainingShared, redExport, repeatedExport });
  pass('Only the original request/lease/version released once; a new peer task then completed three model stages, verification and review while old UNKNOWN outcomes, costs and budgets stayed unchanged');

  phase = 'remaining original reconciliation and all natural lifecycles';
  await api(second, `/tasks/${blueTask.id}/reconcile`, { processesStopped: true, sideEffectsChecked: true, note: blueNote, modelRequestReconciliations: blueEntries });
  const blueExport = await exportTask(second, blueTask, 'original-blue-reconciled.zip');
  assert.equal(blueExport.leases[0].state, 'RELEASED'); assert.equal(blueExport.leases[0].id, originalBlue.reservation.id);
  assert.deepEqual(blueExport.requests, originalBlue.facts.requests);
  const normalExport = await exportTask(third, afterTask, 'peer-after-release-complete.zip');
  assert.equal(normalExport.leases.length, 3); assert.ok(normalExport.leases.every(item => item.state === 'RELEASED' && item.releaseReason === 'RESPONSE_RECEIVED'));
  const finalSnapshots = [];
  for (const core of [reopened, second, third]) {
    const snapshot = await shared(core), resources = await api(core, '/resources?limit=200');
    assert.equal(snapshot.usedModel, 0); assert.equal(resources.holders.total, 0); assert.equal(resources.waiters.total, 0);
    finalSnapshots.push({ coreNumber: core.number, shared: snapshot, resources });
  }
  assert.equal(calls.filter(item => item.marker === 'UNKNOWN_RED').length, 1);
  assert.equal(calls.filter(item => item.marker === 'UNKNOWN_BLUE').length, 1);
  assert.equal(calls.length, 5); assert.deepEqual(fixtureErrors, []);
  for (const source of repositories) {
    assert.equal(source.git('rev-parse', 'HEAD').trim(), source.before.head);
    assert.equal(hash(readFileSync(join(source.path, '.git/index'))), source.before.indexSha256);
    assert.equal(hash(readFileSync(join(source.path, 'original.txt'))), source.before.originalSha256);
    assert.equal(hash(readFileSync(join(source.path, 'verify.mjs'))), source.before.verifySha256);
    assert.equal(source.git('status', '--porcelain'), '');
  }
  save('final-original-history-and-empty-capacity.json', { blueExport, normalExport, finalSnapshots });
  await stopCore(reopened); await stopCore(second); await stopCore(third);
  result = { taskIds: { red: redTask.id, blue: blueTask.id, aliasWaiter: aliasTask.id, globalWaiter: fullTask.id, afterRelease: afterTask.id },
    originalRemoteLeaseIds: [originalRed.reservation.id, originalBlue.reservation.id], originalRequestIds: [originalRed.reservation.modelRequestId, originalBlue.reservation.modelRequestId],
    independentDataDirectories: [owner.data, second.data, third.data], simultaneousCores: 3, coreStarts: 4,
    ownerCoreSessionChanged: true, originalDataIdentityPreserved: true, originalRemoteIdentityPreserved: true,
    oldHttpReplay: false, unknownRefund: false, localProcessRestored: false, originalSourceUnchanged: true,
    sharedCapacityFinallyEmpty: true, naturalCoreAndWorkerStops: true,
    repositories: repositories.map(({ git, ...source }) => source), processEvidence };
  pass('All original and complete-response histories remained exportable, original repositories stayed fixed, shared capacity emptied and every core and Worker exited naturally');
} catch (error) {
  failure = error;
  const original = { at: new Date().toISOString(), phase, error: { name: error.name, message: error.message, stack: error.stack }, checks, calls, fixtureErrors };
  save('failure-at-catch.json', original);
  const observations = await Promise.allSettled(cores.filter(core => core.baseUrl && !core.exit).map(async core => ({ coreNumber: core.number,
    shared: await api(core, '/resources/shared-model-capacity?limit=200'), resources: await api(core, '/resources?limit=200'),
    processRecovery: await api(core, '/process-recovery'),
    tasks: await Promise.allSettled(tasks.filter(task => task.data === core.data).map(task => facts(core, task.taskId))) })));
  save('failure-before-cleanup.json', { ...original, observations: observations.map(item => item.status === 'fulfilled' ? item : {
    status: item.status, reason: { name: item.reason?.name, message: item.reason?.message, stack: item.reason?.stack } }) });
  console.error(`${phase}: ${scrubText(error.message)}; evidence preserved at ${evidence}`);
} finally {
  for (const core of cores.filter(item => !item.exit && !item.error && item.process)) {
    if (failure && core.baseUrl) for (const record of tasks.filter(task => task.data === core.data)) {
      try {
        const task = await api(core, `/tasks/${record.taskId}`);
        if (!['COMPLETED', 'AWAITING_ACCEPTANCE', 'CANCELLED', 'FAILED', 'UNKNOWN', 'WAITING_INPUT', 'PAUSED'].includes(task.state)) await api(core, `/tasks/${record.taskId}/cancel`, {});
      } catch (error) { cleanup.push({ kind: 'task-cleanup-error', coreNumber: core.number, taskId: record.taskId, message: error.message }); }
    }
    try {
      if (!core.baseUrl) throw new Error('Core startup failed before the production shutdown API became available');
      await stopCore(core);
    }
    catch (error) {
      failure ||= error; core.forced = true;
      try { if (core.identity) core.forcedStop = probe('stop', core.identity); }
      catch (stopError) { core.forcedStopError = stopError.message; }
      await until('失败夹具核心清理退出', () => core.close, 5000, false).catch(() => {});
    }
    if (!core.close) { core.process.stdout.destroy(); core.process.stderr.destroy(); core.process.unref(); }
  }
  model.closeAllConnections();
  if (model.listening) await new Promise(done => model.close(done));
  if (identities.size) {
    const identityFile = join(directory, 'final-identities.tsv');
    writeFileSync(identityFile, [...identities.values()].map(identity => `${identity.pid}\t${identity.processStartedAt}`).join('\n') + '\n', { flag: 'wx' });
    try {
      const observations = JSON.parse(execFileSync(java, ['-Dfile.encoding=UTF-8', '-cp', join(directory, 'probe-classes'), 'ProcessRecoveryProbe', 'inspect-all', identityFile],
        { encoding: 'utf8', windowsHide: true, timeout: 60000 }));
      for (const observation of observations) {
        if (!observation.originalStopped) {
          failure ||= new Error('An original fixture process identity remained alive after controlled shutdown');
          cleanup.push({ ...observation, forced: true, forcedStop: probe('stop', { pid: observation.pid, processStartedAt: observation.originalStartedAt }) });
        } else cleanup.push(observation);
      }
    } catch (error) { failure ||= error; cleanup.push({ kind: 'identity-cleanup-error', message: error.message, originalStopped: false }); }
  }
  for (const core of cores) writeFileSync(join(evidence, `core-${core.number}.log`), scrubText(core.logs), { flag: 'wx' });
  const jarUnchanged = existsSync(jar) && hash(readFileSync(jar)) === inputs.jarSha256;
  const sourcesUnchanged = inputs.sources.every(item => existsSync(item.path) && hash(readFileSync(item.path)) === item.sha256);
  const passed = Boolean(result) && !failure && jarUnchanged && sourcesUnchanged && cores.length === 4 && cores.every(core => !core.forced
    && core.exit?.code === 0 && core.exit?.signal === null && core.close?.code === 0 && core.close?.signal === null
    && core.naturalStop?.core.originalStopped && core.naturalStop?.worker.originalStopped)
    && cleanup.length >= 8 && cleanup.every(item => item.originalStopped && !item.forced);
  const receipt = { status: passed ? 'passed' : 'failed', recordedAt: new Date().toISOString(), phase, directory, evidenceDirectory: evidence,
    outputManifest: 'output-manifest.json', ...result, inputs, jarUnchanged, sourcesUnchanged,
    coreLifecycle: cores.map(({ process: child, logs, ...core }) => core), checks, calls, fixtureErrors, cleanup,
    error: failure ? { name: failure.name, message: failure.message, stack: failure.stack } : null };
  save('api-transcript.json', transcript.sort((first, second) => first.number - second.number));
  save('receipt.json', receipt);
  save('output-manifest.json', { algorithm: 'SHA-256', recordedAt: new Date().toISOString(),
    scope: 'ALL_SAVED_REPORT_FILES_EXCEPT_THIS_MANIFEST; HASHES_BIND_SAVED_REDACTED_BYTES',
    files: files(evidence).filter(file => file !== 'output-manifest.json').map(file => ({ file: file.replaceAll('\\', '/'),
      bytes: statSync(join(evidence, file)).size, sha256: hash(readFileSync(join(evidence, file))) })) });
  if (passed && process.env.WORKBENCH_PRESERVE_QA !== '1') {
    const qaOutput = resolve(root, process.env.WORKBENCH_SHARED_CAPACITY_QA_OUTPUT || `docs/qa/alpha69-shared-model-capacity-${process.platform}.json`);
    mkdirSync(dirname(qaOutput), { recursive: true }); writeFileSync(qaOutput, JSON.stringify(scrub(receipt), null, 2) + '\n');
  }
  console.log(JSON.stringify(scrub({ status: receipt.status, directory, checks, receiptPath: join(evidence, 'receipt.json'), error: receipt.error }), null, 2));
  if (!passed) process.exitCode = 1;
}
