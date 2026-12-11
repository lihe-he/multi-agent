import assert from 'node:assert/strict';
import { execFileSync, spawn } from 'node:child_process';
import { createHash, randomBytes, randomUUID } from 'node:crypto';
import { existsSync, mkdirSync, mkdtempSync, readFileSync, readdirSync, statSync, writeFileSync } from 'node:fs';
import { createServer } from 'node:http';
import { createRequire } from 'node:module';
import { dirname, extname, join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import { javaHome } from './java-runtime.mjs';
import { retrievalChildEnvironment } from './retrieval-quality-environment.mjs';

const root = resolve(dirname(fileURLToPath(import.meta.url)), '..');
const windows = process.platform === 'win32';
const modules = createRequire(join(root, 'web/package.json'));
const { chromium, expect } = modules('@playwright/test');
const version = JSON.parse(readFileSync(join(root, 'package.json'), 'utf8')).version;
const javaRoot = javaHome(root);
const java = join(javaRoot, 'bin', windows ? 'java.exe' : 'java');
const javac = join(javaRoot, 'bin', windows ? 'javac.exe' : 'javac');
const jar = join(root, `core/target/agent-workbench-core-${version}.jar`);
const webDist = resolve(root, process.env.WORKBENCH_MCP_TRIAL_WEB_DIST || 'web/dist');
if (!existsSync(jar) || !existsSync(join(webDist, 'index.html'))) throw new Error('请先构建当前核心 JAR 和生产 Web。');

mkdirSync(join(root, '.runtime'), { recursive: true });
const directory = mkdtempSync(join(root, '.runtime/agent-definition-mcp-trial-'));
const reports = join(directory, 'reports');
mkdirSync(reports);
const evidence = reports;
const token = randomBytes(32).toString('hex');
const checks = [], cores = [], transcript = [], modelCalls = [], httpWire = [], browserRequests = [], productionResponses = [], screenshots = [];
const fixtureErrors = [], pageErrors = [], scenarios = [], cleanup = [], processSessions = [], servers = [], identities = new Map();
const hash = bytes => createHash('sha256').update(bytes).digest('hex');
const scrub = value => JSON.parse(JSON.stringify(value).replaceAll(token, '[LOCAL_SESSION_TOKEN_REDACTED]'));
const save = (name, value) => writeFileSync(join(reports, name), JSON.stringify(scrub(value), null, 2) + '\n', { flag: 'wx' });
const wait = milliseconds => new Promise(done => setTimeout(done, milliseconds));
const files = path => readdirSync(path, { recursive: true }).filter(file => statSync(join(path, file)).isFile()).sort();
function canonical(value) {
  if (Array.isArray(value)) return `[${value.map(canonical).join(',')}]`;
  if (value && typeof value === 'object') return `{${Object.keys(value).sort().map(key => `${JSON.stringify(key)}:${canonical(value[key])}`).join(',')}}`;
  return JSON.stringify(value);
}
const digest = value => hash(canonical(value));
const fileRecord = path => ({ path, bytes: statSync(path).size, sha256: hash(readFileSync(path)) });
const sourcePaths = [fileURLToPath(import.meta.url), join(root, 'tools/java-runtime.mjs'), join(root, 'tools/retrieval-quality-environment.mjs'), join(root, 'tools/ProcessRecoveryProbe.java'),
  ...['package.json', 'package-lock.json', 'core/pom.xml', 'web/package.json', 'web/package-lock.json'].map(file => join(root, file)),
  ...['core/src/main', 'web/src'].flatMap(path => files(join(root, path)).map(file => join(root, path, file)))];
const inputs = { version, platform: process.platform, jar: fileRecord(jar), webDist, sources: sourcePaths.map(fileRecord),
  productionWeb: files(webDist).map(file => ({ file: file.replaceAll('\\', '/'), ...fileRecord(join(webDist, file)) })),
  scope: 'FINAL_JAR_REAL_GIT_SQLITE_WORKER_LOCAL_MODEL_HTTP_MCP_HTTP_AND_STDIO_ECHO_WITH_PRODUCTION_WEB',
  limitations: ['Local deterministic models and harmless echo services', 'No external provider business suitability or billing proof', 'No natural reverse-resource cycle or long-duration performance acceptance', 'Independent process probes cover recorded original identities', 'Results apply to the recorded operating system and exact inputs'] };
save('inputs.json', inputs);
writeFileSync(join(reports, 'driver-source.mjs'), readFileSync(fileURLToPath(import.meta.url)), { flag: 'wx' });
const productionFiles = new Map(inputs.productionWeb.map(item => [`/${item.file}`, item.path]));
productionFiles.set('/', join(webDist, 'index.html'));
const probeClasses = join(directory, 'probe-classes');
mkdirSync(probeClasses);
writeFileSync(join(directory, 'ProcessRecoveryProbe.java'), readFileSync(join(root, 'tools', 'ProcessRecoveryProbe.java')), { flag: 'wx' });
const configPath = join(directory, 'empty-git-config'), hooksPath = join(directory, 'empty-hooks');
writeFileSync(configPath, ''); mkdirSync(hooksPath);
const gitIsolation = { configPath, hooksPath };
const isolatedEnv = retrievalChildEnvironment(process.env, join(directory, 'data'), 0, token, gitIsolation);
const source = join(directory, '中文 空格 MCP trial source');
const stdioLog = join(directory, 'stdio-wire.jsonl'), stdioRelease = join(directory, 'stdio-release');
let baseUrl, current, browser, page, project, route, phase = 'inputs', failure, result;

async function until(name, action, timeout = 90000, fixtureHealthRequired = true) {
  const deadline = Date.now() + timeout;
  while (Date.now() < deadline) {
    if (fixtureHealthRequired && fixtureErrors.length) throw new Error(JSON.stringify(fixtureErrors));
    const value = await action();
    if (value) return value;
    await wait(150);
  }
  throw new Error(`${name} 未在有界期限内完成`);
}

async function check(name, action) {
  phase = name;
  const started = Date.now();
  try { const value = await action(); checks.push({ name, passed: true, durationMs: Date.now() - started }); console.log(`PASS ${name}`); return value; }
  catch (error) { checks.push({ name, passed: false, durationMs: Date.now() - started, message: error.message }); throw error; }
}

async function api(path, body, expected = 200) {
  let response, value;
  const method = body === undefined ? 'GET' : 'POST', started = Date.now();
  try {
    response = await fetch(`${baseUrl}/api${path}`, { method, headers: { Authorization: `Bearer ${token}`, 'Content-Type': 'application/json' },
      ...(body === undefined ? {} : { body: JSON.stringify(body) }), signal: AbortSignal.timeout(15000) });
    const bytes = Buffer.from(await response.arrayBuffer()), text = bytes.toString('utf8');
    try { value = JSON.parse(text); } catch { value = text; }
    transcript.push({ coreNumber: current.number, path, method, request: body, status: response.status, response: value, responseSha256: hash(bytes), durationMs: Date.now() - started });
    assert.equal(response.status, expected, `${path}: ${JSON.stringify(value).slice(0, 1800)}`);
    return value;
  } catch (error) { if (!response) transcript.push({ path, method, request: body, error: error.message }); throw error; }
}

function probe(mode, identity) {
  return JSON.parse(execFileSync(java, ['-Dfile.encoding=UTF-8', '-cp', join(directory, 'probe-classes'), 'ProcessRecoveryProbe', mode, String(identity.pid), identity.processStartedAt || 'unused'],
    { encoding: 'utf8', windowsHide: true, timeout: 15000 }));
}
function remember(identity) {
  assert.ok(identity.pid > 0 && identity.processStartedAt);
  identities.set(`${identity.pid}@${identity.processStartedAt}`, { pid: identity.pid, processStartedAt: identity.processStartedAt });
}

async function startCore() {
  const core = { number: cores.length + 1, startedAt: new Date().toISOString(), logs: '', forced: false };
  cores.push(core); current = core;
  core.child = spawn(java, ['-Dfile.encoding=UTF-8', '-Djdk.virtualThreadScheduler.parallelism=2', '-Djdk.virtualThreadScheduler.maxPoolSize=2',
    `-Djdk.net.unixdomain.tmpdir=${windows ? directory : '.'}`, '-jar', jar, '--spring.config.location=classpath:/application.properties', '--logging.level.root=INFO'],
  { cwd: directory, env: isolatedEnv, windowsHide: true, stdio: ['ignore', 'pipe', 'pipe'] });
  for (const stream of [core.child.stdout, core.child.stderr]) stream.on('data', bytes => { core.logs += bytes.toString('utf8'); });
  core.child.once('error', error => { core.error = error.message; });
  core.child.once('exit', (code, signal) => { core.exit = { code, signal, at: new Date().toISOString() }; });
  core.child.once('close', (code, signal) => { core.close = { code, signal, at: new Date().toISOString() }; });
  core.identity = probe('identity', { pid: core.child.pid }); remember(core.identity);
  await until('核心启动', () => {
    if (core.error || core.exit) throw new Error(core.error || 'Core exited during startup');
    const port = core.logs.match(/Tomcat started on port (\d+)/)?.[1];
    if (port) { baseUrl = `http://127.0.0.1:${port}`; return true; }
  }, 60000);
  core.health = await api('/health'); assert.equal(core.health.version, version);
  core.worker = await until('独立 Worker 心跳', async () => (await api('/workers')).find(worker => worker.state === 'RUNNING' && worker.heartbeatSource === 'CHILD_PIPE' && worker.corePid === core.child.pid));
  assert.notEqual(core.worker.pid, core.child.pid); remember(core.worker);
  save(`core-${core.number}-started.json`, { health: core.health, identity: core.identity, worker: core.worker });
}

async function stopCore() {
  if (!current?.child || current.close) return;
  await api('/shutdown', {});
  await until('核心自然退出', () => current.exit && current.close, 45000, false);
  assert.equal(current.exit.code, 0); assert.equal(current.exit.signal, null);
  assert.equal(current.close.code, 0); assert.equal(current.close.signal, null);
  assert.equal(probe('inspect', current.identity).originalStopped, true);
}

const model = createServer(async (request, response) => {
  try {
    const chunks = []; for await (const chunk of request) chunks.push(chunk);
    const raw = Buffer.concat(chunks), body = JSON.parse(raw.toString('utf8'));
    assert.equal(request.url, '/v1/chat/completions'); assert.equal(body.model, 'mcp-trial-fixture');
    const prompt = body.messages.filter(item => ['system', 'user'].includes(item.role)).map(item => String(item.content)).join('\n');
    const results = body.messages.filter(item => item.role === 'tool');
    const stage = prompt.match(/阶段 kind=([A-Z_]+)/)?.[1] || 'UNKNOWN';
    const marker = /MCP_TRIAL_STDIO_/.test(prompt) ? 'STDIO' : /MCP_TRIAL_HTTP_/.test(prompt) ? 'HTTP' : '';
    assert.ok(marker, 'Model request must retain the original sample marker');
    const names = (body.tools || []).map(item => item.function.name), aliases = names.filter(name => name.startsWith('mcp_')).sort();
    const number = modelCalls.length + 1, call = { number, marker, stage, names, inputSha256: hash(raw), receivedAt: new Date().toISOString() };
    modelCalls.push(call); writeFileSync(join(reports, `model-${number}-request.json`), raw, { flag: 'wx' });
    let message = { role: 'assistant', content: stage === 'REVIEW' ? JSON.stringify({ approved: true, issues: [], summary: 'Original source and approved verification retained.' }) : 'Original source and completion agreement retained.' };
    if (stage === 'AGENT_DEFINITION_TRIAL') {
      assert.equal(aliases.length, marker === 'HTTP' ? 2 : 1);
      assert.ok(!names.includes('delegate_agent'));
      for (const result of results) assert.equal(JSON.parse(result.content).error, undefined, result.content);
      let name, args;
      if (results.length === 0) { name = 'read_file'; args = { path: 'src/source.txt' }; }
      else if (results.length === 1) {
        const read = JSON.parse(results[0].content); assert.match(read.readVersion, /^file-read-/);
        name = 'write_file'; args = { path: 'src/source.txt', content: `${marker.toLowerCase()} trial only\n`, expectedVersion: read.readVersion };
      } else if (results.length - 2 < aliases.length) { name = aliases[results.length - 2]; args = {}; }
      if (name) {
        assert.ok(names.includes(name)); call.toolCallId = `mcp-trial-tool-${number}`; call.toolName = name; call.argumentsDigest = digest(args);
        message = { role: 'assistant', content: null, tool_calls: [{ id: call.toolCallId, type: 'function', function: { name, arguments: JSON.stringify(args) } }] };
      } else message.content = 'Original read, isolated write and every selected echo receipt checked.';
    } else assert.equal(aliases.length, 0, 'Ordinary sample starts without MCP authorization');
    const payload = JSON.stringify({ id: `mcp-trial-response-${number}`, model: body.model, choices: [{ index: 0, message, finish_reason: message.tool_calls ? 'tool_calls' : 'stop' }], usage: { prompt_tokens: 12, completion_tokens: 6, total_tokens: 18 } });
    response.writeHead(200, { 'Content-Type': 'application/json', Connection: 'close', 'x-request-id': `mcp-trial-provider-${number}` });
    response.end(payload); writeFileSync(join(reports, `model-${number}-response.json`), payload, { flag: 'wx' });
  } catch (error) {
    fixtureErrors.push({ fixture: 'MODEL_HTTP', message: error.message });
    if (!response.headersSent) response.writeHead(500, { 'Content-Type': 'application/json', Connection: 'close' });
    response.end(JSON.stringify({ error: { message: error.message } }));
  }
});

const echoTool = { name: 'echo', description: 'Echo the explicitly confirmed local sample text', inputSchema: { type: 'object', properties: { text: { type: 'string' } }, required: ['text'], additionalProperties: false } };
const mcp = createServer(async (request, response) => {
  try {
    if (request.method === 'DELETE') { response.writeHead(204, { Connection: 'close' }); response.end(); return; }
    assert.equal(request.method, 'POST'); assert.equal(request.url, '/mcp');
    const chunks = []; for await (const chunk of request) chunks.push(chunk);
    const raw = Buffer.concat(chunks), rpc = JSON.parse(raw.toString('utf8'));
    const call = { method: rpc.method, params: rpc.params, requestSha256: hash(raw), at: new Date().toISOString() }; httpWire.push(call);
    if (rpc.method.startsWith('notifications/')) { response.writeHead(202, { Connection: 'close' }); response.end(); return; }
    let result;
    if (rpc.method === 'initialize') {
      response.setHeader('Mcp-Session-Id', randomUUID());
      result = { protocolVersion: '2025-06-18', capabilities: { tools: {} }, serverInfo: { name: 'Trial HTTP echo', version: '1' } };
    } else if (rpc.method === 'tools/list') result = { tools: [echoTool] };
    else {
      assert.equal(rpc.method, 'tools/call'); assert.equal(rpc.params.name, 'echo');
      assert.ok(['Approved HTTP echo one', 'Approved HTTP echo two'].includes(rpc.params.arguments.text));
      assert.equal(httpWire.filter(item => item.method === 'tools/call' && canonical(item.params) === canonical(rpc.params)).length, 1);
      result = { content: [{ type: 'text', text: rpc.params.arguments.text }], isError: false };
    }
    const payload = JSON.stringify({ jsonrpc: '2.0', id: rpc.id, result });
    call.result = result; response.writeHead(200, { 'Content-Type': 'application/json', Connection: 'close' }); response.end(payload);
  } catch (error) {
    fixtureErrors.push({ fixture: 'MCP_HTTP', message: error.message });
    if (!response.headersSent) response.writeHead(500, { 'Content-Type': 'application/json', Connection: 'close' });
    response.end(JSON.stringify({ error: { message: error.message } }));
  }
});

const web = createServer(async (request, response) => {
  try {
    const path = new URL(request.url, 'http://localhost').pathname;
    if (path.startsWith('/service/api/')) {
      const chunks = []; for await (const chunk of request) chunks.push(chunk);
      const raw = Buffer.concat(chunks), body = raw.length ? raw : undefined;
      const upstream = await fetch(`${baseUrl}${request.url.slice('/service'.length)}`, { method: request.method,
        headers: { Authorization: request.headers.authorization || '', 'Content-Type': 'application/json' }, ...(body ? { body } : {}), signal: AbortSignal.timeout(20000) });
      const bytes = Buffer.from(await upstream.arrayBuffer());
      response.writeHead(upstream.status, { 'Content-Type': upstream.headers.get('content-type') || 'application/json', 'Cache-Control': 'no-store' }); response.end(bytes); return;
    }
    if (path === '/workbench-config.json') { response.writeHead(200, { 'Content-Type': 'application/json', 'Cache-Control': 'no-store' }); response.end(JSON.stringify({ apiBaseUrl: '/service' })); return; }
    const file = productionFiles.get(path);
    if (!file) { response.writeHead(404); response.end(); return; }
    response.writeHead(200, { 'Content-Type': { '.html': 'text/html', '.js': 'text/javascript', '.css': 'text/css', '.json': 'application/json' }[extname(file)] || 'application/octet-stream' }); response.end(readFileSync(file));
  } catch (error) { fixtureErrors.push({ fixture: 'WEB_PROXY', message: error.message }); if (!response.headersSent) response.writeHead(502); response.end(); }
});

function stdioCalls() {
  return existsSync(stdioLog) ? readFileSync(stdioLog, 'utf8').trim().split('\n').filter(Boolean).map(line => JSON.parse(line)) : [];
}
function businessCount() { return httpWire.filter(item => item.method === 'tools/call').length + stdioCalls().filter(item => item.method === 'tools/call').length; }

async function settledSample(id) {
  return until('普通样例完整收尾', async () => {
    const task = await api(`/tasks/${id}`);
    if (['FAILED', 'UNKNOWN', 'CANCELLED', 'WAITING_INPUT'].includes(task.state)) throw new Error(`${task.state}: ${task.error}`);
    const actions = await api(`/tasks/${id}/dispatch-actions?limit=1`);
    return task.state === 'AWAITING_ACCEPTANCE' && task.taskExecution?.state === 'SUCCEEDED' && actions.actions[0]?.state === 'SETTLED' && task.workspaceWrite?.protectionReleased === true && task;
  }, 240000);
}

async function settledTrial(id) {
  return until('职责试运行完整收尾', async () => {
    const trial = await api(`/agent-definition-trials/${id}`);
    if (['FAILED', 'UNKNOWN', 'CANCELLED', 'BUDGET_EXHAUSTED'].includes(trial.state)) throw new Error(JSON.stringify(trial).slice(0, 4500));
    if (trial.state !== 'SUCCEEDED') return false;
    const actions = await api(`/tasks/${trial.taskId}/dispatch-actions?limit=1`);
    return actions.actions[0]?.state === 'SETTLED' && trial.publishable === true && trial;
  }, 240000);
}

async function screenshot(name, width) {
  await page.setViewportSize({ width, height: 1100 });
  assert.equal(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth), true);
  const file = `${name}-${width}.png`; await page.screenshot({ path: join(reports, file), fullPage: true });
  screenshots.push({ file, width, sha256: hash(readFileSync(join(reports, file))) });
}

