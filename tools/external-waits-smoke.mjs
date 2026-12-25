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
const webDist = resolve(root, process.env.WORKBENCH_EXTERNAL_WAITS_WEB_DIST || 'web/dist');
if (!existsSync(jar) || !existsSync(join(webDist, 'index.html'))) throw new Error('请先构建当前核心 JAR 和生产 Web。');
mkdirSync(join(root, '.runtime'), { recursive: true });
const directory = mkdtempSync(join(root, '.runtime/external-waits-')), evidence = join(directory, 'reports'); mkdirSync(evidence);
const token = randomBytes(32).toString('hex'), cores = [], tasks = [], checks = [], transcript = [], modelCalls = [], mcpWire = [], fixtureErrors = [], pageErrors = [], screenshots = [], browserRequests = [], productionResponses = [];
const identities = new Map(), held = new Map(), taskByMarker = new Map(), cleanup = [];
const hash = bytes => createHash('sha256').update(bytes).digest('hex'), secrets = new Set([token]);
const clone = value => JSON.parse(JSON.stringify(value));
const scrubText = value => { let text = value; for (const secret of secrets) text = text.replaceAll(secret, '[LOCAL_SESSION_TOKEN_REDACTED]'); return text; };
const scrub = value => JSON.parse(scrubText(JSON.stringify(value)));
const save = (name, value) => writeFileSync(join(evidence, name), JSON.stringify(scrub(value), null, 2) + '\n', { flag: 'wx' });
const wait = ms => new Promise(done => setTimeout(done, ms));
const pass = name => { checks.push({ name, status: 'passed', at: new Date().toISOString() }); console.log(`PASS ${name}`); };
const markers = ['CANCEL_HOLDER', 'CANCEL_WAITER', 'CONTINUE_HOLDER', 'CONTINUE_WAITER', 'UNKNOWN_HOLDER', 'UNKNOWN_WAITER', 'RESTART_BLOCKED', 'AFTER_RECONCILE'];
let phase = 'inputs', baseUrl, current, browser, page, panel, externalPanel, failure, result, project, server, discovery, unknownBefore, originalOperation;
const files = path => readdirSync(path, { recursive: true }).filter(file => statSync(join(path, file)).isFile()).sort();
const sourceFiles = [fileURLToPath(import.meta.url), join(root, 'tools/java-runtime.mjs'), join(root, 'tools/team-smoke-fixture.mjs'), join(root, 'tools/ProcessRecoveryProbe.java'), join(root, 'tools/model-request-reconciliation-fixture.mjs'),
  ...['package.json', 'core/pom.xml', 'web/package.json', 'web/package-lock.json', 'web/index.html', 'web/vite.config.ts', 'web/tsconfig.json'].map(file => join(root, file)),
  ...['core/src/main', 'web/src'].flatMap(path => files(join(root, path)).map(file => join(root, path, file)))];
const inputs = { version, platform: process.platform, jar, jarSha256: hash(readFileSync(jar)), webDist,
  jarBytes: statSync(jar).size,
  productionWeb: files(webDist).map(file => ({ file: file.replaceAll('\\', '/'), bytes: statSync(join(webDist, file)).size, sha256: hash(readFileSync(join(webDist, file))) })),
  sources: sourceFiles.map(path => ({ path, bytes: statSync(path).size, sha256: hash(readFileSync(path)) })),
  fixture: 'PRODUCTION_JAR_WORKER_LOCAL_MODEL_HTTP_AND_MCP_HTTP_WITH_PRODUCTION_WEB', databaseMutation: false, controlledEntryPoint: false,
  snapshotScope: 'SEGMENTED_LOCAL_MCP_AND_PERSISTED_GATE_OBSERVATIONS; NOT_ONE_SQLITE_RM_OS_ATOMIC_SNAPSHOT',
  processProbeScope: 'CORE_WORKER_AND_RETURNED_RECORDED_PID_BIRTH_IDENTITIES; BOUNDED_SESSION_HISTORY_MAY_BE_TRUNCATED',
  apiBodyEvidence: 'EXACT_HTTP_ENTITY_BYTES_HASHED_BEFORE_JSON_PARSING; SAVED_TEXT_AND_JSON_REDACT_SESSION_TOKENS; AUTHORIZATION_HEADERS_OMITTED',
  limitations: ['No natural reverse-resource cycle or automatic external-cycle eviction proof', 'No cross-core coordination or restoration of old MCP ResourceManager occupancy; this MCP fixture has completed model responses and does not establish remote UNKNOWN model restoration', 'Local HTTP stop and socket closure do not prove remote side effects or billing have stopped', 'Structured PENDING admissionBlocks are outside this version'],
  runtimeConfig: { apiBaseUrl: '/service' }, browserVersion: modules('@playwright/test/package.json').version,
  mcpFixedTimeoutMs: 60000, schedulerParallelism: 2, schedulerMaxPoolSize: 2 };
save('inputs.json', inputs);
for (const source of inputs.sources.slice(0, 4)) writeFileSync(join(evidence, `input-${source.path.split(/[\\/]/).at(-1)}`), readFileSync(source.path), { flag: 'wx' });
const productionFiles = new Map(inputs.productionWeb.map(item => [`/${item.file}`, join(webDist, item.file)])); productionFiles.set('/', join(webDist, 'index.html'));

async function until(name, action, timeout = 45000) {
  const deadline = Date.now() + timeout;
  while (Date.now() < deadline) { if (fixtureErrors.length) throw new Error(JSON.stringify(fixtureErrors)); const value = await action(); if (value) return value; await wait(100); }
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
  const [task, executions, actions, runs, operations, workerLeases, requests, mcpOperations] = await Promise.all([
    api(`/tasks/${taskId}`), api(`/tasks/${taskId}/task-executions?limit=100`), api(`/tasks/${taskId}/dispatch-actions?limit=100`),
    api(`/tasks/${taskId}/agent-runs?limit=100`), api(`/tasks/${taskId}/operations`), api(`/tasks/${taskId}/worker-leases?limit=100`),
    api(`/tasks/${taskId}/model-requests?limit=100`), api(`/tasks/${taskId}/mcp-operations`) ]);
  for (const value of [executions, actions, runs, workerLeases, requests]) assert.notEqual(value.hasMore, true, 'This dedicated fixture must retain every task record in its bounded page');
  return { task, executions: executions.executions, actions: actions.actions, agentRuns: runs.runs, operations, workerLeases: workerLeases.leases, requests: requests.requests, mcpOperations };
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
  assert.equal(instance.exit.code, 0); assert.equal(instance.exit.signal, null); assert.equal(instance.close.code, 0); assert.equal(instance.close.signal, null);
  const observed = probe('inspect', instance.identity); assert.equal(observed.originalStopped, true);
  save(`core-${instance.number}-natural-stop.json`, { identity: instance.identity, exit: instance.exit, close: instance.close, observed });
}

const model = createServer(async (request, response) => {
  let call;
  try {
    assert.equal(request.method, 'POST'); assert.equal(request.url, '/v1/chat/completions');
    const chunks = []; for await (const bytes of request) chunks.push(bytes); const raw = Buffer.concat(chunks), body = JSON.parse(raw.toString('utf8'));
    assert.equal(body.model, 'external-waits-http-fixture');
    const prompt = body.messages.filter(message => ['system', 'user'].includes(message.role)).map(message => message.content).join('\n');
    const marker = markers.find(value => prompt.includes(`EXTERNAL_WAITS_${value}:`)); assert.ok(marker);
    const stage = prompt.match(/阶段 kind=([A-Z_]+)/)?.[1], tools = body.tools || [], results = body.messages.filter(message => message.role === 'tool');
    call = { number: modelCalls.length + 1, marker, stage, receivedAt: new Date().toISOString(), inputBytes: raw.length, inputDigest: hash(raw) };
    modelCalls.push(call); writeFileSync(join(evidence, `model-${call.number}-request.json`), raw, { flag: 'wx' });
    let message = { role: 'assistant', content: stage === 'REVIEW' ? JSON.stringify({ approved: true, issues: [], summary: 'Original HTTP fixture source and actual MCP receipts checked.' }) : 'Original source remains unchanged; retain the actual execution receipts.' };
    if (stage === 'IMPLEMENT') {
      const alias = tools.find(tool => tool.function.name.startsWith('mcp_'))?.function.name; assert.ok(alias);
      assert.equal(alias, taskByMarker.get(marker).mcpAuthorization.bindings[0].alias);
      if (!results.length) {
        assert.equal(modelCalls.filter(value => value.marker === marker && value.toolCallId).length, 0, 'A fixture action must never be replayed');
        call.toolCallId = `external-waits-${marker.toLowerCase()}`;
        message = { role: 'assistant', content: null, tool_calls: [{ id: call.toolCallId, type: 'function', function: { name: alias, arguments: '{}' } }] };
      } else {
        assert.equal(results.length, 1); const receipt = JSON.parse(results[0].content);
        assert.equal(['UNKNOWN_WAITER', 'RESTART_BLOCKED'].includes(marker), false, 'A rejected fixed action must stop before another model request');
        assert.equal(receipt.state, 'ACKNOWLEDGED'); message.content = 'The single original fixed MCP action received its actual local server response.';
      }
    }
    const payload = JSON.stringify({ id: `external-waits-response-${call.number}`, model: body.model, choices: [{ message, finish_reason: message.tool_calls ? 'tool_calls' : 'stop' }], usage: { prompt_tokens: 10, completion_tokens: 5 } });
    response.writeHead(200, { 'Content-Type': 'application/json', 'x-request-id': `external-waits-provider-${call.number}`, Connection: 'close' });
    await new Promise(done => response.end(payload, done)); call.finishedAt = new Date().toISOString(); call.responseId = `external-waits-response-${call.number}`;
    writeFileSync(join(evidence, `model-${call.number}-response.json`), payload, { flag: 'wx' });
  } catch (error) {
    fixtureErrors.push({ at: new Date().toISOString(), fixture: 'MODEL_HTTP', callNumber: call?.number, message: error.message });
    if (!response.headersSent) response.writeHead(500, { 'Content-Type': 'application/json', Connection: 'close' });
    if (!response.destroyed && !response.writableEnded) response.end(JSON.stringify({ error: { message: error.message } }));
  }
});