async function openBrowser() {
  browser = await chromium.launch({ headless: true, ...(process.env.PLAYWRIGHT_CHANNEL ? { channel: process.env.PLAYWRIGHT_CHANNEL } : windows ? { channel: 'msedge' } : {}) });
  page = await browser.newPage({ viewport: { width: 1440, height: 1100 } });
  page.setDefaultTimeout(20000); page.on('pageerror', error => pageErrors.push(error.message));
  page.on('request', request => {
    const path = new URL(request.url()).pathname;
    if (path.startsWith('/service/api/')) browserRequests.push({ path, method: request.method(), body: request.method() === 'POST' ? request.postDataJSON() : undefined, authorized: request.headers().authorization === `Bearer ${token}` });
  });
  page.on('response', response => { const path = new URL(response.url()).pathname; if (productionFiles.has(path)) productionResponses.push({ path, status: response.status() }); });
  await page.goto(`http://127.0.0.1:${web.address().port}`);
  await page.getByRole('button', { name: '连接设置', exact: true }).click();
  assert.equal(await page.getByLabel('本机核心地址', { exact: true }).inputValue(), '/service');
  await page.getByLabel('访问令牌', { exact: true }).fill(token);
  await page.getByRole('button', { name: '连接并验证', exact: true }).click();
  await page.getByRole('dialog').waitFor({ state: 'hidden' });
  await expect(page.getByRole('button', { name: '本地核心已连接', exact: true })).toBeVisible();
}

async function authorizeInBrowser(scenario) {
  const beforeRequests = modelCalls.length, beforeBusiness = businessCount();
  await page.setViewportSize({ width: scenario.width, height: 1100 });
  await page.getByRole('button', { name: '研发任务', exact: true }).click();
  await page.getByRole('button', { name: new RegExp(`^${scenario.sample.title}`) }).click();
  await page.getByRole('button', { name: '重新授权 MCP 动作', exact: true }).click();
  const dialog = page.getByRole('dialog', { name: '重新授权 MCP 固定动作', exact: true });
  await expect(dialog.getByText(/当前清单为空/)).toBeVisible();
  for (let index = 0; index < scenario.texts.length; index++) {
    await dialog.getByLabel('添加固定动作', { exact: true }).selectOption(JSON.stringify([scenario.server.id, 'echo']));
    await dialog.getByRole('button', { name: '添加到授权清单', exact: true }).click();
    await dialog.getByLabel(`固定 JSON 参数 · 动作 ${index + 1}`, { exact: true }).fill(JSON.stringify({ text: scenario.texts[index] }));
    await dialog.getByLabel(`单次超时（毫秒）· 动作 ${index + 1}`, { exact: true }).fill('20000');
  }
  await dialog.getByLabel('MCP 最大调用数', { exact: true }).fill('4');
  await dialog.getByLabel('MCP 总超时承诺（毫秒）', { exact: true }).fill('120000');
  await screenshot(`${scenario.marker.toLowerCase()}-authorization`, scenario.width);
  await expect(dialog.getByRole('button', { name: '保存 MCP 授权', exact: true })).toBeDisabled();
  await dialog.getByRole('checkbox', { name: '我已核对并同意新的完整 MCP 动作清单、固定参数、超时和工具预算' }).check();
  const responsePromise = page.waitForResponse(response => new URL(response.url()).pathname.endsWith(`/tasks/${scenario.sample.id}/mcp-authorization`) && response.request().method() === 'POST');
  await dialog.getByRole('button', { name: '保存 MCP 授权', exact: true }).click();
  const response = await responsePromise; assert.equal(response.status(), 200); scenario.authorized = await response.json();
  await expect(dialog).toBeHidden();
  assert.equal(scenario.authorized.state, 'PAUSED'); assert.equal(scenario.authorized.mcpAuthorization.version, scenario.sample.mcpAuthorization.version + 1);
  assert.equal(scenario.authorized.verification.status, 'NOT_RUN'); assert.equal(scenario.authorized.review.status, 'NOT_RUN');
  assert.deepEqual(scenario.authorized.budget, scenario.sample.budget);
  assert.equal(scenario.authorized.mcpBudget.usedCalls, 0); assert.equal(scenario.authorized.mcpBudget.committedDurationMs, 0);
  assert.equal(modelCalls.length, beforeRequests); assert.equal(businessCount(), beforeBusiness);
}