const mcp = createServer(async (request, response) => {
  let call;
  try {
    assert.equal(request.url, '/mcp');
    const chunks = []; for await (const bytes of request) chunks.push(bytes); const raw = Buffer.concat(chunks);
    call = { number: mcpWire.length + 1, httpMethod: request.method, httpVersion: request.httpVersion, receivedAt: new Date().toISOString(), inputBytes: raw.length, inputDigest: hash(raw), sessionId: request.headers['mcp-session-id'] || '' };
    mcpWire.push(call); writeFileSync(join(evidence, `mcp-${call.number}-request.bin`), raw, { flag: 'wx' });
    if (request.method === 'DELETE') { response.writeHead(204); response.end(); call.responseStatus = 204; call.responseBytes = 0; call.responseDigest = hash(''); call.finishedAt = new Date().toISOString(); return; }
    assert.equal(request.method, 'POST'); const rpc = JSON.parse(raw.toString('utf8')); call.rpcId = rpc.id; call.method = rpc.method;
    if (rpc.method.startsWith('notifications/')) { response.writeHead(202); response.end(); call.responseStatus = 202; call.responseBytes = 0; call.responseDigest = hash(''); call.finishedAt = new Date().toISOString(); return; }
    let result;
    if (rpc.method === 'initialize') {
      const sessionId = randomUUID(); response.setHeader('Mcp-Session-Id', sessionId); call.initializedSessionId = sessionId;
      result = { protocolVersion: '2025-06-18', capabilities: { tools: {} }, serverInfo: { name: 'External waits real HTTP fixture', version: '1' } };
    } else if (rpc.method === 'tools/list') {
      result = { tools: [{ name: 'echo', description: 'One explicitly authorized local action with original wire evidence', inputSchema: { type: 'object', properties: { text: { type: 'string' } }, required: ['text'], additionalProperties: false } }] };
    } else {
      assert.equal(rpc.method, 'tools/call'); assert.equal(rpc.params.name, 'echo');
      const marker = markers.find(value => rpc.params.arguments.text === `EXTERNAL_WAITS_${value}`); assert.ok(marker); call.marker = marker;
      assert.deepEqual(rpc.params.arguments, { text: `EXTERNAL_WAITS_${marker}` });
      assert.equal(mcpWire.filter(value => value.method === 'tools/call' && value.marker === marker).length, 1, 'An original business request must never replay');
      if (marker.endsWith('_HOLDER') || marker === 'CONTINUE_WAITER') {
        let release; const promise = new Promise(done => { release = done; }); held.set(marker, { call, response, release }); call.heldAt = new Date().toISOString();
        let timer, mode;
        try { mode = await Promise.race([promise, new Promise((_, reject) => { timer = setTimeout(() => reject(new Error(`Original MCP response gate ${marker} exceeded 60000ms`)), 60000); })]); }
        finally { clearTimeout(timer); }
        call.releasedAt = new Date().toISOString();
        if (mode === 'disconnect') { call.disconnectedAt = new Date().toISOString(); call.responseBytes = 0; response.destroy(); return; }
        assert.equal(mode, 'respond');
      }
      result = { content: [{ type: 'text', text: `EXTERNAL_WAITS_${marker}` }], isError: false };
    }
    const payload = JSON.stringify({ jsonrpc: '2.0', id: rpc.id, result });
    response.writeHead(200, { 'Content-Type': 'application/json', Connection: 'close' });
    await new Promise(done => response.end(payload, done)); call.finishedAt = new Date().toISOString(); call.responseStatus = 200; call.responseBytes = Buffer.byteLength(payload); call.responseDigest = hash(payload);
    writeFileSync(join(evidence, `mcp-${call.number}-response.json`), payload, { flag: 'wx' });
  } catch (error) {
    fixtureErrors.push({ at: new Date().toISOString(), fixture: 'MCP_HTTP', callNumber: call?.number, message: error.message });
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

async function createTask(marker) {
  const route = await api('/routes', { name: `Independent external-waits route ${marker}`, engine: 'API', model: 'external-waits-http-fixture', baseUrl: `http://127.0.0.1:${model.address().port}/v1`, apiKey: 'public-local-external-waits-fixture-key', enabled: true });
  const binding = { serverId: server.id, name: 'echo', configVersion: server.version, definitionVersion: discovery.definitionVersion, fixedArguments: { text: `EXTERNAL_WAITS_${marker}` }, timeoutMs: 60000 };
  const task = await api('/tasks', { projectId: project.id, routeId: route.id, title: `外部等待 ${marker}`, goal: `EXTERNAL_WAITS_${marker}: attempt only the original authorized MCP action, preserve known rejection and unknown results without retry.`,
    mode: 'LEAD', collaboration: { enabled: false }, contract: { scope: ['**'], acceptance: ['Preserve original source, fixed action authorization and actual receipts; a rejected action must remain rejected'], commands: ['node verify.mjs'] },
    budget: { maxCalls: 16, reserveCalls: 4 }, mcpBindings: [binding], mcpBudget: { maxCalls: 1, maxDurationMs: 60000 } });
  assert.equal(task.state, 'DRAFT'); assert.equal(task.mcpAuthorization.bindings.length, 1); assert.deepEqual(task.mcpAuthorization.bindings[0].fixedArguments, binding.fixedArguments);
  tasks.push(task.id); taskByMarker.set(marker, task); return task;
}

function businessCalls(marker) { return mcpWire.filter(call => call.method === 'tools/call' && call.marker === marker); }
function responseGateFacts() {
  return [...held.entries()].map(([marker, gate]) => ({ marker, wireNumber: gate.call.number, sessionId: gate.call.sessionId, heldAt: gate.call.heldAt, releasedAt: gate.call.releasedAt,
    disconnectedAt: gate.call.disconnectedAt, responseDestroyed: gate.response.destroyed, responseEnded: gate.response.writableEnded, headersSent: gate.response.headersSent }));
}
function stableBudget(value) { return { budget: value.task.budget, mcpBudget: value.task.mcpBudget, requestIds: value.requests.map(item => item.id).sort(), mcpOperations: value.mcpOperations }; }
async function finishTask(task, expectedMcpCalls) {
  const finished = await until('原任务验证、独立审查与根收尾', async () => {
    const value = await facts(task.id); if (['FAILED', 'UNKNOWN', 'WAITING_INPUT', 'CANCELLED'].includes(value.task.state)) throw new Error(`${value.task.state}: ${value.task.error}`);
    return value.task.state === 'AWAITING_ACCEPTANCE' && value.executions.find(item => item.id === value.task.taskExecutionId)?.state === 'SUCCEEDED'
      && value.actions.find(item => item.id === value.task.dispatchActionId)?.state === 'SETTLED' && value.task.workspaceWrite?.protectionReleased === true && value;
  }, 90000);
  assert.equal(finished.task.verification.status, 'PASSED'); assert.equal(finished.task.review.status, 'APPROVED');
  assert.equal(finished.task.mcpBudget.usedCalls, expectedMcpCalls); assert.equal(finished.mcpOperations.length, expectedMcpCalls);
  if (expectedMcpCalls) { assert.equal(finished.mcpOperations[0].state, 'ACKNOWLEDGED'); assert.equal(finished.mcpOperations[0].stopState, 'CONFIRMED'); }
  return finished;
}
async function finishRejectedTask(task, marker) {
  const rejected = await until('原服务门拒绝后保留等待输入并完成根收尾', async () => {
    const value = await facts(task.id); if (['FAILED', 'UNKNOWN', 'CANCELLED', 'AWAITING_ACCEPTANCE', 'COMPLETED'].includes(value.task.state)) throw new Error(`${marker}: ${value.task.state}: ${value.task.error}`);
    return value.task.state === 'WAITING_INPUT' && value.executions.find(item => item.id === value.task.taskExecutionId)?.state === 'WAITING_INPUT'
      && value.actions.find(item => item.id === value.task.dispatchActionId)?.state === 'SETTLED' && value.task.workspaceWrite?.protectionReleased === true && value;
  });
  assert.match(rejected.task.error, /MCP.*未核对动作/); assert.equal(rejected.task.mcpBudget.usedCalls, 0); assert.equal(rejected.task.mcpBudget.committedDurationMs, 0);
  assert.equal(rejected.mcpOperations.length, 0); assert.deepEqual(rejected.task.mcpAuthorization, task.mcpAuthorization); assert.equal(businessCalls(marker).length, 0);
  const originalInstruction = modelCalls.filter(call => call.marker === marker && call.toolCallId); assert.equal(originalInstruction.length, 1);
  const originalRequest = rejected.requests.find(request => request.inputDigest === originalInstruction[0].inputDigest); assert.ok(originalRequest); assert.equal(originalRequest.state, 'SUCCEEDED');
  assert.ok(rejected.task.budget.usedCalls >= 1, 'Obtaining the original tool instruction remains a committed model request');
  assert.equal(modelCalls.some(call => call.marker === marker && call.stage === 'REVIEW'), false);
  return rejected;
}

async function openProductionPanel() {
  if (!web.listening) await new Promise(done => web.listen(0, '127.0.0.1', done));
  browser = await chromium.launch({ headless: true, ...(process.env.PLAYWRIGHT_CHANNEL ? { channel: process.env.PLAYWRIGHT_CHANNEL } : windows ? { channel: 'msedge' } : {}) });
  page = await browser.newPage({ viewport: { width: 1440, height: 1000 } }); page.on('pageerror', error => pageErrors.push(error.message));
  page.on('request', request => { const url = new URL(request.url()); if (url.pathname.startsWith('/service/api/')) browserRequests.push({ method: request.method(), path: url.pathname + url.search, authorized: request.headers().authorization === `Bearer ${token}` }); });
  page.on('response', response => { const path = new URL(response.url()).pathname; if (productionFiles.has(path)) productionResponses.push({ path, status: response.status() }); });
  await page.goto(`http://127.0.0.1:${web.address().port}`); await page.getByRole('button', { name: '连接设置', exact: true }).click();
  assert.equal(await page.getByLabel('本机核心地址', { exact: true }).inputValue(), '/service'); await page.getByLabel('访问令牌', { exact: true }).fill(token);
  await page.getByRole('button', { name: '连接并验证', exact: true }).click(); await page.getByRole('dialog').waitFor({ state: 'hidden' });
  await page.getByRole('button', { name: '本地核心已连接', exact: true }).waitFor(); await page.getByRole('button', { name: '资源与设置', exact: true }).click(); await page.getByRole('button', { name: '资源与运行状态', exact: true }).click();
  panel = page.getByRole('region', { name: '资源持有与等待', exact: true }); externalPanel = panel.getByRole('region', { name: '外部等待与保护', exact: true });
}

async function captureProductionState(name, verifySnapshot, identifiersByGroup) {
  const refresh = panel.getByRole('button', { name: '刷新资源快照', exact: true });
  const identifiers = Object.entries(identifiersByGroup).map(([group, id]) =>
    externalPanel.getByRole('region', { name: group, exact: true }).getByText(id, { exact: true }).first());
  for (const width of [1440, 430]) {
    await page.setViewportSize({ width, height: 1000 });
    await expect(refresh).toBeEnabled();
    const response = page.waitForResponse(value => new URL(value.url()).pathname === '/service/api/resources/external-waits' && value.status() === 200);
    await refresh.click();
    const snapshot = await (await response).json();
    verifySnapshot(snapshot);
    // 刷新会卸载上一份快照。等目标分组和原编号渲染完成后再展开这一版的明细。
    await expect(refresh).toBeEnabled();
    await expect(externalPanel).toBeVisible();
    for (const identifier of identifiers) await expect(identifier).toBeAttached();
    for (const summary of await externalPanel.locator('details > summary').all()) if (!await summary.evaluate(element => element.parentElement.open)) await summary.click();
    for (const identifier of identifiers) await expect(identifier).toBeVisible();
    assert.equal(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth), true);
    const file = `${name}-${width}.png`; await page.screenshot({ path: join(evidence, file), fullPage: true }); screenshots.push({ file, width, coreNumber: current.number, sha256: hash(readFileSync(join(evidence, file))) }); save(`${name}-${width}.json`, snapshot);
  }
}

async function checkOriginalProcesses(firstCore) {
  const recoveryBefore = await api('/process-recovery'), processChecks = [];
  for (const session of recoveryBefore.sessions) {
    assert.equal(session.ownerCorePid, firstCore.identity.pid, 'Only the dedicated previous core may be reconciled');
    remember(session); for (const item of session.recordedProcesses || []) remember(item);
    const initial = await api(`/process-recovery/${session.id}`); let stopped = initial;
    if (!initial.observedProcessesStopped) { await api(`/process-recovery/${session.id}/stop`, {}); stopped = await until('原已记录进程实际停止', async () => { const value = await api(`/process-recovery/${session.id}`); return value.observedProcessesStopped && value; }); }
    const independent = [];
    for (const identity of stopped.recordedProcesses || []) if (identity.pid > 0 && identity.processStartedAt) { remember(identity); const observed = probe('inspect', identity); assert.equal(observed.originalStopped, true); independent.push(observed); }
    const reconciled = await api(`/process-recovery/${session.id}/reconcile`, { processesStopped: true, coverageChecked: true,
      note: `Dedicated core ${firstCore.identity.pid} exited naturally. Original Worker and the returned PID/birth identities were independently checked. This fixture used only its recorded local verification commands and HTTP clients; bounded history and any omitted descendants remain outside individual probe coverage. Local HTTP closure does not prove remote effect cessation.` });
    processChecks.push({ initial, stopped, independent, reconciled, individualProbeScope: 'RETURNED_RECORDED_IDENTITIES_ONLY' });
  }
  const workerProbe = probe('inspect', firstCore.worker); assert.equal(workerProbe.originalStopped, true);
  const workerSession = await api(`/process-recovery/${firstCore.worker.processSessionId}`); assert.equal(workerSession.pid, firstCore.worker.pid); assert.equal(workerSession.processStartedAt, firstCore.worker.processStartedAt); assert.equal(workerSession.observedProcessesStopped, true);
  const recoveryAfter = await api('/process-recovery'); assert.equal(recoveryAfter.dispatchAllowed, true);
  const value = { recoveryBefore, processChecks, workerProbe, workerSession, recoveryAfter, pendingSessionReconcileBranchExercised: processChecks.length > 0,
    independentScope: 'OLD_CORE_OLD_WORKER_AND_RETURNED_RECORDED_IDENTITIES_ONLY; NOT_ALL_HISTORICAL_DESCENDANTS' };
  save('original-process-stop-and-coverage.json', value); return value;
}

const segmentContract = {
  serviceHolders: ['LOCAL_MCP_SERVICE_HOLDERS', 'REGISTERED_LIFECYCLE_OBSERVATIONS'],
  serviceWaiters: ['LOCAL_MCP_SERVICE_WAITERS', 'REGISTERED_LIFECYCLE_OBSERVATIONS'],
  retainedTransports: ['LOCAL_MCP_RETAINED_TRANSPORTS', 'LAST_RECORDED_LOCAL_STOP_FACTS'],
  mcpGates: ['PERSISTED_MCP_OPERATION_GATES', 'ORIGINAL_PERSISTED_OPERATION_STATE'],
  processGates: ['PERSISTED_PROCESS_RECOVERY_CANDIDATES', 'PERSISTED_RECORDS_ONLY_OS_NOT_PROBED'],
  workspaceProtections: ['PERSISTED_WORKSPACE_WRITE_PROTECTIONS', 'PERSISTED_PROTECTION_AND_HISTORICAL_GRANT_ONLY']
};
const sourceStrings = ['taskId', 'projectId', 'rootTaskId', 'taskExecutionId', 'dispatchActionId', 'workspaceWriteLeaseId', 'agentRunId', 'modelRequestId', 'toolCallId', 'actorKind', 'teamId', 'subtaskId',
  'parentRunId', 'definitionId', 'workflowRunId', 'workflowNodeId', 'workflowNodeAttemptId', 'sessionId', 'workerLeaseId', 'workerId', 'executionNodeId', 'repositoryBindingId', 'deployment', 'processStartedAt', 'operationId', 'serverId', 'serverIdentity'];
const sourceIntegers = ['definitionVersion', 'bindingVersion', 'depth', 'workerEpoch', 'executorPid', 'corePid'];
function requireSource(source) {
  assert.ok(source && typeof source === 'object' && !Array.isArray(source)); assert.equal(typeof source.taskId, 'string'); assert.equal(typeof source.projectId, 'string');
  for (const [key, value] of Object.entries(source)) {
    assert.ok(sourceStrings.includes(key) || sourceIntegers.includes(key), `Unexpected source field ${key}`);
    if (sourceStrings.includes(key)) assert.equal(typeof value, 'string', `Original source ${key} must retain its string type`);
    else assert.ok(Number.isSafeInteger(value), `Original source ${key} must retain its integer type`);
  }
}
function requireExternal(snapshot, limit = 50) {
  assert.equal(snapshot.protocolVersion, 1); assert.equal(snapshot.scope, 'LOCAL_MCP_WAITS_AND_PERSISTED_GATES'); assert.equal(snapshot.limit, limit);
  assert.ok(snapshot.coreSessionId); assert.ok(Number.isFinite(Date.parse(snapshot.capturedAt)));
  assert.deepEqual(snapshot.coverage, { atomicAcrossSegments: false, atomicWithServerLock: false, volatileWaitsRestored: false,
    osProcessesProbed: false, workspaceLocksProbed: false, remoteInternalsObserved: false, cycleDetectionScope: 'RESOURCE_MANAGER_ONLY' });
  assert.deepEqual(Object.keys(snapshot.segments).sort(), Object.keys(segmentContract).sort());
  const identityFields = { serviceHolders: 'invocationId', serviceWaiters: 'invocationId', retainedTransports: 'invocationId', mcpGates: 'operationId', processGates: 'processSessionId', workspaceProtections: 'workspaceWriteLeaseId' };
  for (const [name, [scope, coverage]] of Object.entries(segmentContract)) {
    const segment = snapshot.segments[name]; assert.equal(segment.scope, scope); assert.equal(segment.coverage, coverage); assert.ok(Number.isFinite(Date.parse(segment.capturedAt)));
    assert.ok(Array.isArray(segment.items));
    assert.ok(Number.isInteger(segment.total) && segment.total >= 0); assert.equal(segment.returned, segment.items.length); assert.equal(segment.returned, Math.min(limit, segment.total)); assert.equal(segment.hasMore, segment.total > segment.returned);
    if (['serviceHolders', 'serviceWaiters'].includes(name)) assert.ok(Number.isInteger(segment.transitionCount) && segment.transitionCount >= 0);
    const itemIds = [];
    for (const item of segment.items) {
      requireSource(item.source); const itemId = item[identityFields[name]]; assert.ok(typeof itemId === 'string' && itemId); itemIds.push(itemId);
      if (['serviceHolders', 'serviceWaiters', 'retainedTransports', 'mcpGates'].includes(name)) {
        assert.ok(item.serverConfigVersion === null || Number.isSafeInteger(item.serverConfigVersion)); assert.equal(typeof item.serverId, 'string'); assert.equal(typeof item.serverIdentity, 'string');
      }
      if (['serviceHolders', 'serviceWaiters', 'retainedTransports'].includes(name)) {
        assert.ok(['PROBE', 'INTERACTIVE', 'FIXED_TASK'].includes(item.invocationKind)); assert.equal(item.owner.ownerId, `mcp-invocation:${item.invocationId}`);
        for (const key of ['ownerId', 'taskId', 'taskExecutionId', 'agentRunId', 'operationId']) assert.equal(typeof item.owner[key], 'string');
      }
      if (name === 'serviceWaiters') { assert.equal(item.operationId, ''); assert.equal(item.resourceLease, null); }
      if (name === 'retainedTransports') { assert.equal(item.closeRequested, true); assert.equal(typeof item.stopConfirmed, 'boolean'); assert.equal(item.capacityReleased, false); }
      if (name === 'mcpGates') assert.ok(['PREPARED', 'DISPATCHED', 'UNKNOWN'].includes(item.state));
      if (name === 'processGates') {
        assert.ok(Number.isSafeInteger(item.recordedProcessCount) && item.recordedProcessCount >= 0); assert.ok(Array.isArray(item.recordedProcesses));
        assert.equal(item.recordedProcesses.length, Math.min(50, item.recordedProcessCount)); assert.equal(item.processesTruncated, item.recordedProcessCount > item.recordedProcesses.length);
        assert.ok(item.observedProcessesStopped === null || typeof item.observedProcessesStopped === 'boolean');
      }
      if (name === 'workspaceProtections') assert.equal(item.protectionReleased, false);
    }
    assert.equal(new Set(itemIds).size, itemIds.length, `${name} must not duplicate a returned identity`);
  }
  assert.equal(snapshot.segments.serviceHolders.transitionCount, snapshot.segments.serviceWaiters.transitionCount);
  assert.equal(snapshot.segments.serviceHolders.capturedAt, snapshot.segments.serviceWaiters.capturedAt);
  assert.equal(JSON.stringify(snapshot).includes('EXTERNAL_WAITS_'), false, 'Free-text fixed arguments must not leak into diagnostic projections');
  assert.equal(Object.hasOwn(snapshot, 'admissionBlocks'), false); assert.equal(Object.hasOwn(snapshot.segments, 'admissionBlocks'), false);
  return snapshot;
}
async function external(limit = 50) { return requireExternal(await api(`/resources/external-waits?limit=${limit}`), limit); }
function holderFor(snapshot, task) { return snapshot.segments.serviceHolders.items.find(item => item.source.taskId === task.id); }
function waiterFor(snapshot, task) { return snapshot.segments.serviceWaiters.items.find(item => item.source.taskId === task.id); }

function assertInvocationSource(invocation, taskFacts, marker, operation) {
  assert.equal(invocation.invocationKind, 'FIXED_TASK'); assert.equal(invocation.serverId, server.id); assert.equal(invocation.serverIdentity, server.identity);
  assert.equal(invocation.serverConfigVersion, taskFacts.task.mcpAuthorization.bindings[0].configVersion); assert.equal(invocation.serverConfigVersion, server.version);
  assert.equal(invocation.owner.ownerId, `mcp-invocation:${invocation.invocationId}`); assert.equal(invocation.owner.taskId, taskFacts.task.id);
  assert.equal(invocation.owner.taskExecutionId, taskFacts.task.taskExecutionId); assert.equal(invocation.source.taskId, taskFacts.task.id); assert.equal(invocation.source.projectId, project.id);
  assert.equal(invocation.source.taskExecutionId, taskFacts.task.taskExecutionId); assert.equal(invocation.source.dispatchActionId, taskFacts.task.dispatchActionId);
  assert.equal(invocation.source.workspaceWriteLeaseId, taskFacts.task.workspaceWriteLeaseId); assert.equal(invocation.source.workerId, current.worker.id);
  assert.equal(invocation.source.executorPid, current.worker.pid); assert.equal(invocation.source.processStartedAt, current.worker.processStartedAt);
  assert.equal(invocation.source.workerEpoch, current.worker.epoch); assert.equal(invocation.source.corePid, current.identity.pid);
  assert.ok(invocation.source.workerLeaseId); assert.equal(invocation.owner.agentRunId, invocation.source.agentRunId);
  const run = taskFacts.agentRuns.find(item => item.id === invocation.source.agentRunId), request = taskFacts.requests.find(item => item.id === invocation.source.modelRequestId);
  const wire = modelCalls.find(item => item.marker === marker && item.toolCallId === invocation.source.toolCallId);
  assert.ok(run && request && wire); assert.equal(run.taskId, taskFacts.task.id); assert.equal(request.agentRunId, run.id); assert.equal(request.state, 'SUCCEEDED');
  assert.equal(request.inputDigest, wire.inputDigest); assert.equal(request.inputBytes, wire.inputBytes); assert.equal(request.workerLeaseId, invocation.source.workerLeaseId);
  assert.equal(invocation.source.toolCallId, `external-waits-${marker.toLowerCase()}`);
  if (operation) {
    assert.equal(invocation.operationId, operation.id); assert.equal(invocation.owner.operationId, operation.id);
    assert.equal(operation.configVersion, invocation.serverConfigVersion);
    for (const [key, value] of Object.entries(invocation.source)) assert.deepEqual(operation[key], value, `Original MCP source ${key} must match the trusted invocation`);
  }
  return { run, request, wire };
}
function assertHolder(snapshot, taskFacts, marker) {
  const holder = holderFor(snapshot, taskFacts.task), operation = taskFacts.mcpOperations.find(item => item.id === holder?.operationId);
  assert.ok(holder?.resourceLease && operation); assertInvocationSource(holder, taskFacts, marker, operation);
  assert.equal(operation.state, 'DISPATCHED'); assert.equal(operation.dispatchState, 'SENT'); assert.equal(operation.serverId, server.id); assert.equal(operation.identity, server.identity);
  assert.deepEqual(holder.resourceLease.owner, holder.owner); assert.deepEqual(holder.resourceLease.resources, { tool: 1, [`mcp:${server.id}`]: 1 });
  const wire = businessCalls(marker); assert.equal(wire.length, 1); assert.ok(wire[0].heldAt); assert.equal(wire[0].finishedAt, undefined); assert.ok(wire[0].sessionId);
  assert.ok(wire[0].inputBytes > 0); assert.equal(mcpWire.filter(item => item.initializedSessionId === wire[0].sessionId && item.responseStatus === 200).length, 1);
  assert.ok(mcpWire.some(item => item.method === 'tools/list' && item.sessionId === wire[0].sessionId && item.responseStatus === 200));
  assert.equal(operation.argumentHash, hash(JSON.stringify({ text: `EXTERNAL_WAITS_${marker}` })));
  return { holder, operation, wire: wire[0] };
}
async function heldFacts(task, marker) {
  return until(`原 ${marker} 已完整到达 MCP 响应门`, async () => {
    const snapshot = await external(), value = await facts(task.id), holder = holderFor(snapshot, task);
    if (['FAILED', 'UNKNOWN', 'WAITING_INPUT', 'CANCELLED'].includes(value.task.state)) throw new Error(`${marker}: ${value.task.state}: ${value.task.error}`);
    if (!holder?.resourceLease || !held.has(marker) || !value.mcpOperations.some(item => item.id === holder.operationId && item.state === 'DISPATCHED')) return false;
    const original = assertHolder(snapshot, value, marker), resources = await api('/resources?limit=50');
    assert.deepEqual(resources.holders.items.find(item => item.leaseId === original.holder.resourceLease.leaseId), original.holder.resourceLease);
    assert.equal(value.task.mcpBudget.usedCalls, 1); assert.equal(value.task.mcpBudget.committedDurationMs, 60000);
    return { facts: value, snapshot, resources, ...original };
  });
}
async function waitingFacts(task, marker, originalHolder) {
  return until(`原 ${marker} 实际等待相同服务锁`, async () => {
    const snapshot = await external(), value = await facts(task.id), waiter = waiterFor(snapshot, task);
    if (['FAILED', 'UNKNOWN', 'WAITING_INPUT', 'CANCELLED'].includes(value.task.state)) throw new Error(`${marker}: ${value.task.state}: ${value.task.error}`);
    if (!waiter) return false;
    assertInvocationSource(waiter, value, marker); assert.equal(waiter.operationId, ''); assert.equal(waiter.owner.operationId, ''); assert.equal(waiter.resourceLease, null);
    assert.equal(waiter.holderInvocationId, originalHolder.invocationId); assert.ok(waiter.waitingSince); assert.notEqual(waiter.invocationId, originalHolder.invocationId);
    assert.equal(value.mcpOperations.length, 0); assert.equal(value.task.mcpBudget.usedCalls, 0); assert.equal(value.task.mcpBudget.committedDurationMs, 0); assert.equal(businessCalls(marker).length, 0);
    assert.deepEqual(holderFor(snapshot, taskByMarker.get(marker.replace('_WAITER', '_HOLDER'))), originalHolder);
    const resources = await api('/resources?limit=50');
    assert.equal(resources.holders.items.some(item => item.owner.taskId === task.id && (item.resources.model || item.resources.process || item.resources[`route:${task.routeId}`])), false, 'The actual waiter must release its prior model/route capacity');
    return { facts: value, snapshot, resources, waiter };
  });
}
function assertOriginalGate(snapshot, originalFacts, operation) {
  requireExternal(snapshot);
  const gate = snapshot.segments.mcpGates.items.find(item => item.operationId === operation.id), protection = snapshot.segments.workspaceProtections.items.find(item => item.workspaceWriteLeaseId === originalFacts.task.workspaceWriteLeaseId);
  assert.ok(gate && protection); assert.equal(gate.serverId, server.id); assert.equal(gate.serverIdentity, operation.identity); assert.equal(gate.state, 'UNKNOWN'); assert.equal(gate.dispatchState, 'UNKNOWN');
  assert.equal(gate.serverConfigVersion, operation.configVersion); assert.ok(Number.isSafeInteger(operation.configVersion));
  assert.equal(gate.stopState, originalFacts.mcpOperations[0].stopState); assert.equal(gate.source.taskId, originalFacts.task.id); assert.equal(gate.source.modelRequestId, operation.modelRequestId); assert.equal(gate.source.toolCallId, operation.toolCallId);
  for (const [key, value] of Object.entries(gate.source)) assert.deepEqual(originalFacts.mcpOperations[0][key], value, `Gate source ${key} must come from the original persisted operation`);
  assert.equal(protection.protectionReleased, false); assert.equal(protection.state, originalFacts.task.workspaceWrite.state); assert.equal(protection.source.taskId, originalFacts.task.id); assert.equal(protection.source.taskExecutionId, originalFacts.task.taskExecutionId);
  for (const key of ['scopePath', 'scopeKey', 'ownerCoreSessionId', 'ownerCorePid', 'ownerCoreStartedAt', 'createdAt', 'grantedAt']) assert.deepEqual(protection[key], originalFacts.task.workspaceWrite[key]);
  return { gate, protection };
}
async function exportTask(task, name) {
  const response = await fetch(`${baseUrl}/api/tasks/${task.id}/export`, { headers: { Authorization: `Bearer ${token}` }, signal: AbortSignal.timeout(15000) }); assert.equal(response.status, 200);
  const bytes = Buffer.from(await response.arrayBuffer()); writeFileSync(join(evidence, name), bytes, { flag: 'wx' });
  return { file: name, bytes: bytes.length, sha256: hash(bytes), mcpOperations: JSON.parse(zipEntry(bytes, 'mcp-operations.json').toString('utf8')), workspaceWriteLeases: JSON.parse(zipEntry(bytes, 'workspace-write-leases.json').toString('utf8')) };
}

try {
  phase = 'independent PID and birth probe'; mkdirSync(join(directory, 'probe-classes'));
  execFileSync(join(javaRoot, 'bin', windows ? 'javac.exe' : 'javac'), ['-encoding', 'UTF-8', '-d', join(directory, 'probe-classes'), join(root, 'tools/ProcessRecoveryProbe.java')], { encoding: 'utf8', windowsHide: true, timeout: 30000 });
  save('process-probe-classes.json', files(join(directory, 'probe-classes')).map(file => ({ file, sha256: hash(readFileSync(join(directory, 'probe-classes', file))) })));
  await new Promise(done => model.listen(0, '127.0.0.1', done)); await new Promise(done => mcp.listen(0, '127.0.0.1', done));
  const firstCore = await startCore();
  const source = join(directory, '中文 空格 external waits project'); mkdirSync(source);
  writeFileSync(join(source, '.gitattributes'), '* text eol=lf\n'); writeFileSync(join(source, 'original.txt'), 'original external waits fixture\n');
  writeFileSync(join(source, 'verify.mjs'), "import assert from 'node:assert/strict'; import {readFileSync} from 'node:fs'; assert.equal(process.env.WORKBENCH_TOKEN, undefined); assert.equal(readFileSync('original.txt','utf8'), 'original external waits fixture\\n'); console.log('original external waits verified');\n");
  const git = (...args) => execFileSync('git', ['-c', 'core.hooksPath=/dev/null', '-c', 'core.autocrlf=false', '-C', source, ...args], { encoding: 'utf8', windowsHide: true, timeout: 20000 });
  for (const args of [['init', '-b', 'main'], ['config', 'user.name', 'External waits HTTP fixture'], ['config', 'user.email', 'external-waits@example.invalid'], ['add', '.'], ['commit', '-m', 'Original external waits fixture']]) git(...args);
  const sourceBefore = { head: git('rev-parse', 'HEAD').trim(), indexSha256: hash(readFileSync(join(source, '.git/index'))), originalSha256: hash(readFileSync(join(source, 'original.txt'))) };
  project = await api('/projects', { path: source });
  server = await api('/mcp/servers', { name: 'Actual external-waits MCP HTTP fixture', transport: 'HTTP', url: `http://127.0.0.1:${mcp.address().port}/mcp`, enabled: true, projectIds: [project.id], allowedTools: ['echo'] });
  discovery = await api(`/mcp/servers/${server.id}/probe`, {}); assert.equal(discovery.available, true);
  for (const marker of markers) await createTask(marker);
  assert.equal(new Set([...taskByMarker.values()].map(task => task.routeId)).size, markers.length);
  save('original-fixed-authorizations-and-draft-tasks.json', { sourceBefore, server, discovery, tasks: [...taskByMarker.entries()] });

  phase = 'HTTP authentication, scope and explicit segmented coverage';
  const unauthorized = await fetch(`${baseUrl}/api/resources/external-waits?limit=50`, { signal: AbortSignal.timeout(5000) }); assert.equal(unauthorized.status, 401);
  const originRejected = await fetch(`${baseUrl}/api/resources/external-waits?limit=50`, { headers: { Authorization: `Bearer ${token}`, Origin: 'https://external.example.invalid' }, signal: AbortSignal.timeout(5000) }); assert.equal(originRejected.status, 403);
  const access = await api('/mcp/access', { projectId: project.id }); secrets.add(access.token);
  const projectTokenRejected = await fetch(`${baseUrl}/api/resources/external-waits?limit=50`, { headers: { Authorization: `Bearer ${access.token}` }, signal: AbortSignal.timeout(5000) }); assert.equal(projectTokenRejected.status, 401);
  await api('/resources/external-waits?limit=0', undefined, 400); await api('/resources/external-waits?limit=201', undefined, 400);
  await api('/resources/external-waits?limit=invalid', undefined, 400); await api('/resources/external-waits?limit=1.5', undefined, 400);
  const noStore = await fetch(`${baseUrl}/api/resources/external-waits?limit=50`, { headers: { Authorization: `Bearer ${token}` }, signal: AbortSignal.timeout(5000) }); assert.equal(noStore.status, 200); assert.equal(noStore.headers.get('cache-control'), 'no-store');
  requireExternal(await noStore.json()); await external(1); await external(200);
  save('external-http-authorization-and-scope.json', { unauthorizedStatus: unauthorized.status, foreignOriginStatus: originRejected.status, projectTokenStatus: projectTokenRejected.status, cacheControl: noStore.headers.get('cache-control'), snapshot: await external() });
  pass('Authenticated read-only HTTP exposed exactly six independently sampled segments without claiming atomicity or OS probes');
  await openProductionPanel();

  phase = 'cancel only the original service waiter';
  const cancelA = taskByMarker.get('CANCEL_HOLDER'), cancelB = taskByMarker.get('CANCEL_WAITER');
  await api(`/tasks/${cancelA.id}/approve`, {}); const cancelHolder = await heldFacts(cancelA, 'CANCEL_HOLDER');
  await api(`/tasks/${cancelB.id}/approve`, {}); const cancelWaiter = await waitingFacts(cancelB, 'CANCEL_WAITER', cancelHolder.holder);
  const wireAtCancellation = mcpWire.length, budgetAtCancellation = clone(cancelWaiter.facts.task.mcpBudget), holderIdentity = clone(cancelHolder.holder);
  save('cancel-original-holder-and-waiter.json', { holder: cancelHolder, waiter: cancelWaiter, wireAtCancellation });
  await api(`/tasks/${cancelB.id}/cancel`, {});
  const cancelled = await until('原服务 waiter 取消并完成根收尾', async () => {
    const value = await facts(cancelB.id), snapshot = await external();
    return value.task.state === 'CANCELLED' && value.actions.find(item => item.id === value.task.dispatchActionId)?.state === 'SETTLED' && !waiterFor(snapshot, cancelB) && { facts: value, snapshot };
  });
  assert.deepEqual(cancelled.facts.task.mcpBudget, budgetAtCancellation); assert.equal(cancelled.facts.mcpOperations.length, 0); assert.equal(businessCalls('CANCEL_WAITER').length, 0); assert.equal(mcpWire.length, wireAtCancellation);
  assert.deepEqual(holderFor(cancelled.snapshot, cancelA), holderIdentity); assert.equal(held.get('CANCEL_HOLDER').response.destroyed, false); assert.equal(held.get('CANCEL_HOLDER').response.writableEnded, false);
  const stillHeld = await heldFacts(cancelA, 'CANCEL_HOLDER'); assert.deepEqual(stillHeld.holder.resourceLease, cancelHolder.holder.resourceLease); assert.equal(stillHeld.wire.sessionId, cancelHolder.wire.sessionId);
  save('cancel-only-waiter-original-holder-preserved.json', { cancelled, holder: stillHeld, originalWaiterInvocationId: cancelWaiter.waiter.invocationId, wireAtCancellation, wireAfterCancellation: mcpWire.length });
  pass('Cancelling the actual service waiter preserved its MCP budget and sent no MCP HTTP while retaining the original holder, lease and observed transport session');
  held.get('CANCEL_HOLDER').release('respond'); const cancelAFinished = await finishTask(cancelA, 1); save('cancel-scenario-original-holder-settled.json', cancelAFinished);

  phase = 'same original waiter continues after real holder response';
  const continueA = taskByMarker.get('CONTINUE_HOLDER'), continueB = taskByMarker.get('CONTINUE_WAITER');
  await api(`/tasks/${continueA.id}/approve`, {}); const continueHolder = await heldFacts(continueA, 'CONTINUE_HOLDER');
  await api(`/tasks/${continueB.id}/approve`, {}); const continueWaiter = await waitingFacts(continueB, 'CONTINUE_WAITER', continueHolder.holder);
  const beforeRead = { holder: stableBudget(await facts(continueA.id)), waiter: stableBudget(await facts(continueB.id)), wireCount: mcpWire.length };
  await external(1); await external(50); const afterRead = { holder: stableBudget(await facts(continueA.id)), waiter: stableBudget(await facts(continueB.id)), wireCount: mcpWire.length }; assert.deepEqual(afterRead, beforeRead);
  await captureProductionState('actual-holder-and-waiter', snapshot => {
    requireExternal(snapshot); assert.deepEqual(holderFor(snapshot, continueA), continueHolder.holder); assert.deepEqual(waiterFor(snapshot, continueB), continueWaiter.waiter);
  }, { 'MCP 服务持有': continueHolder.holder.invocationId, 'MCP 服务等待': continueWaiter.waiter.invocationId });
  const afterScreenshots = { holder: stableBudget(await facts(continueA.id)), waiter: stableBudget(await facts(continueB.id)), wireCount: mcpWire.length }; assert.deepEqual(afterScreenshots, beforeRead);
  save('continue-original-waiter-and-readonly-observation.json', { holder: continueHolder, waiter: continueWaiter, beforeRead, afterRead, afterScreenshots });
  held.get('CONTINUE_HOLDER').release('respond'); const acquired = await heldFacts(continueB, 'CONTINUE_WAITER');
  assert.equal(acquired.holder.invocationId, continueWaiter.waiter.invocationId);
  for (const [key, value] of Object.entries(continueWaiter.waiter.source)) assert.deepEqual(acquired.holder.source[key], value, `The identical waiter must retain its original ${key}`);
  for (const key of Object.keys(acquired.holder.source)) if (!Object.hasOwn(continueWaiter.waiter.source, key)) assert.equal(key, 'serverId', 'Only the newly persisted MCP server provenance may enrich the original waiting source');
  assert.notEqual(acquired.holder.resourceLease.leaseId, continueHolder.holder.resourceLease.leaseId); assert.equal(businessCalls('CONTINUE_WAITER').length, 1); assert.equal(waiterFor(acquired.snapshot, continueB), undefined);
  save('same-original-waiter-now-holds-after-real-response.json', { originallyWaiting: continueWaiter, acquired });
  held.get('CONTINUE_WAITER').release('respond'); const [continueAFinished, continueBFinished] = await Promise.all([finishTask(continueA, 1), finishTask(continueB, 1)]);
  save('continue-both-original-roots-settled.json', { first: continueAFinished, second: continueBFinished, snapshot: await external() });
  pass('The identical actual waiter invocation obtained the service after the original response and completed exactly one business request');
  pass('Production Web displayed real holder and waiter sources at 1440 and 430 pixels; diagnostic GETs changed no operation, MCP budget or business HTTP');

  phase = 'original request received then response lost, with a real successor waiting';
  const unknownA = taskByMarker.get('UNKNOWN_HOLDER'), unknownB = taskByMarker.get('UNKNOWN_WAITER');
  await api(`/tasks/${unknownA.id}/approve`, {}); const unknownHolder = await heldFacts(unknownA, 'UNKNOWN_HOLDER'); originalOperation = clone(unknownHolder.operation);
  await api(`/tasks/${unknownB.id}/approve`, {}); const unknownWaiter = await waitingFacts(unknownB, 'UNKNOWN_WAITER', unknownHolder.holder);
  save('unknown-original-received-request-and-real-waiter.json', { holder: unknownHolder, waiter: unknownWaiter, receivedBusinessWire: businessCalls('UNKNOWN_HOLDER') });
  held.get('UNKNOWN_HOLDER').release('disconnect');
  unknownBefore = await until('原 MCP 与根任务保留 UNKNOWN 和写保护', async () => {
    const value = await facts(unknownA.id); return value.task.state === 'UNKNOWN' && value.mcpOperations[0]?.state === 'UNKNOWN' && value.mcpOperations[0]?.dispatchState === 'UNKNOWN'
      && value.task.workspaceWrite?.state === 'UNKNOWN' && value.task.workspaceWrite?.protectionReleased === false
      && value.executions.find(item => item.id === value.task.taskExecutionId)?.state === 'UNKNOWN'
      && value.actions.find(item => item.id === value.task.dispatchActionId)?.state === 'UNKNOWN' && value;
  });
  const rejectedOriginalWaiter = await finishRejectedTask(unknownB, 'UNKNOWN_WAITER'), unknownSnapshot = await external(); assertOriginalGate(unknownSnapshot, unknownBefore, originalOperation);
  const originalModelLeaseSnapshot = await readModelRequestLeaseSnapshot(api, unknownA.id); assert.equal(originalModelLeaseSnapshot.reservations.total, 0, 'The original MCP UNKNOWN followed complete model tool-call responses');
  assert.equal(waiterFor(unknownSnapshot, unknownB), undefined); assert.equal(holderFor(unknownSnapshot, unknownA), undefined); assert.equal(businessCalls('UNKNOWN_WAITER').length, 0); assert.equal(businessCalls('UNKNOWN_HOLDER').length, 1);
  assert.equal(businessCalls('UNKNOWN_HOLDER')[0].responseBytes, 0); assert.ok(businessCalls('UNKNOWN_HOLDER')[0].disconnectedAt);
  save('unknown-original-gate-writer-and-rejected-successor.json', { original: unknownBefore, successor: rejectedOriginalWaiter, snapshot: unknownSnapshot, originalWaiterInvocationId: unknownWaiter.waiter.invocationId });
  pass('The fully received business request became UNKNOWN after its response socket closed; the real successor sent no business action and retained zero MCP commitment');

  phase = 'natural old-core stop and same-data true restart'; await browser.close(); browser = undefined; await stopCore(firstCore); const secondCore = await startCore();
  assert.notDeepEqual(secondCore.identity, firstCore.identity); assert.notEqual(secondCore.worker.id, firstCore.worker.id);
  const restarted = await facts(unknownA.id), restartedSnapshot = await external();
  assert.equal(restarted.task.state, 'UNKNOWN'); assert.deepEqual(restarted.task.budget, unknownBefore.task.budget); assert.deepEqual(restarted.task.mcpBudget, unknownBefore.task.mcpBudget);
  assert.deepEqual(restarted.requests.map(item => [item.id, item.state]), unknownBefore.requests.map(item => [item.id, item.state]));
  assert.equal(restarted.mcpOperations[0].id, originalOperation.id); assert.equal(restarted.mcpOperations[0].modelRequestId, originalOperation.modelRequestId); assert.equal(restarted.mcpOperations[0].toolCallId, originalOperation.toolCallId); assert.equal(restarted.mcpOperations[0].argumentHash, originalOperation.argumentHash);
  assertOriginalGate(restartedSnapshot, restarted, originalOperation);
  for (const name of ['serviceHolders', 'serviceWaiters', 'retainedTransports']) assert.equal(restartedSnapshot.segments[name].total, 0, 'Restart must not fabricate old volatile Java invocations or transports');
  const restartedResources = await api('/resources?limit=50'), restartedModelLeaseSnapshot = await readModelRequestLeaseSnapshot(api, unknownA.id);
  assert.equal(restartedResources.holders.items.some(item => item.leaseId === unknownHolder.holder.resourceLease.leaseId || (item.owner.ownerId === unknownHolder.holder.owner.ownerId && item.resources[`mcp:${server.id}`])), false, 'Restart must not fabricate an old volatile MCP capacity lease');
  assert.equal(restartedModelLeaseSnapshot.reservations.total, 0, 'Completed model responses cannot become invented remote UNKNOWN reservations');
  save('restarted-original-persisted-gates-without-volatile-restoration.json', { original: restarted, snapshot: restartedSnapshot, originalModelLeaseSnapshot, restartedModelLeaseSnapshot, restartedResources, previousCore: firstCore.identity, previousWorker: firstCore.worker, currentCore: secondCore.identity, currentWorker: secondCore.worker });
  const processEvidence = await checkOriginalProcesses(firstCore);
  pass('A new production core on the identical DATA_DIR preserved the original UNKNOWN action, budgets and writer; old volatile locks and MCP capacity were not invented');

  phase = 'new authorized task still rejected before original effect reconciliation';
  const blocked = taskByMarker.get('RESTART_BLOCKED'); await api(`/tasks/${blocked.id}/approve`, {}); const blockedFacts = await finishRejectedTask(blocked, 'RESTART_BLOCKED');
  assert.equal(businessCalls('RESTART_BLOCKED').length, 0); assertOriginalGate(await external(), await facts(unknownA.id), originalOperation);
  save('new-authorized-task-rejected-by-original-server-gate.json', blockedFacts);
  await openProductionPanel(); const beforeReconcile = await facts(unknownA.id);
  await captureProductionState('restarted-original-unknown-gate-and-writer', snapshot => {
    assertOriginalGate(snapshot, beforeReconcile, originalOperation);
  }, { '未决 MCP 操作': originalOperation.id, '工作区写入保护': beforeReconcile.task.workspaceWriteLeaseId });
  pass('Original process probes and historical coverage remained separate from the persisted server gate and writer shown by production Web at both widths');

  phase = 'formal original-task effect reconciliation';
  const originalRequestCount = modelCalls.filter(item => item.marker === 'UNKNOWN_HOLDER').length;
  const reconciliation = await modelRequestReconciliationBody(api, unknownA.id, { processesStopped: true, sideEffectsChecked: true,
    note: `Original Worker ${firstCore.worker.pid}@${firstCore.worker.processStartedAt} independently stopped after natural core exit. Local MCP HTTP server received original fixed request ${unknownHolder.wire.inputDigest} and deliberately closed its response without output. Fixture source, recorded local command effects and original unknown tool action were checked. Bounded historical process identities were not promoted to a complete descendant-tree proof. No remote billing claim.` });
  assert.deepEqual(reconciliation.modelRequestReconciliations, [], 'No unresolved model grant exists in this MCP-only UNKNOWN scenario');
  const reconciledTask = await api(`/tasks/${unknownA.id}/reconcile`, reconciliation); assert.equal(reconciledTask.state, 'PAUSED');
  const reconciled = await facts(unknownA.id), releasedSnapshot = await external();
  assert.equal(reconciled.mcpOperations[0].id, originalOperation.id); assert.equal(reconciled.mcpOperations[0].state, 'RECONCILED'); assert.equal(reconciled.mcpOperations[0].dispatchState, 'UNKNOWN');
  assert.deepEqual(reconciled.task.budget, unknownBefore.task.budget); assert.deepEqual(reconciled.task.mcpBudget, unknownBefore.task.mcpBudget); assert.equal(reconciled.task.workspaceWrite.protectionReleased, true);
  assert.equal(releasedSnapshot.segments.mcpGates.items.some(item => item.operationId === originalOperation.id), false); assert.equal(releasedSnapshot.segments.workspaceProtections.items.some(item => item.workspaceWriteLeaseId === reconciled.task.workspaceWriteLeaseId), false);
  assert.equal(modelCalls.filter(item => item.marker === 'UNKNOWN_HOLDER').length, originalRequestCount); assert.equal(businessCalls('UNKNOWN_HOLDER').length, 1);
  const next = taskByMarker.get('AFTER_RECONCILE'); await api(`/tasks/${next.id}/approve`, {}); const nextFinished = await finishTask(next, 1);
  assert.equal(businessCalls('AFTER_RECONCILE').length, 1); assert.notEqual(nextFinished.mcpOperations[0].id, originalOperation.id);
  const exported = await exportTask(unknownA, 'original-unknown-task.zip'); assert.deepEqual(exported.mcpOperations, reconciled.mcpOperations);
  assert.ok(exported.workspaceWriteLeases.some(item => item.id === reconciled.task.workspaceWriteLeaseId && item.protectionReleased));
  save('formal-original-reconciliation-and-new-actual-dispatch.json', { original: reconciled, reconciliation, next: nextFinished, export: exported, snapshot: await external() });
  pass('Only formal original-task reconciliation released its gate and writer; a new action then executed once without replaying the UNKNOWN action or refunding its budgets');

  phase = 'source, browser and final natural lifecycle verification';
  assert.equal(git('rev-parse', 'HEAD').trim(), sourceBefore.head); assert.equal(hash(readFileSync(join(source, '.git/index'))), sourceBefore.indexSha256); assert.equal(hash(readFileSync(join(source, 'original.txt'))), sourceBefore.originalSha256); assert.equal(git('status', '--porcelain'), '');
  assert.deepEqual(fixtureErrors, []); assert.deepEqual(pageErrors, []); assert.ok(browserRequests.every(item => item.method === 'GET'));
  assert.ok(browserRequests.filter(item => item.path.startsWith('/service/api/resources')).every(item => item.authorized)); assert.ok(productionResponses.some(item => item.path === '/theme-init.js' && item.status === 200)); assert.ok(productionResponses.every(item => item.status === 200));
  const finalSnapshot = await external(); assert.equal(finalSnapshot.segments.serviceHolders.total, 0); assert.equal(finalSnapshot.segments.serviceWaiters.total, 0); assert.equal(finalSnapshot.segments.retainedTransports.total, 0); assert.equal(finalSnapshot.segments.mcpGates.total, 0); assert.equal(finalSnapshot.segments.workspaceProtections.total, 0);
  await browser.close(); browser = undefined; await stopCore(secondCore);
  result = { taskIds: Object.fromEntries([...taskByMarker.entries()].map(([marker, task]) => [marker, task.id])), serverId: server.id, originalOperationId: originalOperation.id,
    originalInvocationId: unknownHolder.holder.invocationId, originalModelRequestId: originalOperation.modelRequestId, originalWorker: firstCore.worker, restartedWorker: secondCore.worker,
    originalBudget: unknownBefore.task.budget, originalMcpBudget: unknownBefore.task.mcpBudget, processEvidence, screenshots, sourceBefore,
    automaticReplay: false, volatileMcpWaitOrRemoteOccupancyRestorationVerified: false, originalSourceUnchanged: true, naturalCoreStops: true };
  pass('Original source HEAD, index and file bytes remained fixed; both real cores ended with natural exit and close evidence');
} catch (error) {
  failure = error; const originalFacts = { at: new Date().toISOString(), phase, error: { name: error.name, message: error.message, stack: error.stack }, checks, modelCalls, mcpWire, fixtureErrors, pageErrors, responseGates: responseGateFacts() };
  save('failure-at-catch.json', originalFacts);
  if (baseUrl && !current?.exit) {
    const reads = await Promise.allSettled([external(), api('/resources?limit=50'), api('/process-recovery'), ...tasks.map(taskId => facts(taskId))]);
    for (let index = 0; index < reads.length; index++) {
      const read = reads[index], label = ['external', 'resources', 'processRecovery', ...tasks][index];
      if (read.status === 'fulfilled') { if (index < 3) originalFacts[label] = read.value; else (originalFacts.tasks ||= []).push(read.value); }
      else (originalFacts.readErrors ||= []).push({ label, error: read.reason.message });
    }
  }
  if (page && !page.isClosed()) { try { await page.screenshot({ path: join(evidence, 'browser-before-cleanup.png'), fullPage: true, mask: [page.getByLabel('访问令牌', { exact: true })] }); } catch {} }
  originalFacts.finalObservationAt = new Date().toISOString(); save('failure-before-cleanup.json', originalFacts); console.error(`${phase}: ${scrubText(error.message)}; facts preserved at ${evidence}`);
} finally {
  for (const gate of held.values()) gate.release('respond');
  if (browser) { try { await browser.close(); } catch (error) { failure ||= error; } }
  if (current?.core && !current.exit && !current.error) {
    if (failure && baseUrl) for (const taskId of tasks) { try { const task = await api(`/tasks/${taskId}`); if (!['COMPLETED', 'AWAITING_ACCEPTANCE', 'CANCELLED', 'FAILED', 'UNKNOWN', 'WAITING_INPUT', 'PAUSED'].includes(task.state)) await api(`/tasks/${taskId}/cancel`, {}); } catch {} }
    try { await stopCore(current); } catch (error) { failure ||= error; current.forced = true; current.core.kill('SIGKILL'); await until('失败夹具核心清理退出', () => current.close, 5000).catch(() => {}); }
    if (!current.close) { current.core.stdout.destroy(); current.core.stderr.destroy(); current.core.unref(); }
  }
  for (const fixture of [model, mcp, web]) { fixture.closeAllConnections(); if (fixture.listening) await new Promise(done => fixture.close(done)); }
  for (const identity of identities.values()) {
    try { let observed = probe('inspect', identity); if (!observed.originalStopped) { failure ||= new Error('An original fixture identity remained alive after controlled shutdown'); observed = { beforeForcedStop: observed, ...probe('stop', identity), forced: true }; } cleanup.push(observed); }
    catch (error) { failure ||= error; cleanup.push({ ...identity, originalStopped: false, error: error.message }); }
  }
  for (const instance of cores) writeFileSync(join(evidence, `core-${instance.number}.log`), scrubText(instance.logs), { flag: 'wx' });
  const jarUnchanged = existsSync(jar) && hash(readFileSync(jar)) === inputs.jarSha256;
  const webUnchanged = inputs.productionWeb.every(item => existsSync(join(webDist, item.file)) && hash(readFileSync(join(webDist, item.file))) === item.sha256);
  const sourcesUnchanged = inputs.sources.every(item => existsSync(item.path) && hash(readFileSync(item.path)) === item.sha256);
  const passed = Boolean(result) && !failure && jarUnchanged && webUnchanged && sourcesUnchanged && cores.length === 2
    && cores.every(item => !item.forced && item.exit?.code === 0 && item.exit?.signal === null && item.close?.code === 0 && item.close?.signal === null) && cleanup.length >= 4 && cleanup.every(item => item.originalStopped && !item.forced);
  const receipt = { status: passed ? 'passed' : 'failed', recordedAt: new Date().toISOString(), phase, directory, evidenceDirectory: evidence, outputManifest: 'output-manifest.json', ...result,
    inputs, jarUnchanged, webUnchanged, sourcesUnchanged, coreLifecycle: cores.map(({ core, logs, ...item }) => item), cleanup, checks, modelCalls, mcpWire, fixtureErrors, pageErrors, browserRequests, productionResponses,
    error: failure ? { name: failure.name, message: failure.message, stack: failure.stack } : null };
  save('api-transcript.json', transcript); save('receipt.json', receipt);
  save('output-manifest.json', { algorithm: 'SHA-256', recordedAt: new Date().toISOString(), evidenceDirectory: evidence,
    scope: 'ALL_SAVED_REPORT_FILES_EXCEPT_THIS_MANIFEST; HASHES_BIND_SAVED_REDACTED_BYTES',
    files: files(evidence).filter(file => file !== 'output-manifest.json').map(file => ({ file: file.replaceAll('\\', '/'), bytes: statSync(join(evidence, file)).size, sha256: hash(readFileSync(join(evidence, file))) })) });
  if (passed && process.env.WORKBENCH_PRESERVE_QA !== '1') { mkdirSync(join(root, 'docs/qa'), { recursive: true }); writeFileSync(join(root, `docs/qa/external-waits-${process.platform}.json`), JSON.stringify(scrub(receipt), null, 2) + '\n'); }
  console.log(JSON.stringify(scrub({ status: receipt.status, directory, checks, receiptPath: join(evidence, 'receipt.json'), error: receipt.error }), null, 2)); if (!passed) process.exitCode = 1;
}