async function startInBrowser(scenario) {
  await page.getByRole('button', { name: '资源与设置', exact: true }).click();
  await page.getByRole('button', { name: '动态副 Agent', exact: true }).click();
  await page.locator('.definition-candidate-row').filter({ hasText: scenario.candidate.id }).getByRole('button', { name: '查看候选与试运行' }).click();
  const dialog = page.getByRole('dialog', { name: '职责候选、试运行与发布', exact: true });
  await expect(dialog.getByRole('region', { name: '不可变职责候选' })).toBeVisible();
  await dialog.getByLabel('试运行样例', { exact: true }).selectOption(scenario.sample.id);
  await dialog.getByRole('checkbox', { name: '修改（仅独立副本内）', exact: true }).check();
  await dialog.getByRole('checkbox', { name: '已确认的 MCP（真实外部固定动作）', exact: true }).check();
  await dialog.getByLabel('本次最多调用', { exact: true }).fill('8');
  await dialog.getByRole('button', { name: '读取当前固定 MCP 动作', exact: true }).click();
  const selection = dialog.getByRole('region', { name: '本次固定 MCP 动作选择', exact: true });
  const actions = selection.getByRole('checkbox', { name: `选择 ${scenario.server.name} / echo`, exact: true });
  await expect(actions).toHaveCount(scenario.texts.length);
  for (let index = 0; index < scenario.texts.length; index++) { await expect(actions.nth(index)).not.toBeChecked(); await actions.nth(index).check(); }
  const previewResponse = page.waitForResponse(response => new URL(response.url()).pathname.endsWith(`/tasks/${scenario.sample.id}/agent-definition-trials/preview`));
  await dialog.getByRole('button', { name: '核对试运行输入与权限', exact: true }).click();
  const response = await previewResponse; assert.equal(response.status(), 200); scenario.preview = await response.json();
  await expect(dialog.getByRole('region', { name: '冻结固定 MCP 预览' })).toContainText(`已选 ${scenario.texts.length} 项`);
  await screenshot(`${scenario.marker.toLowerCase()}-preview`, scenario.width);
  await expect(dialog.getByRole('button', { name: '确认并开始真实试运行', exact: true })).toBeDisabled();
  await dialog.getByRole('checkbox', { name: /^确认向上述路由发送样例/ }).check();
  const startResponse = page.waitForResponse(item => new URL(item.url()).pathname.endsWith(`/tasks/${scenario.sample.id}/agent-definition-trials`) && item.request().method() === 'POST');
  await dialog.getByRole('button', { name: '确认并开始真实试运行', exact: true }).click();
  const started = await startResponse; assert.equal(started.status(), 200); scenario.queued = await started.json();
  scenario.startBody = started.request().postDataJSON();
  return dialog;
}

async function observeStdio(scenario) {
  const operation = await until('原 STDIO 调用登记', async () => (await api(`/tasks/${scenario.sample.id}/mcp-operations`)).find(item => item.agentDefinitionTrialId === scenario.queued.id && item.processSessionId && item.state === 'DISPATCHED'));
  const session = await api(`/process-recovery/${operation.processSessionId}`);
  remember(session); const actual = probe('identity', { pid: session.pid }); assert.equal(actual.processStartedAt, session.processStartedAt);
  const wire = await until('实际 STDIO echo 请求', () => stdioCalls().find(item => item.method === 'tools/call'));
  assert.equal(wire.pid, session.pid); assert.deepEqual(wire.params.arguments, { text: scenario.texts[0] });
  assert.equal(session.type, 'MCP_STDIO'); assert.equal(session.state, 'RUNNING'); assert.notEqual(operation.stopState, 'CONFIRMED');
  for (const field of ['taskId', 'projectId', 'taskExecutionId', 'dispatchActionId', 'workspaceWriteLeaseId', 'agentDefinitionTrialId', 'candidateId', 'candidateDigest', 'agentRunId', 'modelRequestId', 'toolCallId', 'workerId', 'workerLeaseId', 'workerEpoch', 'alias', 'toolArgumentsDigest']) assert.equal(session[field], operation[field], field);
  scenario.stdioRunning = { operation, session, independentIdentity: actual, wire };
  writeFileSync(stdioRelease, 'Release the original approved echo response\n', { flag: 'wx' });
}

async function assertTrial(scenario) {
  const trial = scenario.trial, task = await api(`/tasks/${scenario.sample.id}`), operations = await api(`/tasks/${scenario.sample.id}/mcp-operations`);
  const requests = (await api(`/tasks/${scenario.sample.id}/model-requests?limit=100`)).requests;
  assert.equal(trial.protocolVersion, 4); assert.deepEqual(trial.coveredCapabilities, ['mcp', 'read', 'write']); assert.equal(trial.publishable, true);
  assert.deepEqual(trial.mcpActionKeys, scenario.authorized.mcpAuthorization.bindings.map(item => item.actionKey).sort());
  assert.equal(trial.mcpOperations.length, scenario.texts.length); assert.equal(operations.length, scenario.texts.length);
  assert.deepEqual(trial.mcpBudgetBefore, { usedCalls: 0, committedDurationMs: 0 });
  assert.deepEqual(trial.mcpBudgetAfter, { usedCalls: scenario.texts.length, committedDurationMs: scenario.texts.length * 20000 });
  assert.equal(task.mcpBudget.usedCalls, scenario.texts.length); assert.equal(task.mcpBudget.committedDurationMs, scenario.texts.length * 20000);
  assert.equal(task.state, 'PAUSED'); assert.equal(readFileSync(join(task.workspace, 'src/source.txt'), 'utf8'), 'base\n');
  assert.equal(readFileSync(join(trial.workspace, 'src/source.txt'), 'utf8'), `${scenario.marker.toLowerCase()} trial only\n`);
  for (const operation of trial.mcpOperations) {
    const binding = trial.mcpBindings.find(item => item.actionKey === operation.actionKey); assert.ok(binding);
    assert.equal(operation.id, digest({ taskId: task.id, actionKey: binding.actionKey }));
    assert.equal(operation.state, 'ACKNOWLEDGED'); assert.equal(operation.dispatchState, 'ACKNOWLEDGED'); assert.equal(operation.stopState, 'CONFIRMED');
    assert.equal(operation.result.isError, false); assert.deepEqual(operation.result.content, [{ type: 'text', text: binding.fixedArguments.text }]);
    assert.equal(operation.toolArgumentsDigest, digest({})); assert.equal(operation.argumentHash, digest(binding.fixedArguments));
    assert.equal(operation.agentDefinitionTrialId, trial.id); assert.equal(operation.candidateId, scenario.candidate.id); assert.equal(operation.candidateDigest, scenario.candidate.digest);
    for (const key of ['taskExecutionId', 'dispatchActionId', 'workspaceWriteLeaseId', 'agentRunId']) assert.equal(operation[key], trial[key], key);
    assert.equal(operation.authorizationVersion, trial.mcpAuthorizationVersion); assert.equal(operation.alias, binding.alias);
    const request = requests.find(item => item.id === operation.modelRequestId); assert.ok(request); assert.equal(request.state, 'SUCCEEDED');
    assert.ok(request.toolCallSources.some(item => item.toolCallId === operation.toolCallId && item.toolName === binding.alias && item.argumentsDigest === digest({})));
    const modelCall = modelCalls.find(item => item.toolCallId === operation.toolCallId); assert.equal(modelCall?.toolName, binding.alias);
    if (scenario.marker === 'STDIO') {
      const session = await api(`/process-recovery/${operation.processSessionId}`);
      assert.equal(session.state, 'CLOSED'); assert.equal(session.observedProcessesStopped, true);
      assert.equal(session.pid, scenario.stdioRunning.session.pid); assert.equal(session.processStartedAt, scenario.stdioRunning.session.processStartedAt);
      assert.equal(probe('inspect', session).originalStopped, true); scenario.stdioStopped = session;
    }
  }
  scenario.finalTask = task;
  const callsBefore = businessCount(), modelsBefore = modelCalls.length;
  assert.equal((await api(`/tasks/${task.id}/agent-definition-trials`, scenario.startBody)).id, trial.id);
  const options = await api(`/tasks/${task.id}/agent-definition-trials/mcp-actions?candidateId=${scenario.candidate.id}`);
  assert.equal(options.actions.length, trial.mcpActionKeys.length);
  assert.deepEqual(options.actions.map(action => action.actionKey).sort(), trial.mcpActionKeys);
  for (const action of options.actions) {
    const operation = trial.mcpOperations.find(item => item.actionKey === action.actionKey);
    assert.ok(operation);
    assert.equal(action.selectable, false);
    assert.equal(action.operations.length, 1);
    assert.equal(action.operations[0].id, operation.id);
  }
  assert.equal(businessCount(), callsBefore); assert.equal(modelCalls.length, modelsBefore);
}

async function assertPublishedDefinition(scenario) {
  const definition = scenario.publication.definition;
  assert.equal(definition.id, scenario.candidate.definitionId);
  assert.equal(definition.candidateId, scenario.candidate.id);
  assert.equal(definition.trialId, scenario.trial.id);
  assert.equal(definition.trialSourceDigest, scenario.trial.sourceDigest);
  assert.equal(definition.version, 1);
  const state = await api('/state');
  const currentDefinitions = state.agentDefinitions.filter(item => item.id === definition.id);
  assert.deepEqual(currentDefinitions, [definition]);
  const history = await api(`/agent-definitions/${definition.id}/versions?limit=15`);
  assert.deepEqual(history.definition, definition);
  assert.deepEqual(history.versions, [{ version: 1, name: definition.name, role: definition.role, current: true, source: definition.source }]);
  assert.equal(history.hasMore, false);
  assert.equal(history.next, 0);
  assert.deepEqual(await api(`/agent-definitions/${definition.id}/versions/1`), definition);
}

async function closeFixture(server) {
  if (!server.listening) return;
  server.closeAllConnections();
  await new Promise((done, reject) => server.close(error => error ? reject(error) : done()));
}

async function collectProcessIdentities() {
  const lists = await Promise.all([
    ...servers.map(server => api(`/mcp/servers/${server.id}/process-sessions`)),
    ...scenarios.map(scenario => api(`/tasks/${scenario.sample.id}/process-sessions`)),
  ]);
  for (const session of lists.flat()) {
    if (session.pid > 0 && session.processStartedAt) remember(session);
    for (const identity of session.recordedProcesses || []) {
      if (identity.pid > 0 && identity.processStartedAt) remember(identity);
    }
    processSessions.push({ coreNumber: current.number, ...session });
  }
}

function git(...args) {
  return execFileSync('git', ['-C', source, ...args], { env: isolatedEnv, encoding: 'utf8', windowsHide: true, timeout: 20000 }).trim();
}

try {
  phase = 'prepare isolated Git sample';
  mkdirSync(join(source, 'src'), { recursive: true });
  writeFileSync(join(source, 'src/source.txt'), 'base\n', { flag: 'wx' });
  writeFileSync(join(source, 'verify.mjs'), "import {readFileSync} from 'node:fs'; if (readFileSync('src/source.txt','utf8') !== 'base\\n') process.exit(1); console.log('original sample verified');\n", { flag: 'wx' });
  git('init', '--initial-branch=main');
  git('config', 'user.name', 'MCP Trial Fixture');
  git('config', 'user.email', 'mcp-trial@example.invalid');
  git('config', 'core.autocrlf', 'false');
  git('add', '.');
  git('commit', '-m', 'original MCP trial sample');
  assert.equal(git('status', '--porcelain'), '');
  const sourceBefore = { head: git('rev-parse', 'HEAD'), indexSha256: hash(readFileSync(join(source, '.git/index'))),
    originalFileSha256: hash(readFileSync(join(source, 'src/source.txt'))) };
  await check('compile independent process identity probe', async () => {
    execFileSync(javac, ['-encoding', 'UTF-8', '-d', probeClasses, join(directory, 'ProcessRecoveryProbe.java')], { cwd: directory, windowsHide: true, timeout: 30000 });
    assert.ok(existsSync(join(probeClasses, 'ProcessRecoveryProbe.class')));
    save('compiled-probe.json', { compiler: javac, classes: files(probeClasses).map(file => fileRecord(join(probeClasses, file))) });
  });

  await Promise.all([model, mcp, web].map(server => new Promise(done => server.listen(0, '127.0.0.1', done))));
  await check('start isolated core with deterministic local fixtures', async () => {
    await startCore();
    return current.health;
  });
  route = await api('/routes', { name: 'MCP trial deterministic model', engine: 'API', provider: 'LOCAL_TEST_ONLY', model: 'mcp-trial-fixture',
    baseUrl: `http://127.0.0.1:${model.address().port}/v1`, enabled: true });
  project = await api('/projects', { name: 'MCP trial isolated Git project', path: source });
  const httpServer = await api('/mcp/servers', { name: 'Trial HTTP echo', transport: 'HTTP', url: `http://127.0.0.1:${mcp.address().port}/mcp`,
    enabled: true, projectIds: [project.id], allowedTools: ['echo'] });
  servers.push(httpServer);
  const stdioScript = createStdioFixture();
  const stdioServer = await api('/mcp/servers', { name: 'Trial STDIO echo', transport: 'STDIO', command: process.execPath,
    args: [stdioScript, stdioLog, stdioRelease], enabled: true, projectIds: [project.id], allowedTools: ['echo'] });
  servers.push(stdioServer);
  await check('probe the exact configured HTTP and STDIO echo tools', async () => {
    const [httpDiscovery, stdioDiscovery] = await Promise.all([
      api(`/mcp/servers/${httpServer.id}/probe`, {}), api(`/mcp/servers/${stdioServer.id}/probe`, {}),
    ]);
    assert.equal(httpDiscovery.available, true, JSON.stringify(httpDiscovery));
    assert.equal(stdioDiscovery.available, true, JSON.stringify(stdioDiscovery));
    assert.ok(httpDiscovery.tools.some(tool => tool.name === 'echo'));
    assert.ok(stdioDiscovery.tools.some(tool => tool.name === 'echo'));
    return { httpDiscovery, stdioDiscovery };
  });
  await check('prepare and fully settle the ordinary HTTP root sample', async () => createScenario('HTTP', httpServer, ['Approved HTTP echo one', 'Approved HTTP echo two'], 1440));
  await check('prepare and fully settle the ordinary STDIO root sample', async () => createScenario('STDIO', stdioServer, ['Approved STDIO echo'], 430));

  await check('connect production Web to the isolated core', async () => {
    await openBrowser();
    assert.ok(productionResponses.some(response => response.path === '/theme-init.js' && response.status === 200));
    assert.ok(productionResponses.every(response => response.status === 200));
    return productionResponses;
  });

  for (const scenario of scenarios) {
    await check(`${scenario.marker} explicit root authorization at ${scenario.width}px`, async () => {
      await authorizeInBrowser(scenario);
      return scenario.authorized.mcpAuthorization;
    });
    const dialog = await check(`${scenario.marker} selected-action preview and explicit start`, async () => startInBrowser(scenario));
    if (scenario.marker === 'STDIO') await check('observe original STDIO PID and release only its approved echo response', async () => observeStdio(scenario));
    scenario.trial = await check(`${scenario.marker} operation, coverage and replay assertions`, async () => settledTrial(scenario.queued.id));
    await check(`${scenario.marker} production Web natural-width result review and explicit publication`, async () => {
      await assertTrial(scenario);
      await publishInBrowser(scenario, dialog);
      save(`${scenario.marker.toLowerCase()}-trial-evidence.json`, scenario);
      await page.getByRole('button', { name: '关闭对话框', exact: true }).click();
      return scenario.trial;
    });
  }

  const beforeRestart = { modelRequests: modelCalls.length, businessCalls: businessCount(), httpCalls: httpWire.filter(item => item.method === 'tools/call').length,
    stdioCalls: stdioCalls().filter(item => item.method === 'tools/call').length, trialIds: scenarios.map(scenario => scenario.trial.id),
    taskIds: scenarios.map(scenario => scenario.sample.id) };
  assert.equal(beforeRestart.httpCalls, 2);
  assert.equal(beforeRestart.stdioCalls, 1);
  await browser.close(); browser = undefined; page = undefined;
  await check('naturally stop the original core before same-data restart', async () => {
    await collectProcessIdentities();
    await stopCore();
    return current.exit;
  });
  await check('restart the exact JAR against the same SQLite data without replay', async () => {
    await startCore();
    const trials = await Promise.all(scenarios.map(scenario => api(`/agent-definition-trials/${scenario.trial.id}`)));
    for (let index = 0; index < scenarios.length; index++) {
      const scenario = scenarios[index], restored = trials[index], task = await api(`/tasks/${scenario.sample.id}`);
      assert.equal(restored.sourceDigest, scenario.trial.sourceDigest);
      assert.equal(restored.state, 'SUCCEEDED');
      assert.deepEqual(task.mcpBudget, scenario.finalTask.mcpBudget);
      assert.equal(task.state, 'PAUSED');
      const publishedCandidate = await api(`/agent-definition-candidates/${scenario.candidate.id}`);
      assert.equal(publishedCandidate.state, 'PUBLISHED');
      assert.deepEqual(publishedCandidate.publicationReceipt, scenario.publication);
      await assertPublishedDefinition(scenario);
      scenario.restored = restored;
    }
    assert.equal(modelCalls.length, beforeRestart.modelRequests);
    assert.equal(businessCount(), beforeRestart.businessCalls);
    assert.equal(httpWire.filter(item => item.method === 'tools/call').length, beforeRestart.httpCalls);
    assert.equal(stdioCalls().filter(item => item.method === 'tools/call').length, beforeRestart.stdioCalls);
    return { trialIds: trials.map(trial => trial.id), businessCalls: businessCount() };
  });
  await check('reopen original production Web trial and publication records after restart', async () => {
    const beforeBrowserReads = browserRequests.length;
    await openBrowser();
    for (const scenario of scenarios) {
      await page.setViewportSize({ width: scenario.width, height: 1100 });
      await page.getByRole('button', { name: '资源与设置', exact: true }).click();
      await page.getByRole('button', { name: '动态副 Agent', exact: true }).click();
      await page.locator('.definition-candidate-row').filter({ hasText: scenario.candidate.id }).getByRole('button', { name: '查看候选与试运行' }).click();
      const dialog = page.getByRole('dialog', { name: '职责候选、试运行与发布', exact: true });
      await expect(dialog.getByRole('region', { name: '原发布记录', exact: true })).toContainText(scenario.trial.id);
      await expect(dialog.getByRole('region', { name: '原固定 MCP 操作与累计预算', exact: true })).toContainText(`本试运行原登记 ${scenario.texts.length} 项`);
      await expect(dialog.getByRole('button', { name: '确认并开始真实试运行', exact: true })).toHaveCount(0);
      await screenshot(`restarted-${scenario.marker.toLowerCase()}-record`, scenario.width);
      await dialog.getByRole('button', { name: '关闭对话框', exact: true }).click();
    }
    assert.deepEqual(pageErrors, []);
    assert.ok(browserRequests.slice(beforeBrowserReads).every(request => request.method === 'GET'));
    assert.equal(modelCalls.length, beforeRestart.modelRequests);
    assert.equal(businessCount(), beforeRestart.businessCalls);
    return { screenshots: screenshots.slice(-2) };
  });
  await browser.close(); browser = undefined; page = undefined;
  await check('naturally stop restarted core and verify original Git sample remains unchanged', async () => {
    await collectProcessIdentities();
    await stopCore();
    assert.equal(modelCalls.length, beforeRestart.modelRequests);
    assert.equal(businessCount(), beforeRestart.businessCalls);
    assert.equal(httpWire.filter(item => item.method === 'tools/call').length, beforeRestart.httpCalls);
    assert.equal(stdioCalls().filter(item => item.method === 'tools/call').length, beforeRestart.stdioCalls);
    assert.equal(git('rev-parse', 'HEAD'), sourceBefore.head);
    assert.equal(hash(readFileSync(join(source, '.git/index'))), sourceBefore.indexSha256);
    assert.equal(hash(readFileSync(join(source, 'src/source.txt'))), sourceBefore.originalFileSha256);
    assert.equal(git('status', '--porcelain'), '');
    return sourceBefore;
  });
  assert.deepEqual(fixtureErrors, []);
  assert.deepEqual(pageErrors, []);
  assert.ok(browserRequests.some(request => request.method === 'POST') && browserRequests.filter(request => request.method !== 'GET' || request.path !== '/service/api/state').every(request => request.authorized));
  assert.ok(productionResponses.length > 0 && productionResponses.every(response => response.status === 200));
  result = { sourceBefore, taskIds: scenarios.map(scenario => scenario.sample.id), candidateIds: scenarios.map(scenario => scenario.candidate.id),
    trialIds: scenarios.map(scenario => scenario.trial.id), httpBusinessCalls: beforeRestart.httpCalls, stdioBusinessCalls: beforeRestart.stdioCalls,
    automaticReplay: false, productionWebUsed: true, naturalCoreStops: true, screenshots };
} catch (error) {
  failure = error;
  const facts = { at: new Date().toISOString(), phase, error: { name: error.name, message: error.message, stack: error.stack }, checks,
    scenarios, modelCalls, httpWire, stdioCalls: stdioCalls(), fixtureErrors, pageErrors, browserRequests, productionResponses,
    coreLifecycle: cores.map(({ child, logs, ...item }) => item) };
  try { save('failure-at-catch.json', facts); } catch { }
  if (page && !page.isClosed()) {
    try { await page.screenshot({ path: join(reports, 'browser-before-cleanup.png'), fullPage: true, mask: [page.getByLabel('访问令牌', { exact: true })] }); } catch { }
  }
  console.error(`${phase}: ${error.message}; evidence saved under ${reports}`);
} finally {
  try { writeFileSync(stdioRelease, 'Release approved local echo response during cleanup\n'); } catch { }
  if (browser) { try { await browser.close(); } catch (error) { failure ||= error; } }
  if (baseUrl && current && !current.close) {
    try { await collectProcessIdentities(); } catch { }
  }
  if (current?.child && !current.close && !current.error) {
    try { await stopCore(); }
    catch (error) {
      failure ||= error;
      current.forced = true;
      try {
        if (current.identity) probe('stop', current.identity);
        else current.child.kill('SIGKILL');
      } catch (stopError) {
        cleanup.push({ ...current.identity, originalStopped: false, error: stopError.message });
        failure ||= stopError;
      }
      await until('失败夹具核心清理退出', () => current.close, 5000, false).catch(() => { });
    }
    if (!current.close) { current.child.stdout.destroy(); current.child.stderr.destroy(); current.child.unref(); }
  }
  for (const fixture of [model, mcp, web]) {
    try { await closeFixture(fixture); } catch (error) { failure ||= error; }
  }
  for (const identity of identities.values()) {
    try {
      let observed = probe('inspect', identity);
      if (!observed.originalStopped) {
        const stopped = probe('stop', identity);
        observed = { ...stopped, forcedByHarness: stopped.stopRequested === true };
      }
      cleanup.push(observed);
    } catch (error) { cleanup.push({ ...identity, originalStopped: false, error: error.message }); }
  }
  for (const instance of cores) {
    writeFileSync(join(reports, `core-${instance.number}.log`), instance.logs.replaceAll(token, '[LOCAL_SESSION_TOKEN_REDACTED]'), { flag: 'wx' });
  }
  const jarUnchanged = existsSync(jar) && hash(readFileSync(jar)) === inputs.jar.sha256;
  const webUnchanged = inputs.productionWeb.every(item => existsSync(join(webDist, item.file)) && hash(readFileSync(join(webDist, item.file))) === item.sha256);
  const sourcesUnchanged = inputs.sources.every(item => existsSync(item.path) && hash(readFileSync(item.path)) === item.sha256);
  const passed = Boolean(result) && !failure && jarUnchanged && webUnchanged && sourcesUnchanged && cores.length === 2
    && cores.every(item => !item.forced && item.exit?.code === 0 && item.exit?.signal === null && item.close?.code === 0 && item.close?.signal === null)
    && cleanup.length >= 4 && cleanup.every(item => item.originalStopped && !item.forcedByHarness) && fixtureErrors.length === 0 && pageErrors.length === 0;
  const receipt = { status: passed ? 'passed' : 'failed', recordedAt: new Date().toISOString(), phase, directory, evidenceDirectory: evidence,
    inputManifest: inputs, jarUnchanged, webUnchanged, sourcesUnchanged, coreLifecycle: cores.map(({ child, logs, ...item }) => item),
    processCleanup: cleanup, processSessions, checks, scenarios, modelCalls, httpWire, stdioCalls: stdioCalls(), browserRequests, productionResponses, screenshots,
    error: failure ? { name: failure.name, message: failure.message, stack: failure.stack } : null, ...result };
  try {
    save('api-transcript.json', transcript);
    save('receipt.json', receipt);
    save('output-manifest.json', { algorithm: 'SHA-256', recordedAt: new Date().toISOString(), evidenceDirectory: evidence,
      scope: 'SAVED_REPORT_FILES_EXCEPT_THIS_MANIFEST; HASHES_BIND_SAVED_REDACTED_BYTES',
      files: files(evidence).filter(file => file !== 'output-manifest.json').map(file => ({ file: file.replaceAll('\\', '/'),
        bytes: statSync(join(evidence, file)).size, sha256: hash(readFileSync(join(evidence, file))) })) });
  } catch (error) { failure ||= error; process.exitCode = 1; }
  console.log(JSON.stringify({ status: receipt.status, directory, checks, receiptPath: join(evidence, 'receipt.json'), error: receipt.error }, null, 2));
  if (!passed) process.exitCode = 1;
}

async function publishInBrowser(scenario, dialog) {
  const result = dialog.getByRole('region', { name: '原试运行结果', exact: true });
  await expect(result).toBeVisible({ timeout: 90000 });
  await expect(dialog.getByRole('checkbox', { name: /^已核对原结果、变化文件和能力覆盖/ })).toBeVisible({ timeout: 90000 });
  await expect(dialog.getByRole('button', { name: '明确批准并发布职责', exact: true })).toBeDisabled();
  await screenshot(`${scenario.marker.toLowerCase()}-result`, scenario.width);
  await dialog.getByRole('checkbox', { name: /^已核对原结果、变化文件和能力覆盖/ }).check();
  const publicationResponse = page.waitForResponse(response => new URL(response.url()).pathname.endsWith(`/agent-definition-candidates/${scenario.candidate.id}/publish`) && response.request().method() === 'POST');
  await dialog.getByRole('button', { name: '明确批准并发布职责', exact: true }).click();
  const response = await publicationResponse;
  assert.equal(response.status(), 200); scenario.publication = await response.json();
  assert.equal(scenario.publication.candidateId, scenario.candidate.id);
  assert.equal(scenario.publication.trialId, scenario.trial.id);
  await assertPublishedDefinition(scenario);
  await expect(dialog.getByRole('region', { name: '原发布记录', exact: true })).toContainText('已发布职责', { timeout: 90000 });
  await screenshot(`${scenario.marker.toLowerCase()}-published`, scenario.width);
}

function createStdioFixture() {
  const script = join(directory, 'stdio-echo.mjs');
  writeFileSync(script, `import { appendFileSync, existsSync } from 'node:fs';
import readline from 'node:readline';
const log = process.argv[2];
const release = process.argv[3];
const io = readline.createInterface({ input: process.stdin });
const send = (request, result) => process.stdout.write(JSON.stringify({ jsonrpc: '2.0', id: request.id, result }) + '\\n');
io.on('line', line => {
  try {
    const request = JSON.parse(line);
    if (request.id === undefined) return;
    if (request.method === 'initialize') send(request, { protocolVersion: '2025-06-18', capabilities: { tools: {} }, serverInfo: { name: 'Trial STDIO echo', version: '1' } });
    else if (request.method === 'tools/list') send(request, { tools: [${JSON.stringify(echoTool)}] });
    else if (request.method === 'tools/call') {
      appendFileSync(log, JSON.stringify({ pid: process.pid, method: request.method, params: request.params }) + '\\n');
      const timer = setInterval(() => { if (existsSync(release)) { clearInterval(timer); send(request, { content: [{ type: 'text', text: request.params.arguments.text }], isError: false }); } }, 20);
    }
  } catch (error) { process.stderr.write(String(error.stack || error)); }
});
setInterval(() => {}, 1000);
`, { flag: 'wx' });
  writeFileSync(join(reports, 'stdio-echo-source.mjs'), readFileSync(script), { flag: 'wx' });
  return script;
}

async function createScenario(marker, server, texts, width) {
  const task = await api('/tasks', { projectId: project.id, routeId: route.id, title: `${marker} MCP sample`, goal: `Original ${marker} sample goal MCP_TRIAL_${marker}_`, mode: 'LEAD',
    contract: { scope: ['**'], commands: ['node verify.mjs'], acceptance: ['Original source remains unchanged.'] }, budget: { maxCalls: 64, reserveCalls: 6 },
    locks: { engine: 'API', model: 'mcp-trial-fixture', routeId: route.id } });
  const scenario = { marker, server, sample: task, texts, width };
  scenarios.push(scenario);
  await api(`/tasks/${task.id}/approve`, {});
  scenario.sample = await settledSample(task.id);
  assert.equal(scenario.sample.contract.confirmed, true);
  assert.equal(scenario.sample.verification.status, 'PASSED');
  assert.equal(scenario.sample.review.status, 'APPROVED');
  assert.equal(readFileSync(join(scenario.sample.workspace, 'src/source.txt'), 'utf8'), 'base\n');
  assert.equal((await api(`/tasks/${task.id}/mcp-operations`)).length, 0);
  assert.equal(scenario.sample.mcpAuthorization.bindings.length, 0);
  const candidate = await api('/agent-definition-candidates', { requestId: randomUUID(), definitionId: `mcp-trial-${marker.toLowerCase()}`, expectedBaseVersion: 0, source: 'EDIT', definition: {
    name: `${marker} MCP trial`, role: 'researcher', instructions: `Read the original ${marker} sample, write only the isolated trial copy and exercise each explicitly confirmed echo action.`,
    capabilities: ['read', 'write', 'mcp'], scope: ['**'], maxCalls: 8, projectId: project.id, routeId: route.id, enabled: true,
  } });
  scenario.candidate = candidate;
  return scenario;
}
