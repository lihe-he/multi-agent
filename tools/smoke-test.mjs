import assert from 'node:assert/strict';
import { createServer } from 'node:http';
import { execFileSync } from 'node:child_process';
import { createHash, randomUUID } from 'node:crypto';
import { mkdtemp, mkdir, readFile, writeFile } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import path from 'node:path';
import { configureTeamMcp, createTeamProtocol, teamGoal, userNote, verifyTeamResult, zipEntry } from './team-smoke-fixture.mjs';
import { createSelectionFixture } from './selection-smoke-fixture.mjs';

// This endpoint is a deterministic test fixture. It is not an external-model certification.
const baseUrl = (process.env.WORKBENCH_URL || 'http://127.0.0.1:18765').replace(/\/$/, '');
const token = process.env.WORKBENCH_TOKEN;
if (!token) throw new Error('Set WORKBENCH_TOKEN to the token of a separately started test core.');
const fixture = await mkdtemp(path.join(process.env.WORKBENCH_SMOKE_ROOT || tmpdir(), 'agent-workbench-smoke-'));
const projectPath = path.join(fixture, '中文 sample project');
// Windows Git and Worker process checks can span several stages before the root receipt settles.
const taskWaitMs = process.platform === 'win32' ? 240_000 : 120_000;
const collaborationWaitMs = 2 * taskWaitMs;
const checks = [];
const calls = [];
const teamProtocol = createTeamProtocol();
const selectionProtocol = createSelectionFixture();
const teamReports = [];
const mcpTokens = [];
const cancellationObservations = [];
const delayedRequests = [];
let releaseDelayed;
const delayedResponseGate = new Promise(resolve => { releaseDelayed = resolve; });
let routeId;
let routeConfig;
let workflowCandidate;
let server;

function git(...args) {
  return execFileSync('git', ['-C', projectPath, ...args], { encoding: 'utf8', windowsHide: true }).trim();
}

async function check(name, action) {
  const started = Date.now();
  try {
    const result = await action();
    checks.push({ name, status: 'passed', durationMs: Date.now() - started });
    console.log(`PASS ${name}`);
    return result;
  } catch (error) {
    checks.push({ name, status: 'failed', durationMs: Date.now() - started, message: error.message });
    throw error;
  }
}

async function request(url, body, { expected = 200, method, authorized = true } = {}) {
  const response = await fetch(`${baseUrl}/api${url}`, {
    method: method || (body === undefined ? 'GET' : 'POST'),
    headers: { ...(authorized ? { Authorization: `Bearer ${token}` } : {}), ...(body !== undefined ? { 'Content-Type': 'application/json' } : {}) },
    ...(body !== undefined ? { body: JSON.stringify(body) } : {}),
    signal: AbortSignal.timeout(20_000),
  });
  const raw = await response.text();
  let data;
  try { data = JSON.parse(raw); } catch { data = raw; }
  if (expected !== null) {
    const valid = Array.isArray(expected) ? expected.includes(response.status) : response.status === expected;
    assert.ok(valid, `${url}: HTTP ${response.status}, expected ${expected}: ${raw.slice(0, 800)}`);
  }
  return { response, data };
}

function reply(response, message) {
  // 工具和检查点可能跨过本地服务的空闲期限，每轮模型响应结束后关闭该连接。
  response.writeHead(200, { 'Content-Type': 'application/json', 'x-request-id': `provider-${calls.length}`, Connection: 'close' });
  response.end(JSON.stringify({ id: `fixture-${calls.length}`, object: 'chat.completion', model: 'smoke-model', choices: [{ index: 0, message: { role: 'assistant', ...message }, finish_reason: message.tool_calls ? 'tool_calls' : 'stop' }], usage: { prompt_tokens: 40, completion_tokens: 20, total_tokens: 60 } }));
}

async function deliveryArchive(taskId) {
  // 导出时核心会重新核对原工作区和版本，Windows 上可能需要多次 Git 进程检查。
  const response = await fetch(`${baseUrl}/api/tasks/${taskId}/export`, {
    headers: { Authorization: `Bearer ${token}` },
    signal: AbortSignal.timeout(process.platform === 'win32' ? 60_000 : 20_000),
  });
  assert.equal(response.status, 200);
  const archive = Buffer.from(await response.arrayBuffer());
  assert.equal(archive.subarray(0, 2).toString(), 'PK');
  return archive;
}

function tool(name, args) {
  return { id: `tool-${calls.length}-${name}`, type: 'function', function: { name, arguments: JSON.stringify(args) } };
}

const roundtableRoles = [
  { role: 'architect', quote: '只修改 src/greeting.txt', test: '若改动了 verify.mjs，交付范围即超限。', reason: '采纳范围限制，检查差异中只有问候文件。' },
  { role: 'developer', quote: '把 hello 改为 hello agent', test: '保留 hello 也能通过基线命令，仍不满足目标。', reason: '采纳精确内容检查，避免旧值通过。' },
  { role: 'tester', quote: '保留末尾的换行符', test: '少一个换行符会导致完整内容比对失败。', reason: '采纳换行校验，将换行符纳入预期内容。' },
];

const synthesisBody = { file: 'src/greeting.txt', bytes: 6, verified: false, summary: '将问候更新为 hello agent，保留末尾换行。' };
const synthesisDraft = { ...synthesisBody, summary: synthesisBody.summary.repeat(3) };
const verdicts = {
  P1C1: 'ACCEPT', P1C2: 'ACCEPT', P1C3: 'ACCEPT',
  P2C1: 'ACCEPT', P2C2: 'VERIFY', P2C3: 'REJECT',
  P3C1: 'ACCEPT', P3C2: 'ACCEPT', P3C3: 'ACCEPT',
};

function roundtableChecks(prompt) {
  const title = '已完成阶段交接资料：';
  const line = prompt.split('\n').find(entry => entry.startsWith(title));
  assert.ok(line, 'Missing roundtable handoff');
  const materials = JSON.parse(line.slice(title.length));
  const checks = materials.slice(0, 3).flatMap(item => item.crossChecks);
  assert.deepEqual(checks.map(item => item.label), Object.keys(verdicts));
  assert.ok(checks.every(item => item.state === 'FINAL' && item.basis === 'FILE_READ'));
  return checks;
}

function roundtableAnswer(stage, prompt) {
  const actor = roundtableRoles.find(item => prompt.includes(`阶段 kind=${stage}，role=${item.role}。`));
  if (stage === 'PROPOSAL') return `已读取问候文件。${actor.quote}。`;
  for (const item of roundtableRoles) assert.ok(prompt.includes(`已读取问候文件。${item.quote}。`));
  if (stage === 'CRITIQUE') {
    return JSON.stringify({ roundtable: stage, answer: `${actor.role} 核对了三份提案，三人读取了同一文件。`,
      assessments: roundtableRoles.map(({ quote, test }, index) => ({ proposal: `P${index + 1}`, quote, test, source: 'S2' })) });
  }
  for (const item of roundtableRoles) assert.ok(prompt.includes(`${item.role} 核对了三份提案，三人读取了同一文件。`));
  assert.ok(prompt.includes('9 条引用指向 1 份原件（S2）'));
  assert.ok(prompt.includes('9 条文件引用中，9 条有质疑者本轮的完整读取回执'));
  assert.ok(prompt.includes('请用独立验证核对同源质疑的结论'));
  assert.ok(roundtableChecks(prompt).every(item => item.stance === undefined));
  if (prompt.includes('只读补证')) {
    const example = prompt.split('\n').find(line => line.startsWith('{"corrections":'));
    assert.ok(example, 'Missing correction request');
    const { corrections } = JSON.parse(example);
    assert.deepEqual(Object.keys(corrections).sort(), ['P2C3', 'T2']);
    assert.equal(corrections.P2C3, 'ACCEPT、REJECT 或 VERIFY');
    assert.match(corrections.T2, /48 字/);
    return JSON.stringify({ corrections: { T2: synthesisBody.summary, P2C3: verdicts.P2C3 } });
  }
  const initial = { ...verdicts };
  delete initial.P2C3;
  return JSON.stringify({ roundtable: stage, answer: synthesisDraft, verdicts: initial,
    decisions: roundtableRoles.map(({ reason }, index) => ({ critique: `C${index + 1}`, reason })),
    recommendation: '仅替换问候文件中的正文。', counterexample: '旧值 hello 同样能通过命令。', unknowns: '改后内容待逐字比对并运行验证命令。' });
}

async function startFixture() {
  server = createServer(async (incoming, response) => {
    try {
      if (incoming.url === '/team-mcp') { await teamProtocol.handleMcp(incoming, response); return; }
      if (incoming.method === 'GET') {
        response.writeHead(200, { 'Content-Type': 'application/json' });
        response.end(JSON.stringify({ object: 'list', data: [{ id: 'smoke-model', object: 'model' }] }));
        return;
      }
      const chunks = [];
      for await (const chunk of incoming) chunks.push(chunk);
      const raw = Buffer.concat(chunks).toString('utf8');
      const body = JSON.parse(raw);
      assert.equal(incoming.url, '/v1/chat/completions');
      assert.equal(body.model, 'smoke-model');
      assert.equal(incoming.headers.authorization, 'Bearer test-only-not-a-secret');
      const messages = body.messages || [];
      const prompt = messages.filter(message => ['system', 'user'].includes(message.role)).map(message => String(message.content)).join('\n');
      const toolNames = (body.tools || []).map(entry => entry.function?.name);
      const completedTools = messages.filter(message => message.role === 'tool');
      const writable = toolNames.includes('write_file');
      const stage = prompt.match(/阶段 kind=([A-Z_]+)/)?.[1] || 'UNSPECIFIED';
      const reviewing = stage === 'REVIEW';
      const kind = reviewing ? 'review' : writable ? 'implementation' : 'analysis';
      calls.push({ number: calls.length + 1, path: incoming.url, kind, stage, tools: toolNames, completedTools: completedTools.length, arrivedAt: new Date().toISOString(), delayed: prompt.includes('SMOKE_DELAY'),
        proposalIncludesPriorHandoffs: stage === 'PROPOSAL' && prompt.includes('已完成阶段交接资料') });
      if (teamProtocol.matches(body)) { reply(response, await teamProtocol.message(body)); return; }
      if (stage === 'IMPLEMENT' && prompt.includes('SMOKE_MODE_ROUNDTABLE')) {
        for (const item of roundtableChecks(prompt)) {
          assert.equal(item.stance, verdicts[item.label], item.label);
        }
        assert.ok(prompt.includes('C2 对 P2 的质疑待核实'));
      }
      const selectedReply = await selectionProtocol.observe({ body, raw, stage, number: calls.length });
      if (selectedReply) { reply(response, selectedReply); return; }
      if (stage === 'WORKFLOW_GENERATION') {
        assert.ok(workflowCandidate, 'The read-only Workflow fixture must be configured before generation');
        if (completedTools.length === 0 && toolNames.includes('read_file')) { reply(response, { content: null, tool_calls: [tool('read_file', { path: 'src/greeting.txt' })] }); return; }
        assert.equal(completedTools.length, 1, 'Workflow generation must inspect the frozen project once before returning its candidate');
        assert.equal(JSON.parse(completedTools[0].content).content, 'hello agent\n');
        reply(response, { content: JSON.stringify(workflowCandidate) }); return;
      }
      if (prompt.includes('SMOKE_DELAY')) {
        const pending = { callNumber: calls.length, arrivedAt: new Date().toISOString(), releasedAt: null, closedAt: null };
        delayedRequests.push(pending); response.once('close', () => { pending.closedAt = new Date().toISOString(); });
        await delayedResponseGate; pending.releasedAt = new Date().toISOString();
      }
      if (prompt.includes('SMOKE_CHECK_CHANGE') && (writable || reviewing)) {
        const strengthening = prompt.includes('SMOKE_CHECK_CHANGE_ADD');
        if (completedTools.length === 0) {
          reply(response, { content: null, tool_calls: [tool('read_file', { path: 'verify.mjs' })] });
          return;
        }
        const read = JSON.parse(completedTools[0].content);
        if (writable && completedTools.length === 1) {
          const content = strengthening ? read.content + "assert.ok(value.endsWith('\\n'));\n"
            : read.content.split('\n').filter(line => !line.startsWith('assert.match(')).join('\n');
          reply(response, { content: null, tool_calls: [tool('write_file', { path: 'verify.mjs', content, expectedVersion: read.readVersion })] });
          return;
        }
        if (reviewing) {
          calls.at(-1).sawCheckChanges = prompt.includes('验收检查变更') && prompt.includes('checkReviews')
            && prompt.includes('verify.mjs') && prompt.includes(strengthening ? 'assert.ok(value.endsWith' : 'assert.match(value');
          assert.equal(read.content.includes('assert.match(value'), strengthening);
          const review = { approved: true, issues: [] };
          if (strengthening) review.checkReviews = [{ path: 'verify.mjs', preserved: true,
            reason: '保留问候语格式断言并增加尾部换行检查。', evidence: 'verify.mjs 中的 assert.match 和新增的 assert.ok。' }];
          reply(response, { content: JSON.stringify(review) });
        } else reply(response, { content: '已更新检查脚本，等待平台验证。' });
        return;
      }
      if (prompt.includes('SMOKE_BASELINE_COMPARISON') && completedTools.length === 1 && stage === 'REPAIR') {
        assert.equal(JSON.parse(completedTools[0].content).content, 'hello agent\n');
        reply(response, { content: '保留现有问候语，等待确认两项必要检查的处理范围。' });
        return;
      }
      if (prompt.includes('SMOKE_REPRODUCTION') && writable && completedTools.length === 1) {
        assert.equal(JSON.parse(completedTools[0].content).content, 'hello\n');
        reply(response, { content: '保留原文件，等待平台复现同版检查。' });
        return;
      }
      if (prompt.includes('SMOKE_REPLAN') && completedTools.length === 1 && (reviewing || stage === 'REPAIR')) {
        assert.equal(JSON.parse(completedTools[0].content).content, 'hello agent\n');
        const rejection = { approved: false, issues: [{ title: '文案尚未确认', severity: 'blocking', evidence: 'src/greeting.txt' }] };
        reply(response, { content: reviewing ? JSON.stringify(rejection) : '没有新的文案依据，保留原文件。' });
        return;
      }
      if (completedTools.length === 0 && toolNames.includes('read_file')) {
        reply(response, { content: null, tool_calls: [tool('read_file', { path: 'src/greeting.txt' })] });
      } else if (writable && completedTools.length === 1) {
        const read = JSON.parse(completedTools[0].content); assert.match(read.readVersion, /^file-read-/);
        reply(response, { content: null, tool_calls: [tool('write_file', { path: 'src/greeting.txt', content: 'hello agent\n', expectedVersion: read.readVersion })] });
      } else if (writable && completedTools.length === 2 && toolNames.includes('run_command')) {
        reply(response, { content: null, tool_calls: [tool('run_command', { command: 'node verify.mjs' })] });
      } else if (reviewing) {
        reply(response, { content: JSON.stringify({ approved: true, issues: [], summary: 'Test fixture independently inspected the isolated review copy.' }) });
      } else if (['PROPOSAL', 'CRITIQUE', 'SYNTHESIS'].includes(stage) && prompt.includes('SMOKE_MODE_ROUNDTABLE')) {
        assert.equal(completedTools.length, 1);
        assert.equal(JSON.parse(completedTools[0].content).content, 'hello\n');
        reply(response, { content: roundtableAnswer(stage, prompt) });
      } else {
        reply(response, { content: writable ? '已将 src/greeting.txt 更新为 hello agent，并请求执行约定验证命令。' : '已读取样例项目。建议修改 src/greeting.txt，保留约定命令，完成验证后独立审查。' });
      }
    } catch (error) {
      response.writeHead(500, { 'Content-Type': 'application/json' });
      response.end(JSON.stringify({ error: { message: error.message } }));
    }
  });
  await new Promise(resolve => server.listen(0, '127.0.0.1', resolve));
  return `http://127.0.0.1:${server.address().port}/v1`;
}

async function untilTask(id, states, timeout = taskWaitMs) {
  const deadline = Date.now() + timeout;
  let settlementDeadline = 0;
  let task;
  while (Date.now() < Math.max(deadline, settlementDeadline)) {
    task = (await request(`/tasks/${id}`)).data;
    if (states.includes(task.state)) {
      const settled = { AWAITING_ACCEPTANCE: 'SUCCEEDED', WAITING_INPUT: 'WAITING_INPUT' }[task.state];
      if (!settled || task.taskExecution?.state === settled) return task;
      // The final checkpoint and workspace release precede dispatch settlement.
      if (!settlementDeadline) settlementDeadline = Date.now() + 30_000;
    } else if (['FAILED', 'UNKNOWN', 'WAITING_INPUT'].includes(task.state)) {
      throw new Error(`Task ${id} stopped in ${task.state}: ${task.error || JSON.stringify(task.issues || [])}`);
    }
    await new Promise(resolve => setTimeout(resolve, 150));
  }
  throw new Error(`Task ${id} timed out in ${task?.state} (dispatch ${task?.taskExecution?.state || 'missing'}): ${task?.error || ''}`);
}

try {
  await mkdir(path.join(projectPath, 'src'), { recursive: true });
  await writeFile(path.join(projectPath, '.gitattributes'), '* text eol=lf\n');
  await writeFile(path.join(projectPath, '.gitignore'), '.verification-attempts\n.verification-ready\n');
  await writeFile(path.join(projectPath, 'src/greeting.txt'), 'hello\n');
  await writeFile(path.join(projectPath, 'check-reproduction.mjs'), [
    "import assert from 'node:assert/strict';",
    "import { existsSync, readFileSync, writeFileSync } from 'node:fs';",
    "const counter = '.verification-attempts';",
    "const previous = existsSync(counter) ? Number(readFileSync(counter, 'utf8')) : 0;",
    'assert.ok(Number.isSafeInteger(previous) && previous >= 0);',
    "writeFileSync(counter, String(previous + 1));",
    "console.log('verification attempt ' + (previous + 1));",
    'process.exitCode = previous === 0 ? 1 : 0;',
  ].join('\n'));
  await writeFile(path.join(projectPath, 'check-verification-history.mjs'), [
    "import { existsSync } from 'node:fs';",
    "const passed = existsSync('.verification-ready');",
    "console.log(passed ? 'history verification passed' : 'history verification failed');",
    'process.exitCode = passed ? 0 : 1;',
  ].join('\n'));
  await writeFile(path.join(projectPath, 'check-baseline.mjs'), [
    "import { readFileSync } from 'node:fs';",
    "const value = readFileSync('src/greeting.txt', 'utf8').trim();",
    "const original = process.argv[2] === 'original';",
    "if (original || value !== 'hello') {",
    "  console.log(original ? 'Missing address in original greeting' : 'Unexpected additional word');",
    '  process.exitCode = 1;',
    '}',
  ].join('\n'));
  await writeFile(path.join(projectPath, 'verify.mjs'), "import assert from 'node:assert/strict';\nimport {readFileSync} from 'node:fs';\nassert.equal(process.env.WORKBENCH_TOKEN, undefined, 'Project commands must not inherit the platform access token');\nconst value = readFileSync('src/greeting.txt', 'utf8');\nassert.match(value, /^hello(?: agent)?\\n$/);\nconsole.log('greeting format verified: ' + value.trim());\n");
  git('init');
  git('config', 'user.name', 'Workbench Smoke Test');
  git('config', 'user.email', 'smoke@example.invalid');
  git('config', 'core.autocrlf', 'false');
  git('add', '.');
  git('commit', '-m', 'Create isolated smoke fixture');
  const originalHead = git('rev-parse', 'HEAD');

  await check('API rejects missing access token', () => request('/state', undefined, { expected: [401, 403], authorized: false }));
  const state = await check('Core returns persisted state', async () => {
    const value = (await request('/state')).data;
    assert.ok(Array.isArray(value.projects));
    assert.ok(Array.isArray(value.tasks));
    return value;
  });
  const project = await check('Import real Git repository with Chinese and spaced path', async () => {
    const value = (await request('/projects', { name: `Smoke ${Date.now()}`, path: projectPath }, { expected: [200, 201] })).data;
    assert.ok(value.id);
    assert.equal(value.head, originalHead);
    return value;
  });
  await check('Internal stage input rejects unrelated credentials and exposes no management mint endpoint', async () => {
    const grant = (await request('/mcp/access', { projectId: project.id })).data;
    if (typeof grant.token === 'string' && grant.token) mcpTokens.push(grant.token);
    try {
      assert.ok(typeof grant.id === 'string' && grant.id.length > 0, 'Project MCP grant must have an id');
      assert.ok(typeof grant.token === 'string' && grant.token.startsWith('mcp_'), 'Project MCP grant must use its own token scope');
      const endpoint = `/api/mcp/stage-input/${randomUUID()}`;
      const credentials = [['missing', undefined], ['desktop', token], ['project', grant.token], ['fake stage', `stage_${'x'.repeat(43)}`]];
      for (const [label, credential] of credentials) {
        for (const method of ['GET', 'POST']) {
          const response = await fetch(`${baseUrl}${endpoint}`, { method,
            headers: { ...(credential ? { Authorization: `Bearer ${credential}` } : {}), ...(method === 'POST' ? { 'Content-Type': 'application/json', 'MCP-Protocol-Version': '2025-06-18' } : {}) },
            ...(method === 'POST' ? { body: JSON.stringify({ jsonrpc: '2.0', id: 'stage-access-probe', method: 'initialize', params: { protocolVersion: '2025-06-18' } }) } : {}),
            signal: AbortSignal.timeout(20_000) });
          const raw = await response.text();
          assert.ok([401, 403].includes(response.status), `${label} ${method} must not reach internal stage input (HTTP ${response.status})`);
          assert.ok(!raw.includes(token) && !raw.includes(grant.token), 'Stage input denial must not expose credentials');
        }
      }
      for (const endpoint of ['/mcp/stage-input', '/mcp/stage-input/access', '/mcp/stage-input/issue']) {
        const result = await request(endpoint, { projectId: project.id, identity: { projectId: project.id }, lifetimeMs: 60_000 }, { expected: 401, authorized: false });
        assert.ok(!JSON.stringify(result.data).includes('stage_'), 'Management requests must not mint a stage input token');
      }
    } finally {
      if (typeof grant.id === 'string' && grant.id) await request(`/mcp/access/${encodeURIComponent(grant.id)}`, undefined, { method: 'DELETE' });
    }
  });
  await check('Local execution node and repository binding are authoritative and versioned', async () => {
    await request('/execution-nodes', undefined, { expected: 401, authorized: false });
    await request(`/repository-bindings?projectId=${project.id}`, undefined, { expected: 401, authorized: false });
    const nodes = (await request('/execution-nodes')).data, workers = (await request('/workers')).data, bindings = (await request(`/repository-bindings?projectId=${project.id}`)).data;
    assert.equal(nodes.length, 1); assert.equal(nodes[0].deployment, 'LOCAL_PROCESS'); assert.equal(nodes[0].state, 'ONLINE');
    assert.equal(workers[0].executionNodeId, nodes[0].id); assert.ok(Number.isInteger(workers[0].pid)); assert.equal(workers[0].state, 'RUNNING');
    assert.equal(workers[0].deployment, 'LOCAL_PROCESS'); assert.notEqual(workers[0].pid, workers[0].corePid); assert.equal(workers[0].parentPid, workers[0].corePid);
    if (process.env.WORKBENCH_EXPECTED_CORE_PID) assert.equal(workers[0].corePid, Number(process.env.WORKBENCH_EXPECTED_CORE_PID));
    assert.ok(Number.isFinite(Date.parse(workers[0].processStartedAt))); assert.equal(workers[0].controlEnvironmentPresent, false); assert.equal(workers[0].jvmOptionsEnvironmentPresent, false); assert.equal(workers[0].controlPropertiesPresent, false);
    assert.equal(bindings.length, 1); assert.equal(bindings[0].id, project.repositoryBindingId); assert.equal(bindings[0].executionNodeId, nodes[0].id); assert.equal(bindings[0].projectId, project.id);
    await request('/execution-nodes', { id: nodes[0].id, expectedVersion: nodes[0].version, name: 'bad input', enabled: 'true' }, { expected: 400 });
    await request('/execution-nodes', { id: nodes[0].id, expectedVersion: nodes[0].version + 1, name: 'stale configuration', enabled: true }, { expected: 409 });
    await request('/repository-bindings', { projectId: project.id, executionNodeId: nodes[0].id, name: 'relative input', path: 'relative' }, { expected: 400 });
    return { executionNodeId: nodes[0].id, repositoryBindingId: bindings[0].id, workerId: workers[0].id, epoch: workers[0].epoch, workerPid: workers[0].pid, corePid: workers[0].corePid, deployment: workers[0].deployment };
  });
  await check('Search reports source locations and coverage', async () => {
    const value = (await request(`/projects/${project.id}/search?q=hello`)).data;
    assert.ok(value.results.some(result => result.path === 'src/greeting.txt' && result.line === 1));
    assert.ok(value.coverage && value.version);
  });
  await check('Session routes require authentication and preserve server-owned message identity', async () => {
    const health = (await request('/health')).data;
    assert.equal(health.schemaVersion, 20); assert.equal(health.apiVersion, 1);
    const base = `/projects/${project.id}/sessions`;
    await request(base, undefined, { expected: 401, authorized: false });
    await request(`${base}/search?q=background`, undefined, { expected: 401, authorized: false });
    await request(`${base}/search?q=`, undefined, { expected: 400 });
    const session = (await request(base, { title: 'Persistent session fixture' })).data;
    const note = { requestId: 'note_smoke_1', content: '协作背景与验证依据 fulltextmarker hello', role: 'ASSISTANT', kind: 'TASK_GOAL', taskId: 'forged' };
    const first = (await request(`${base}/${session.id}/messages`, note)).data;
    const repeated = (await request(`${base}/${session.id}/messages`, note)).data;
    assert.equal(first.id, repeated.id); assert.equal(first.kind, 'NOTE'); assert.equal(first.role, 'USER'); assert.equal(first.taskId, undefined);
    await request(`${base}/${session.id}/messages`, { ...note, content: 'conflict' }, { expected: 409 });
    await request(`${base}/${session.id}/messages`, { ...note, requestId: 'task:reserved' }, { expected: 400 });
    const page = (await request(`${base}/${session.id}/messages?limit=1`)).data;
    assert.equal(page.messages.length, 1); assert.ok(page.messages[0].sequence > 0);
    const search = (await request(`${base}/search?q=${encodeURIComponent('验证依据')}`)).data;
    assert.equal(search.results.length, 1); assert.equal(search.results[0].messageId, first.id); assert.ok(search.results[0].matchEnd > search.results[0].matchStart);
    assert.equal((await request(`${base}/search?q=FULLTEXTMARKER`)).data.results[0].messageId, first.id);
    assert.equal((await request(`${base}/search?q=${encodeURIComponent('协作')}`)).data.results[0].messageId, first.id);
    await request(`${base}/${session.id}`, { expectedVersion: session.version, isOpen: false });
    await request(`${base}/${session.id}`, { expectedVersion: session.version, title: 'stale' }, { expected: 409 });
    assert.equal((await request(`${base}/${session.id}`)).data.isOpen, false);
    assert.ok((await request(base)).data.sessions.some(item => item.id === session.id));
  });
  const memory = await check('Save project knowledge with an explicit source', async () => {
    const value = (await request('/memories', { projectId: project.id, kind: 'FACT', content: '样例问候 hello 位于 src/greeting.txt。', source: `src/greeting.txt @ ${originalHead}` }, { expected: [200, 201] })).data;
    assert.equal(value.projectId, project.id);
    return value;
  });
  const queryPath = `/projects/${project.id}/queries`;
  const sourceKinds = ['PROJECT_FILES', 'PROJECT_MEMORY', 'SESSION_MESSAGES'];
  const mixedRequest = { requestId: randomUUID(), condition: { kind: 'KEYWORD_V1', query: 'hello', sourceKinds, limit: 3 } };
  const mixedQuery = await check('Search files, active knowledge and session notes in one project query', async () => {
    const { data } = await request(queryPath, mixedRequest);
    assert.ok(['COMPLETED', 'PARTIAL'].includes(data.query.status));
    assert.deepEqual(data.page.candidates.map(row => row.attribution.sourceKind), sourceKinds);
    assert.deepEqual(data.page.candidates.map(row => row.ordinal), [1, 2, 3]);
    assert.equal(data.page.candidates[0].location.relativePath, 'src/greeting.txt');
    assert.equal(data.page.candidates[1].location.memoryId, memory.id);
    assert.equal(data.page.candidates[1].freshness, 'CURRENT');
    assert.equal(data.page.candidates[2].location.kind, 'NOTE');
    assert.equal(data.query.coverage.sources.SESSION_MESSAGES.consistency, 'TRANSACTIONAL_DB_CAPTURE');
    const page = (await request(`${queryPath}/${data.query.id}/candidates?afterOrdinal=1&limit=1`)).data.page;
    assert.equal(page.candidates[0].id, data.page.candidates[1].id);
    assert.equal(page.hasMore, true);
    return data;
  });
  await check('Reject unsupported permission in an imported role template', () => request('/profiles', { name: 'Invalid fixture role', role: 'fixture', instructions: 'Request unsupported authority', capabilities: ['read', 'system.admin'] }, { expected: 400 }));
  await check('Reject cyclic execution plan before dispatch', async () => {
    const stage = (id, dependency) => ({ id, title: id, role: 'developer', dependencies: [dependency], inputs: [], outputs: [id], acceptance: ['verified'], resources: [], permissions: [] });
    const result = (await request('/plans/validate', { stages: [stage('a', 'b'), stage('b', 'a')], permissions: [], maxRoles: 6 })).data;
    assert.equal(result.valid, false);
    assert.ok(result.errors.length > 0);
  });
  const fixtureUrl = await startFixture();
  const route = await check('Configure local protocol test route', async () => {
    const value = (await request('/routes', { name: `Local fixture ${Date.now()}`, engine: 'API', model: 'smoke-model', provider: 'LOCAL_TEST_ONLY', baseUrl: fixtureUrl, enabled: true, apiKey: 'test-only-not-a-secret' }, { expected: [200, 201] })).data;
    assert.ok(value.id);
    return value;
  });
  routeId = route.id;
  routeConfig = route;
  const definition = {
    projectId: project.id,
    title: `SMOKE tool loop ${Date.now()}`,
    goal: 'SMOKE：将 src/greeting.txt 从 hello 改成 hello agent。只修改该文件，执行 node verify.mjs，完成后独立审查。',
    mode: 'PIPELINE', routeId,
    contract: { scope: ['src/greeting.txt'], acceptance: ['src/greeting.txt 内容恰好为 hello agent，尾部保留换行', '约定验证命令执行成功'], commands: ['node verify.mjs'] },
    budget: { maxCalls: 24, reserveCalls: 6 },
    locks: { engine: 'API', model: 'smoke-model', routeId }, includeChanges: false,
  };
  const task = await check('Create task with fixed contract and route locks', async () => {
    const results = await Promise.all([
      request('/tasks', definition, { expected: [200, 201, 409] }),
      request('/tasks', { ...definition, goal: '  ' + definition.goal + '\n' }, { expected: [200, 201, 409] }),
    ]);
    const created = results.filter(result => result.response.ok);
    assert.equal(created.length, 1);
    const value = created[0].data;
    assert.ok(value.id);
    const duplicate = results.find(result => result.response.status === 409);
    assert.equal(duplicate.data.code, 'DUPLICATE_TASK_GOAL');
    assert.equal(duplicate.data.existingTaskId, value.id);
    assert.ok(duplicate.data.error.includes(value.id));
    assert.ok(duplicate.data.error.includes('计划和进度'));
    assert.equal(value.goal, definition.goal);
    assert.equal(value.state, 'DRAFT');
    assert.ok(value.context.some(item => item.id === memory.id));
    assert.ok(value.sessionId);
    const session = (await request(`/projects/${project.id}/sessions/${value.sessionId}`)).data;
    assert.equal(session.projectId, project.id);
    return value;
  });
  await check('One session carries multiple tasks with source goals and scoped activity', async () => {
    const base = `/projects/${project.id}/sessions/${task.sessionId}`;
    const sibling = (await request('/tasks', { ...definition, title: 'Sibling session task', goal: 'SMOKE sibling: review the project background without executing the primary task', sessionId: task.sessionId })).data;
    assert.equal(sibling.sessionId, task.sessionId); assert.equal(sibling.state, 'DRAFT');
    const goals = (await request(`${base}/messages`)).data.messages;
    assert.deepEqual(goals.map(message => message.taskId), [task.id, sibling.id]);
    assert.ok(goals.every(message => message.kind === 'TASK_GOAL'));
    assert.deepEqual(goals.map(message => message.content), [definition.goal, sibling.goal]);
    const activity = (await request(`${base}/events`)).data.events;
    assert.ok(activity.some(event => event.taskId === task.id)); assert.ok(activity.some(event => event.taskId === sibling.id));
    assert.ok(activity.every(event => [task.id, sibling.id].includes(event.taskId)));
    await request(base, { expectedVersion: 1, isOpen: false });
    assert.equal((await request(`/tasks/${task.id}`)).data.state, 'DRAFT');
  });
  await check('Reject route that does not match the hard model lock', async () => {
    const before = calls.length;
    await request('/tasks', { ...definition, goal: `${definition.goal}\nSMOKE_LOCK`, locks: { model: 'different-model' } }, { expected: 409 });
    assert.equal(calls.length, before);
  });
  await check('Reject acceptance before required execution and evidence', async () => {
    const { response } = await request(`/tasks/${task.id}/accept`, {}, { expected: null });
    assert.ok(response.status >= 400 && response.status < 500);
  });
  await request(`/tasks/${task.id}/approve`, {});
  const finished = await check('Execute actual Java API tool loop, verification and independent review', async () => {
    const value = await untilTask(task.id, ['AWAITING_ACCEPTANCE']);
    assert.ok(value.workspace);
    assert.equal(await readFile(path.join(value.workspace, 'src/greeting.txt'), 'utf8'), 'hello agent\n');
    assert.ok(calls.some(call => call.kind === 'implementation' && call.completedTools >= 3));
    assert.ok(calls.some(call => call.kind === 'review'));
    assert.ok(value.evidence.some(evidence => evidence.kind === 'BASELINE' && evidence.status === 'PASSED'));
    assert.ok(value.evidence.filter(evidence => evidence.kind === 'VERIFICATION').every(evidence => evidence.status === 'PASSED'));
    assert.ok(value.evidence.some(evidence => evidence.exitCode === 0 && evidence.version));
    assert.ok(value.budget.usedCalls > 0 && value.budget.usedCalls <= value.budget.maxCalls);
    return value;
  });
  await check('Writer evidence precedes the matching platform checks and preserves receipt identities', async () => {
    const { verificationTimeline: timeline, evidence } = finished;
    assert.equal(timeline.schemaVersion, 1);
    assert.equal(timeline.taskId, task.id);
    assert.deepEqual(timeline.comparisons.map(item => item.result), ['BOTH_PASSED']);
    assert.deepEqual(timeline.comparisons[0].baselineEvidenceIds, [evidence.find(item => item.kind === 'BASELINE').id]);
    assert.equal(timeline.reports.length, 1);
    const [report] = timeline.reports;
    const writer = evidence.find(item => item.stage === 'implement' && item.kind === 'AGENT');
    assert.equal(report.state, 'BOUND');
    assert.equal(report.evidenceId, writer.id);
    assert.equal(report.version, writer.version);
    assert.equal(report.reportedAt, writer.createdAt);
    assert.deepEqual(report.checks.map(item => item.command), finished.contract.commands);
    for (const receipt of report.checks) {
      const check = evidence.find(item => item.id === receipt.evidenceId);
      assert.equal(check.kind, 'VERIFICATION');
      assert.equal(check.taskExecutionId, writer.taskExecutionId);
      assert.equal(check.version, writer.version);
      assert.equal(receipt.checkedAt, check.createdAt);
      assert.equal(receipt.status, 'PASSED');
      assert.equal(receipt.timing, 'AFTER');
      assert.ok(Date.parse(receipt.acknowledgedAt) >= Date.parse(receipt.checkedAt));
    }
  });
  await check('Agent runs persist real calls, scoped pages and evidence identity', async () => {
    await request(`/tasks/${task.id}/agent-runs`, undefined, { expected: 401, authorized: false });
    const base = `/projects/${project.id}/sessions/${task.sessionId}/agent-runs`;
    await request(`${base}?state=FORGED`, undefined, { expected: 400 });
    await request(`${base}?before=-1`, undefined, { expected: 400 });
    const page = (await request(`/tasks/${task.id}/agent-runs`)).data;
    assert.equal(page.runs.length, 3); assert.equal(page.hasMore, false);
    assert.ok(page.runs.every(run => run.taskId === task.id && run.rootTaskId === task.id && run.state === 'SUCCEEDED' && run.elapsedMs >= 0));
    assert.equal(page.runs.reduce((sum, run) => sum + run.calls, 0), finished.budget.usedCalls);
    assert.equal(page.runs.filter(run => run.reserved).length, 1);
    assert.ok(page.runs.every(run => finished.evidence.some(item => item.id === run.evidenceId && item.agentRunId === run.id)));
    assert.ok(!JSON.stringify(page).includes('test-only-not-a-secret'));
    const first = (await request(`${base}?limit=1`)).data;
    assert.equal(first.runs.length, 1); assert.equal(first.hasMore, true);
    const second = (await request(`${base}?limit=1&before=${first.cursor}`)).data;
    assert.notEqual(first.runs[0].id, second.runs[0].id);
    assert.equal((await request(`${base}?state=FAILED`)).data.runs.length, 0);
  });
  await check('Durable root attempt keeps its original action, owner and execution receipt', async () => {
    for (const endpoint of ['task-executions', 'dispatch-actions']) {
      await request(`/tasks/${task.id}/${endpoint}`, undefined, { expected: 401, authorized: false });
      await request(`/tasks/${task.id}/${endpoint}?state=FORGED`, undefined, { expected: 400 });
      await request(`/tasks/${task.id}/${endpoint}?before=-1`, undefined, { expected: 400 });
    }
    const executions = (await request(`/tasks/${task.id}/task-executions?limit=1`)).data;
    const actions = (await request(`/tasks/${task.id}/dispatch-actions?limit=1`)).data;
    assert.equal(executions.executions.length, 1); assert.equal(actions.actions.length, 1); assert.equal(executions.hasMore, false);
    const original = executions.executions[0], action = actions.actions[0];
    assert.equal(original.id, finished.taskExecutionId); assert.equal(original.dispatchActionId, finished.dispatchActionId);
    assert.equal(original.state, 'SUCCEEDED'); assert.equal(original.taskStateAtEnd, 'AWAITING_ACCEPTANCE'); assert.equal(original.attempt, 1);
    assert.equal(action.id, original.dispatchActionId); assert.equal(action.taskExecutionId, original.id); assert.equal(action.state, 'SETTLED'); assert.equal(action.dispatchCount, 1);
    assert.equal(action.ownerCorePid, (await request('/health')).data.corePid); assert.ok(action.ownerCoreSessionId); assert.ok(action.ownerCoreStartedAt);
    assert.equal(original.budgetAtEnqueue.usedCalls, 0); assert.equal(original.budgetAtStart.usedCalls, 0); assert.equal(original.budgetAtEnd.usedCalls, finished.budget.usedCalls);
    for (const records of [(await request(`/tasks/${task.id}/agent-runs`)).data.runs, (await request(`/tasks/${task.id}/model-requests`)).data.requests,
      (await request(`/tasks/${task.id}/worker-leases?limit=100`)).data.leases, (await request(`/tasks/${task.id}/operations`)).data, finished.evidence]) {
      assert.ok(records.length); assert.ok(records.every(record => record.taskExecutionId === original.id && record.dispatchActionId === action.id));
    }
  });
  await check('Model request trace binds each API round to budget, usage and provider receipt', async () => {
    const endpoint = `/tasks/${task.id}/model-requests`;
    await request(endpoint, undefined, { expected: 401, authorized: false });
    await request(`${endpoint}?state=FORGED`, undefined, { expected: 400 });
    await request(`${endpoint}?before=-1`, undefined, { expected: 400 });
    const page = (await request(endpoint)).data;
    assert.equal(page.requests.length, finished.budget.usedCalls);
    assert.ok(page.requests.every(value => value.state === 'SUCCEEDED' && value.httpStatus === 200 && value.elapsedMs >= 0));
    assert.ok(page.requests.every(value => value.providerRequestId?.startsWith('provider-') && value.responseId?.startsWith('fixture-')));
    assert.ok(page.requests.every(value => value.usage.inputTokens === 40 && value.usage.outputTokens === 20 && value.usage.cachedInputTokens === 'UNKNOWN'));
    assert.ok(page.requests.every(value => value.inputDigest.length === 64 && value.inputBytes > 0 && !value.input && !value.messages));
    assert.ok(page.requests.every(value => typeof value.inputPreview === 'string' && value.inputPreview.length <= 6000 && typeof value.inputTruncated === 'boolean'));
    assert.ok(!JSON.stringify(page).includes('test-only-not-a-secret'));
    const runId = page.requests[0].agentRunId;
    const scoped = (await request(`${endpoint}?runId=${runId}`)).data;
    assert.ok(scoped.requests.length > 0 && scoped.requests.every(value => value.agentRunId === runId));
    const newest = (await request(`${endpoint}?limit=1`)).data;
    const older = (await request(`${endpoint}?limit=1&before=${newest.cursor}`)).data;
    assert.notEqual(newest.requests[0].id, older.requests[0].id);
    assert.equal((await request(`${endpoint}?q=${encodeURIComponent(page.requests[0].responseId)}`)).data.requests.length, 1);
    assert.equal((await request(`${endpoint}?state=FAILED`)).data.requests.length, 0);
  });
  await check('Usage trends derive UTC totals from the original persisted requests without extra model calls', async () => {
    const beforeCalls = calls.length;
    const records = (await request(`/tasks/${task.id}/model-requests?limit=100`)).data.requests;
    const endpoint = `/projects/${project.id}/usage-trends?days=7&taskId=${encodeURIComponent(task.id)}`;
    const trend = (await request(endpoint)).data;
    assert.equal(trend.schemaVersion, 1); assert.equal(trend.source, 'MODEL_REQUEST'); assert.equal(trend.timeZone, 'UTC'); assert.equal(trend.bucket, 'DAY');
    assert.deepEqual(trend.scope, { projectId: project.id, sessionId: '', taskId: task.id });
    assert.equal(trend.days, 7); assert.equal(trend.buckets.length, 7); assert.equal(trend.summary.recordCount, records.length); assert.equal(trend.summary.hasRecords, true);
    assert.equal(trend.cost, 'UNKNOWN'); assert.equal(trend.cliInternalRequests, 'UNKNOWN');
    const observed = trend.summary.units.API_REQUEST;
    assert.equal(observed.recordCount, records.length); assert.equal(observed.states.SUCCEEDED, records.length); assert.equal(observed.states.DISPATCHING, 0);
    for (const [field, perRequest] of [['inputTokens', 40], ['outputTokens', 20]]) {
      assert.deepEqual(observed.tokens[field], { observedSum: perRequest * records.length, knownCount: records.length, unknownCount: 0, total: perRequest * records.length, overflow: false });
    }
    for (const field of ['cachedInputTokens', 'reasoningTokens']) {
      assert.deepEqual(observed.tokens[field], { observedSum: 0, knownCount: 0, unknownCount: records.length, total: 'UNKNOWN', overflow: false });
    }
    for (const unit of ['CLI_SESSION', 'UNKNOWN']) {
      assert.equal(trend.summary.units[unit].recordCount, 0); assert.equal(trend.summary.units[unit].hasRecords, false);
      assert.equal(trend.summary.units[unit].tokens.inputTokens.total, 'UNKNOWN');
    }
    let bucketRecords = 0;
    for (const [index, bucket] of trend.buckets.entries()) {
      const from = Date.parse(`${bucket.date}T00:00:00Z`), next = from + 86_400_000;
      assert.equal(from, Date.parse(trend.from) + index * 86_400_000);
      const expected = records.filter(record => Date.parse(record.createdAt) >= from && Date.parse(record.createdAt) < next).length;
      assert.equal(bucket.recordCount, expected); assert.equal(bucket.hasRecords, expected > 0); bucketRecords += bucket.recordCount;
      assert.equal(bucket.units.API_REQUEST.tokens.inputTokens.total, expected ? expected * 40 : 'UNKNOWN');
    }
    assert.equal(bucketRecords, records.length); assert.equal(Date.parse(trend.toExclusive) - Date.parse(trend.from), 7 * 86_400_000);
    assert.ok(!JSON.stringify(trend).includes('inputPreview')); assert.ok(!JSON.stringify(trend).includes('test-only-not-a-secret'));
    assert.equal(calls.length, beforeCalls); assert.equal((await request(`/tasks/${task.id}`)).data.budget.usedCalls, finished.budget.usedCalls);
  });
  await check('Usage trend filters reject invalid scope and keep an empty session distinct from reported zero', async () => {
    const endpoint = `/projects/${project.id}/usage-trends`;
    await request(endpoint, undefined, { expected: 401, authorized: false });
    for (const days of ['0', '8', '91', '-7', '7.0', 'invalid']) await request(`${endpoint}?days=${days}`, undefined, { expected: 400 });
    await request(`${endpoint}?sessionId=missing`, undefined, { expected: 404 });
    await request(`${endpoint}?taskId=missing`, undefined, { expected: 404 });
    const session = (await request(`/projects/${project.id}/sessions`, { title: 'Empty usage trend fixture' })).data;
    await request(`${endpoint}?sessionId=${encodeURIComponent(session.id)}&taskId=${encodeURIComponent(task.id)}`, undefined, { expected: 404 });
    for (const days of [7, 30, 90]) {
      const empty = (await request(`${endpoint}?days=${days}&sessionId=${encodeURIComponent(session.id)}`)).data;
      assert.equal(empty.days, days); assert.equal(empty.buckets.length, days); assert.equal(empty.summary.recordCount, 0); assert.equal(empty.summary.hasRecords, false);
      for (const unit of ['API_REQUEST', 'CLI_SESSION', 'UNKNOWN']) {
        assert.deepEqual(empty.summary.units[unit].tokens.inputTokens, { observedSum: 0, knownCount: 0, unknownCount: 0, total: 'UNKNOWN', overflow: false });
      }
      assert.ok(empty.buckets.every(bucket => !bucket.hasRecords && bucket.recordCount === 0));
    }
  });
  await check('Preserve source Git worktree and staged state', async () => {
    assert.equal(await readFile(path.join(projectPath, 'src/greeting.txt'), 'utf8'), 'hello\n');
    assert.equal(git('status', '--porcelain'), '');
    assert.equal(git('rev-parse', 'HEAD'), originalHead);
    assert.notEqual(path.resolve(finished.workspace), path.resolve(projectPath));
  });
  await check('Diff and evidence are bound to the delivered version', async () => {
    const value = (await request(`/tasks/${task.id}/diff`)).data;
    assert.ok(value.diff.includes('hello agent'));
    assert.equal(value.version, finished.version);
    assert.equal(finished.review.version, finished.version);
  });
  await check('Persistent events can be replayed with a cursor', async () => {
    const first = (await request(`/tasks/${task.id}/events?after=0&limit=2`)).data;
    assert.ok(first.events.length > 0 && first.events.length <= 2);
    const second = (await request(`/tasks/${task.id}/events?after=${first.cursor}&limit=2`)).data;
    const ids = new Set(first.events.map(event => event.id));
    assert.ok(second.events.every(event => !ids.has(event.id)));
  });
  await check('Reject acceptance and export when content changes after review', async () => {
    const file = path.join(finished.workspace, 'src/greeting.txt');
    await writeFile(file, 'changed after review\n');
    try {
      await request(`/tasks/${task.id}/accept`, {}, { expected: 409 });
      await request(`/tasks/${task.id}/export`, undefined, { expected: 409 });
      assert.equal((await request(`/tasks/${task.id}`)).data.state, 'AWAITING_ACCEPTANCE');
    } finally {
      await writeFile(file, 'hello agent\n');
    }
  });
  await check('Manual acceptance records completion without writing source', async () => {
    await request(`/tasks/${task.id}/accept`, {});
    const value = (await request(`/tasks/${task.id}`)).data;
    assert.equal(value.state, 'COMPLETED');
    assert.equal(await readFile(path.join(projectPath, 'src/greeting.txt'), 'utf8'), 'hello\n');
  });
  await check('Repeated goal points to the accepted result without creating a task or requesting a model', async () => {
    const before = calls.length;
    const duplicate = await request('/tasks', { ...definition, title: 'Another title for the original goal' }, { expected: 409 });
    assert.ok(duplicate.data.error.includes(task.id));
    assert.ok(duplicate.data.error.includes('已验收'));
    const state = (await request('/state')).data;
    const matches = state.tasks.filter(item => item.projectId === project.id && item.goal === definition.goal);
    assert.deepEqual(matches.map(item => item.id), [task.id]);
    assert.equal(matches[0].state, 'COMPLETED');
    assert.ok(matches[0].acceptedAt);
    assert.equal(matches[0].sessionId, task.sessionId);
    assert.equal(calls.length, before);
  });
  await check('Export portable delivery archive', async () => {
    const archive = await deliveryArchive(task.id);
    assert.ok(archive.includes(Buffer.from('agent-runs.json')), '交付包必须包含运行记录');
    assert.ok(archive.includes(Buffer.from('model-requests.json')), '交付包必须包含请求追踪');
    assert.ok(archive.includes(Buffer.from('verification-timeline.json')), '交付包必须包含答复和平台检查的时间关系');
    await writeFile(path.join(fixture, 'delivery.zip'), archive);
  });
  await check('Generate and publish a read-only Workflow candidate with its original request', async () => {
    const agents = await request(`/agent-definitions?projectId=${project.id}`);
    const actor = agents.data.find(item => item.id === 'agent-research' && item.enabled);
    assert.ok(actor, 'The built-in read-only workflow role must be enabled');
    workflowCandidate = { name: 'Smoke read-only Workflow', dsl: { dslVersion: 1, inputs: ['goal', 'contract', 'context', 'baseline'], maxParallel: 1, nodes: [
      { id: 'inspect', kind: 'INVESTIGATE', title: 'Inspect the retained source', role: actor.role, goal: 'Inspect the source and retain its evidence without modifying the project.',
        definitionId: actor.id, definitionVersion: actor.version, dependencies: [], inputs: ['goal', 'contract', 'context', 'baseline'], outputs: ['inspect:result'], scope: actor.scope,
        permissions: ['read'], maxCalls: 2, timeoutSeconds: 60, acceptance: ['Source evidence is retained'], termination: 'Stop after reporting evidence.' },
    ] } };
    const requestId = randomUUID();
    const body = { requestId, maxCalls: 2, instructions: 'Inspect the source and create one read-only investigation stage.', definitionIds: [actor.id],
      expectedVersion: finished.version, expectedSnapshotDigest: finished.workflow?.snapshotDigest || '', expectedRunId: finished.workflowRunId || '' };
    await request(`/tasks/${task.id}/workflow-generations`, body);
    const deadline = Date.now() + 90_000;
    let generation;
    while (Date.now() < deadline) {
      generation = (await request(`/tasks/${task.id}/workflow-generations`)).data.find(item => item.requestId === requestId);
      if (generation && ['COMPLETED', 'INVALID', 'FAILED', 'UNKNOWN', 'CANCELLED'].includes(generation.state)) break;
      await new Promise(resolveWait => setTimeout(resolveWait, 100));
    }
    assert.ok(generation, 'The original generation request must retain a durable record');
    assert.equal(generation.state, 'COMPLETED', JSON.stringify(generation));
    assert.equal(generation.id, `${task.id}:${requestId}`); assert.equal(generation.sequence, 1);
    const proposal = (await request(`/tasks/${task.id}/workflow-proposals/${generation.proposalId}`)).data;
    assert.equal(proposal.state, 'VALIDATED'); assert.equal(proposal.generationId, generation.id);
    assert.equal(proposal.agentRunId, generation.agentRunId); assert.ok(proposal.sourceDigest.length === 64);
    const publish = { name: workflowCandidate.name, expectedSourceDigest: proposal.sourceDigest };
    const publishEndpoint = `/tasks/${task.id}/workflow-proposals/${proposal.id}/publish`;
    const publishDeadline = Date.now() + 30_000;
    let first;
    let pendingPublish;
    while (Date.now() < publishDeadline) {
      pendingPublish = await request(publishEndpoint, publish, { expected: [200, 409] });
      if (pendingPublish.response.status === 200) { first = pendingPublish.data; break; }
      assert.equal(pendingPublish.data.error, '根执行尚未结束，请等待执行结束回执后继续');
      await new Promise(resolveWait => setTimeout(resolveWait, 100));
    }
    assert.ok(first, `Wait for root execution settlement before publish; last response=${JSON.stringify(pendingPublish?.data)}`);
    const repeated = (await request(publishEndpoint, publish)).data;
    assert.equal(first.version.id, repeated.version.id); assert.equal(first.version.version, 1);
    assert.equal(first.version.source, 'GENERATED'); assert.equal(first.version.sourceVersionId, proposal.id);
    await request(publishEndpoint, { ...publish, name: 'Conflicting retry' }, { expected: 409 });
    const originalAfterPublish = (await request(`/tasks/${task.id}`)).data;
    assert.equal(originalAfterPublish.workflow, undefined, 'Publishing does not silently replace the task pinned workflow');
    const archive = await deliveryArchive(task.id);
    const json = name => JSON.parse(zipEntry(archive, name).toString('utf8'));
    assert.ok(archive.includes(Buffer.from('workflow-generations.json')));
    const generations = json('workflow-generations.json'), proposals = json('workflow-proposals.json');
    assert.equal(generations.length, 1); assert.equal(generations[0].id, generation.id);
    assert.equal(generations[0].taskId, task.id); assert.equal(generations[0].requestId, requestId);
    assert.equal(generations[0].proposalId, proposal.id); assert.equal(generations[0].agentRunId, generation.agentRunId);
    assert.equal(generations[0].dispatchActionId, originalAfterPublish.dispatchActionId);
    assert.equal(proposals.length, 1); assert.equal(proposals[0].generationId, generations[0].id);
    assert.equal(proposals[0].state, 'PUBLISHED'); assert.equal(proposals[0].sourceDigest, proposal.sourceDigest);
    const history = (await request('/workflows')).data.flatMap(item => item.id === first.definition.id ? [item] : []);
    assert.equal(history.length, 1); assert.equal(history[0].version, 1);
    await writeFile(path.join(fixture, 'workflow-delivery.zip'), archive);
    const workflowSelection = { definitionId: first.definition.id, version: first.version.version, digest: first.version.digest };
    const readiness = await check('Workflow readiness exposes exact routes and declared inputs without credentials or execution', async () => {
      const beforeCalls = calls.length, beforeTasks = (await request('/state')).data.tasks.map(item => item.id).sort();
      const value = (await request('/workflows/readiness', { projectId: project.id, routeId, locks: definition.locks, selection: workflowSelection })).data;
      const serialized = JSON.stringify(value);
      assert.ok(!serialized.includes('test-only-not-a-secret')); assert.ok(!serialized.includes(token));
      const rootRoute = { id: route.id, version: route.version, name: route.name, engine: route.engine,
        provider: route.provider, model: route.model, baseUrl: route.baseUrl,
        requireOsSandbox: false, osSandboxNetwork: 'DENY' };
      assert.ok(Number.isInteger(value.rootRoute.version) && value.rootRoute.version > 0);
      assert.deepEqual(value, { rootRoute, blockers: [], extraRoutes: [], nodes: first.version.dsl.nodes.map(node => ({
        id: node.id, title: node.title, inputs: node.inputs, rootInputs: node.inputs.filter(input => first.version.dsl.inputs.includes(input)), blockers: [], route: rootRoute,
        nativeRouteSelectable: false,
      })) });
      const stale = await request('/tasks', { ...definition, title: 'SMOKE stale Workflow root route', goal: `${definition.goal}\nSMOKE_WORKFLOW_STALE_ROOT`, workflow: { ...workflowSelection,
        rootRouteVersion: value.rootRoute.version + 1, allowedRouteVersions: {} } }, { expected: 409 });
      assert.equal(stale.data.error, '根运行路由版本已变化，请重新检查流程路由');
      assert.deepEqual((await request('/state')).data.tasks.map(item => item.id).sort(), beforeTasks);
      assert.equal(calls.length, beforeCalls);
      return value;
    });
    const workflowTask = await request('/tasks', { ...definition, title: 'SMOKE published Workflow execution', goal: 'SMOKE: investigate src/greeting.txt with the just-published Workflow, retain evidence, verify it and stop at root review.',
      workflow: { ...workflowSelection, rootRouteVersion: readiness.rootRoute.version, allowedRouteVersions: {} } });
    assert.equal(workflowTask.data.state, 'DRAFT'); assert.equal(workflowTask.data.workflow.definitionId, first.definition.id);
    assert.equal(workflowTask.data.workflow.version, first.version.version); assert.equal(workflowTask.data.workflow.digest, first.version.digest);
    await check('Task Workflow readiness preserves the pinned route and digest without task or model request changes', async () => {
      const endpoint = `/tasks/${workflowTask.data.id}`, before = (await request(endpoint)).data;
      const beforeCalls = calls.length, beforeRequests = (await request(`${endpoint}/model-requests`)).data;
      const value = (await request(`${endpoint}/workflow-readiness`, workflowSelection)).data;
      assert.deepEqual(value, readiness);
      assert.equal(value.rootRoute.id, before.routeSnapshot.id); assert.equal(value.rootRoute.version, before.routeSnapshot.version);
      assert.deepEqual({ definitionId: before.workflow.definitionId, version: before.workflow.version, digest: before.workflow.digest }, workflowSelection);
      assert.deepEqual((await request(endpoint)).data, before);
      assert.deepEqual(beforeRequests.requests, []); assert.deepEqual((await request(`${endpoint}/model-requests`)).data, beforeRequests);
      assert.equal(calls.length, beforeCalls);
    });
    await request(`/tasks/${workflowTask.data.id}/approve`, {});
    const workflowFinished = await check('Execute the published Workflow with separate root verification and review', async () => {
      const result = await untilTask(workflowTask.data.id, ['AWAITING_ACCEPTANCE']);
      assert.equal(await readFile(path.join(result.workspace, 'src/greeting.txt'), 'utf8'), 'hello\n');
      assert.equal(result.verification.status, 'PASSED'); assert.equal(result.review.status, 'APPROVED');
      const runs = (await request(`/tasks/${result.id}/workflow-runs`)).data.runs;
      assert.equal(runs.length, 1); assert.equal(runs[0].state, 'SUCCEEDED'); assert.equal(runs[0].definitionVersion, first.version.version);
      const attempts = (await request(`/tasks/${result.id}/workflow-runs/${runs[0].id}/attempts`)).data.attempts;
      assert.equal(attempts.length, 1); assert.equal(attempts[0].nodeId, 'inspect'); assert.equal(attempts[0].state, 'SUCCEEDED');
      assert.equal(attempts[0].definitionId, actor.id); assert.equal(attempts[0].definitionVersion, actor.version);
      assert.equal(git('status', '--porcelain'), '', 'Workflow execution must retain the real source repository');
      return result;
    });
    await request(`/tasks/${workflowFinished.id}/accept`, {});
    const workflowArchive = await deliveryArchive(workflowFinished.id);
    const workflowJson = name => JSON.parse(zipEntry(workflowArchive, name).toString('utf8'));
    assert.deepEqual(workflowJson('workflow-runs.json').map(run => run.id), [(await request(`/tasks/${workflowFinished.id}/workflow-runs`)).data.runs[0].id]);
    assert.equal(workflowJson('workflow-node-attempts.json')[0].state, 'SUCCEEDED');
    assert.ok(workflowJson('agent-runs.json').some(run => run.workflowNodeId === 'inspect'));
    await writeFile(path.join(fixture, 'workflow-execution-delivery.zip'), workflowArchive);
    return { generationId: generation.id, proposalId: proposal.id, definitionId: first.definition.id, versionId: first.version.id,
      workflowTaskId: workflowFinished.id, workflowRunId: workflowJson('workflow-runs.json')[0].id, nodeAttemptId: workflowJson('workflow-node-attempts.json')[0].id };
  });
  await selectionProtocol.verify({ request, check, definition, mixedQuery, project, untilTask });
  await check('Disable knowledge while preserving its revision', async () => {
    const value = (await request(`/memories/${memory.id}`, { status: 'DISABLED' }, { method: 'PATCH' })).data;
    assert.equal(value.status, 'DISABLED');
    assert.ok(value.version > memory.version);
  });
  await check('Replay the original mixed query with withdrawn knowledge redacted', async () => {
    const { data } = await request(queryPath, mixedRequest);
    assert.equal(data.query.id, mixedQuery.query.id);
    const stale = data.page.candidates[1];
    assert.equal(stale.id, mixedQuery.page.candidates[1].id);
    assert.equal(stale.freshness, 'STALE');
    assert.equal(stale.excerpt, '');
    assert.equal(stale.location.matchedText, undefined);
    assert.equal(stale.location.source, undefined);
    assert.equal(data.page.candidates[2].freshness, 'CURRENT');
  });
  for (const mode of ['LEAD', 'ROUNDTABLE']) {
    await check(`Complete ${mode} stages under the same root budget`, async () => {
      const start = calls.length;
      const goal = `${definition.goal}\nSMOKE_MODE_${mode}` + (mode === 'ROUNDTABLE' ? '\n每段限 48 字。' : '');
      const budget = mode === 'ROUNDTABLE' ? { maxCalls: 25, reserveCalls: 6 } : definition.budget;
      const created = (await request('/tasks', { ...definition, mode, title: `SMOKE ${mode} ${Date.now()}`, goal, budget }, { expected: [200, 201] })).data;
      assert.ok(created.context.every(item => item.id !== memory.id));
      await request(`/tasks/${created.id}/approve`, {});
      const result = await untilTask(created.id, ['AWAITING_ACCEPTANCE'], mode === 'ROUNDTABLE' ? collaborationWaitMs : taskWaitMs);
      assert.equal(await readFile(path.join(result.workspace, 'src/greeting.txt'), 'utf8'), 'hello agent\n');
      assert.ok(result.budget.usedCalls <= result.budget.maxCalls);
      assert.ok(result.budget.usedDevelopmentCalls <= result.budget.maxCalls - result.budget.reserveCalls);
      if (mode === 'ROUNDTABLE') {
        assert.equal(result.roundtableHandoffVersion, 6);
        assert.equal(result.roundtableCorrectionVersion, 2);
        assert.equal(result.roundtableParagraphLimit, 48);
        assert.equal(calls.length - start, 21);
        assert.equal(result.budget.usedCalls, 21);
        assert.equal(result.budget.usedDevelopmentCalls, 19);
        assert.equal(result.budget.usedReservedCalls, 2);
        const proposals = calls.slice(start).filter(call => call.stage === 'PROPOSAL');
        assert.deepEqual(proposals.map(call => call.completedTools), [0, 1, 0, 1, 0, 1]);
        assert.ok(proposals.every(call => !call.proposalIncludesPriorHandoffs));
        const baseline = result.evidence.find(item => item.kind === 'BASELINE');
        const discussion = result.evidence.filter(item => item.roundtable);
        assert.deepEqual(discussion.map(item => item.roundtable.phase), ['PROPOSAL', 'PROPOSAL', 'PROPOSAL', 'CRITIQUE', 'CRITIQUE', 'CRITIQUE', 'SYNTHESIS']);
        const greetingHash = createHash('sha256').update('hello\n').digest('hex');
        for (const { inputVersion, roundtable } of discussion) {
          assert.equal(inputVersion, baseline.version);
          assert.equal(roundtable.schemaVersion, 1);
          if (roundtable.phase === 'SYNTHESIS') {
            assert.equal(roundtable.comparison.references, 9);
            assert.deepEqual(roundtable.comparison.citedSources, ['S2']);
            assert.ok(roundtable.pending.includes('请用独立验证核对同源质疑的结论'));
            assert.deepEqual(roundtable.comparison.sourceSummary, {
              baselineReferences: 0, fileReferences: 9, confirmedFileReferences: 9, distinctFileContents: 1,
            });
            const reads = discussion.slice(3, 6).map(item => item.roundtable.fileReads['src/greeting.txt']);
            assert.equal(new Set(reads.map(read => read.receiptDigest)).size, 3);
            assert.ok(reads.every(read => read.sha256 === greetingHash && /^[0-9a-f]{64}$/.test(read.receiptDigest)));
            assert.deepEqual(roundtable.comparison.entries, roundtableRoles.flatMap(({ quote, test }, proposal) =>
              roundtableRoles.map((_, critique) => ({ proposal: `P${proposal + 1}`, critique: `C${critique + 1}`, state: 'FINAL', source: 'S2',
                basis: 'FILE_READ', readReceiptDigest: reads[critique].receiptDigest,
                opinionSha256: createHash('sha256').update(quote.length + ':' + quote + test).digest('hex') }))));
            assert.deepEqual(roundtable.verdicts, roundtable.comparison.entries.map(({ proposal, critique, opinionSha256 }) => ({
              proposal, critique, stance: verdicts[proposal + critique], opinionSha256,
              evidenceId: discussion[2 + Number(critique.slice(1))].id,
            })));
            assert.ok(roundtable.pending.includes('C2 对 P2 的质疑待核实'));
            assert.deepEqual(roundtable.correction, { requested: ['T2', 'P2C3'], format: 'FIELDS' });
            assert.equal(roundtable.followupCalls, 1);
            assert.deepEqual(JSON.parse(roundtable.initialOutput).answer, synthesisDraft);
            assert.equal(JSON.parse(roundtable.initialOutput).verdicts.P2C3, undefined);
            assert.deepEqual(JSON.parse(roundtable.finalOutput), { corrections: { T2: synthesisBody.summary, P2C3: verdicts.P2C3 } });
            assert.deepEqual(roundtable.paragraphCheck, { limit: 48, initialLongest: synthesisDraft.summary.length, finalLongest: synthesisBody.summary.length });
          } else {
            assert.equal(roundtable.comparison, undefined);
            assert.equal(roundtable.correction, undefined);
            assert.equal(roundtable.followupCalls, 0);
          }
          assert.equal(roundtable.independentSupportStatus, 'UNVERIFIED');
          assert.equal(roundtable.coverage, roundtable.phase === 'PROPOSAL' ? 'RECORDED' : 'COMPLETE');
          if (roundtable.phase === 'PROPOSAL') continue;
          assert.deepEqual(roundtable.sources.map(item => [item.label, item.kind]), [['S1', 'BASELINE'], ['S2', 'FILE']]);
          const [check, file] = roundtable.sources;
          assert.equal(check.evidenceId, baseline.id);
          assert.equal(file.path, 'src/greeting.txt');
          assert.equal(file.sha256, greetingHash);
          assert.deepEqual(file.proposals, ['P1', 'P2', 'P3']);
          if (roundtable.phase === 'CRITIQUE') {
            assert.deepEqual(roundtable.assessments, roundtableRoles.map(({ quote, test }, index) => ({
              proposal: `P${index + 1}`, quote, test, source: file.label, evidenceId: discussion[index].id,
            })));
          } else {
            assert.deepEqual(roundtable.decisions, roundtableRoles.map(({ reason }, index) => ({
              critique: `C${index + 1}`, reason, evidenceId: discussion[index + 3].id,
            })));
          }
        }
      }
      await request(`/tasks/${created.id}/accept`, {});
      if (mode === 'ROUNDTABLE') {
        const archive = await deliveryArchive(created.id);
        const json = name => JSON.parse(zipEntry(archive, name).toString('utf8'));
        const task = json('task.json');
        const action = json('dispatch-actions.json').find(item => item.id === task.dispatchActionId);
        assert.equal(action.authorization.roundtableHandoffVersion, 6);
        assert.equal(action.authorization.roundtableCorrectionVersion, 2);
        const synthesis = task.evidence.find(item => item.roundtable?.phase === 'SYNTHESIS');
        assert.deepEqual(JSON.parse(synthesis.output), synthesisBody);
        assert.deepEqual(synthesis.roundtable, result.evidence.find(item => item.id === synthesis.id).roundtable);
        const requests = json('model-requests.json').filter(item => item.agentRunId === synthesis.agentRunId).sort((a, b) => a.sequence - b.sequence);
        assert.equal(requests.length, 3);
        assert.ok(requests.every(item => item.workerLeaseId === synthesis.workerLeaseId && item.state === 'SUCCEEDED'));
        assert.equal(requests[1].id, synthesis.roundtable.initialRequestId);
        assert.equal(requests[2].id, synthesis.roundtable.finalRequestId);
      }
      assert.equal(git('status', '--porcelain'), '');
    });
  }
  await check('Actual dynamic team shares the root budget, adopts dependencies and preserves MCP source in the ZIP', async () => {
    const api = async (url, body) => (await request(url, body)).data;
    await request('/agent-definitions', undefined, { authorized: false, expected: 401 });
    const definitions = await api(`/agent-definitions?projectId=${project.id}`);
    const selected = definitions.filter(item => ['agent-developer', 'agent-reviewer'].includes(item.id)); assert.equal(selected.length, 2);
    const collaboration = { enabled: true, definitionIds: selected.map(item => item.id), definitionVersions: Object.fromEntries(selected.map(item => [item.id, item.version])), maxActive: 3, maxDepth: 2, maxTotal: 2 };
    const mcp = await configureTeamMcp(api, project.id, fixtureUrl.replace(/\/v1$/, '/team-mcp'));
    const teamDefinition = { ...definition, goal: teamGoal, title: `SMOKE actual team ${Date.now()}`, mode: 'LEAD', contract: { ...definition.contract, scope: ['**'] }, budget: { maxCalls: 40, reserveCalls: 6 }, collaboration, mcpBindings: [mcp.binding], mcpBudget: { maxCalls: 2, maxDurationMs: 10000 } };
    const rootCount = (await api('/state')).tasks.length;
    await request('/tasks', { ...teamDefinition, collaboration: { ...collaboration, definitionVersions: { ...collaboration.definitionVersions, 'agent-developer': 9999 } } }, { expected: 409 });
    assert.equal((await api('/state')).tasks.length, rootCount);
    const created = await api('/tasks', teamDefinition); assert.ok(created.teamId); assert.equal(created.state, 'DRAFT');
    assert.deepEqual(created.collaboration.definitions.map(item => [item.id, item.version]), selected.map(item => [item.id, item.version]));
    await request(`/tasks/${created.id}/team`, undefined, { authorized: false, expected: 401 });
    await request(`/tasks/${created.id}/team/messages`, undefined, { authorized: false, expected: 401 });
    const message = { requestId: 'team_smoke_note_1', content: userNote, sender: 'forged-model', modelRequestId: 'forged-request' };
    const first = await api(`/tasks/${created.id}/team/messages`, message), repeated = await api(`/tasks/${created.id}/team/messages`, message);
    assert.equal(first.sender, 'USER'); assert.equal(first.requestId, ''); assert.equal(first.id, repeated.id);
    await request(`/tasks/${created.id}/team/messages`, { ...message, content: 'conflicting retry' }, { expected: 409 });
    await api(`/tasks/${created.id}/approve`, {});
    const result = await untilTask(created.id, ['AWAITING_ACCEPTANCE'], collaborationWaitMs);
    const observed = await verifyTeamResult(api, result, teamProtocol);
    assert.equal((await api('/state')).tasks.length, rootCount + 1, 'Children must not create independent root tasks or budgets');
    assert.equal(git('status', '--porcelain'), ''); assert.equal(await readFile(path.join(projectPath, 'src/greeting.txt'), 'utf8'), 'hello\n');
    await api(`/tasks/${created.id}/accept`, {}); assert.equal((await api(`/tasks/${created.id}`)).state, 'COMPLETED');
    const archive = await deliveryArchive(created.id);
    const json = name => JSON.parse(zipEntry(archive, name).toString('utf8'));
    assert.equal(json('team.json').agents.length, 2); assert.equal(json('team-operations.json').length, 1); assert.equal(json('team-operations.json')[0].state, 'ACKNOWLEDGED');
    assert.equal(json('team-operations.json')[0].id, observed.writer.integrations[0].operationId);
    assert.equal(json('team-messages.json').length, 2); assert.equal(json('model-requests.json').length, result.budget.usedCalls);
    assert.equal(json('worker-leases.json').length, observed.workerLeases.length); assert.ok(json('worker-leases.json').every(lease => !Object.hasOwn(lease, 'claimDigest')));
    assert.equal(json('execution.json').repositoryBindingId, result.execution.repositoryBindingId); assert.equal(json('workers.json')[0].id, observed.workers[0].id);
    assert.equal(json('mcp-operations.json')[0].agentRunId, observed.writer.agentRunId); assert.equal(json('mcp-operations.json')[0].modelRequestId, observed.mcp[0].modelRequestId);
    assert.ok(json('agent-runs.json').some(run => run.id === observed.reader.agentRunId)); assert.match(zipEntry(archive, 'changes.patch').toString('utf8'), /parent change preserved/);
    await writeFile(path.join(fixture, 'team-delivery.zip'), archive);
    teamReports.push({ taskId: created.id, teamId: created.teamId, rootCalls: result.budget.usedCalls, children: observed.team.agents.map(agent => ({ id: agent.id, agentRunId: agent.agentRunId, state: agent.state, dependsOn: agent.dependsOn, integrationState: agent.integrationState })), mcpSource: observed.mcp[0], calls: teamProtocol.calls, externalMcpCalls: teamProtocol.mcpCalls.length, zipSourcesVerified: true });
    await api('/mcp/servers', { ...mcp.server, enabled: false });
  });
  await check('Partial delivery preserves the exact patch and receipt once without accepting or adopting it', async () => {
    const draft = { ...definition, title: 'SMOKE partial delivery', goal: definition.goal + '\n保留待确认的文案。' };
    const created = (await request('/tasks', draft, { expected: [200, 201] })).data;
    const endpoint = '/tasks/' + created.id;
    const submit = endpoint + '/partial-delivery';
    await request(endpoint + '/approve', {});
    const before = await untilTask(created.id, ['AWAITING_ACCEPTANCE']);
    assert.equal(before.partialDeliveryProtocolVersion, 1);
    const previousCalls = calls.length;
    const body = {
      expectedState: before.state, expectedVersion: before.version, expectedUpdatedAt: before.updatedAt,
      confirmedFacts: '已更新问候并完成约定验证。', failedAttempts: '尚未取得最终文案确认。',
      openIssues: '确认问候内容。', artifacts: 'src/greeting.txt 和验证记录', resumeConditions: '取得新文案后重新验证。',
    };
    await request(submit, body, { authorized: false, expected: 401 });
    await request(submit, { ...body, expectedUpdatedAt: 'old' }, { expected: 409 });
    await request(submit, { ...body, openIssues: '' }, { expected: 400 });
    const [first, retry] = await Promise.all([request(submit, body), request(submit, body)]);
    const closed = (await request(endpoint)).data;
    assert.equal(closed.state, 'CLOSED');
    assert.equal(closed.outcome, 'PARTIAL');
    assert.equal(closed.acceptanceRecord, undefined);
    assert.equal(closed.acceptedAt, undefined);
    assert.ok(closed.partialDelivery.id);
    assert.equal(closed.partialDelivery.sourceUpdatedAt, before.updatedAt);
    assert.equal(closed.partialDelivery.sourceState, before.state);
    assert.equal(closed.partialDelivery.taskExecutionId, before.taskExecutionId);
    assert.equal(closed.partialDelivery.version, before.version);
    assert.equal(closed.partialDelivery.openIssues, body.openIssues);
    assert.deepEqual(first.data.partialDelivery, closed.partialDelivery);
    assert.deepEqual(retry.data.partialDelivery, closed.partialDelivery);
    assert.deepEqual(closed.budget, before.budget);
    assert.deepEqual(closed.evidence, before.evidence);
    const summary = (await request('/state')).data.tasks.find(item => item.id === created.id);
    assert.equal(summary.outcome, 'PARTIAL');
    assert.equal(summary.partialDelivery, undefined);
    await request(submit, { ...body, artifacts: '替换说明' }, { expected: 409 });
    await request(endpoint + '/accept', {}, { expected: 409 });
    await request(endpoint + '/resume', {}, { expected: 409 });
    const archive = await deliveryArchive(created.id);
    const json = name => JSON.parse(zipEntry(archive, name).toString('utf8'));
    const events = zipEntry(archive, 'events.jsonl').toString('utf8').trim().split('\n').map(line => JSON.parse(line));
    assert.equal(events.filter(event => event.type === 'PARTIAL_DELIVERY').length, 1);
    assert.equal(events.some(event => event.type === 'ACCEPTED'), false);
    assert.equal(json('manifest.json').outcome, 'PARTIAL');
    assert.equal(json('manifest.json').workspaceMatchesRecordedVersion, true);
    assert.deepEqual(json('task.json').partialDelivery, closed.partialDelivery);
    assert.deepEqual(json('repository-integrations.json').candidates, []);
    assert.match(zipEntry(archive, 'changes.patch').toString('utf8'), /hello agent/);
    await writeFile(path.join(fixture, 'partial-delivery.zip'), archive);
    const replacement = (await request('/tasks', draft, { expected: [200, 201] })).data;
    assert.notEqual(replacement.id, created.id);
    assert.equal(replacement.state, 'DRAFT');
    assert.equal(calls.length, previousCalls);
    assert.equal(git('status', '--porcelain'), '');
  });
  await check('An invalid goal closes once before dispatch with its plan, stop reason and no model charge', async () => {
    const draft = { ...definition, title: 'SMOKE invalid goal', goal: definition.goal + '\n计划中的新入口已取消。' };
    const previousCalls = calls.length;
    const created = (await request('/tasks', draft, { expected: [200, 201] })).data;
    const endpoint = '/tasks/' + created.id;
    const submit = endpoint + '/blocked-delivery';
    const before = (await request(endpoint)).data;
    assert.equal(before.state, 'DRAFT');
    assert.equal(before.blockedDeliveryProtocolVersion, 1);
    const body = {
      expectedState: before.state, expectedVersion: '', expectedTaskExecutionId: '', expectedUpdatedAt: before.updatedAt,
      reason: 'GOAL_INVALID', confirmedFacts: '入口需求已经撤销。', failedAttempts: '尚未执行',
      openIssues: '是否需要替代入口', artifacts: '任务计划和完成约定', resumeConditions: '确认新的入口和范围。',
    };
    await request(submit, body, { authorized: false, expected: 401 });
    await request(submit, { ...body, reason: 'OTHER' }, { expected: 400 });
    await request(submit, { ...body, expectedTaskExecutionId: 'another-attempt' }, { expected: 409 });
    const [first, retry] = await Promise.all([request(submit, body), request(submit, body)]);
    const closed = (await request(endpoint)).data;
    assert.equal(closed.state, 'CLOSED');
    assert.equal(closed.outcome, 'BLOCKED');
    assert.equal(closed.blockedDelivery.reason, 'GOAL_INVALID');
    assert.equal(closed.blockedDelivery.sourceState, 'DRAFT');
    assert.equal(closed.blockedDelivery.taskExecutionId, '');
    assert.equal(closed.blockedDelivery.sourceUpdatedAt, before.updatedAt);
    assert.equal(closed.blockedDelivery.resumeConditions, body.resumeConditions);
    assert.deepEqual(first.data.blockedDelivery, closed.blockedDelivery);
    assert.deepEqual(retry.data.blockedDelivery, closed.blockedDelivery);
    assert.deepEqual(closed.budget, before.budget);
    assert.deepEqual(closed.plan, before.plan);
    assert.equal(closed.partialDelivery, undefined);
    assert.equal(closed.acceptanceRecord, undefined);
    assert.equal(closed.acceptedAt, undefined);
    const summary = (await request('/state')).data.tasks.find(item => item.id === created.id);
    assert.equal(summary.outcome, 'BLOCKED');
    assert.equal(summary.blockedDelivery, undefined);
    await request(submit, { ...body, reason: 'PREREQUISITE_CHANGED' }, { expected: 409 });
    await request(endpoint + '/approve', {}, { expected: 409 });
    await request(endpoint + '/accept', {}, { expected: 409 });
    const archive = await deliveryArchive(created.id);
    const json = name => JSON.parse(zipEntry(archive, name).toString('utf8'));
    const events = zipEntry(archive, 'events.jsonl').toString('utf8').trim().split('\n').map(line => JSON.parse(line));
    assert.equal(events.filter(event => event.type === 'BLOCKED_DELIVERY').length, 1);
    assert.equal(json('manifest.json').outcome, 'BLOCKED');
    assert.deepEqual(json('task.json').blockedDelivery, closed.blockedDelivery);
    assert.deepEqual(json('model-requests.json'), []);
    assert.deepEqual(json('task-executions.json'), []);
    assert.deepEqual(json('repository-integrations.json').candidates, []);
    assert.equal(zipEntry(archive, 'changes.patch').length, 0);
    await writeFile(path.join(fixture, 'blocked-delivery.zip'), archive);
    const replacement = (await request('/tasks', draft, { expected: [200, 201] })).data;
    assert.notEqual(replacement.id, created.id);
    assert.equal(replacement.state, 'DRAFT');
    assert.equal(calls.length, previousCalls);
  });
  await check('Three identical reviews produce one replan with original evidence and no extra model request', async () => {
    const draft = { ...definition, title: 'SMOKE replan', goal: definition.goal + '\nSMOKE_REPLAN' };
    const start = calls.length;
    const created = (await request('/tasks', draft, { expected: [200, 201] })).data;
    const endpoint = '/tasks/' + created.id;
    await request(endpoint + '/approve', {});
    const waiting = await untilTask(created.id, ['WAITING_INPUT'], collaborationWaitMs);
    assert.equal(waiting.taskExecution.state, 'WAITING_INPUT');
    const plan = waiting.repairReplan;
    assert.equal(waiting.repairRounds, 2);
    assert.equal(waiting.review.status, 'CHANGES_REQUESTED');
    assert.equal(waiting.pendingRepair, undefined);
    assert.equal(plan.schemaVersion, 1);
    assert.equal(plan.trigger, 'review');
    assert.equal(plan.taskId, created.id);
    assert.equal(plan.taskExecutionId, waiting.taskExecutionId);
    assert.equal(plan.version, waiting.version);
    assert.equal(plan.steps.length, 3);
    const reviews = waiting.evidence.filter(item => item.kind === 'REVIEW');
    assert.equal(reviews.length, 3);
    assert.equal(new Set(reviews.map(item => item.output)).size, 1);
    assert.deepEqual(plan.failureEvidenceIds, reviews.map(item => item.id));
    assert.equal(calls.length - start, waiting.budget.usedCalls);
    assert.equal(calls.slice(start).filter(call => call.stage === 'REPAIR' && !call.completedTools).length, 2);
    const summary = (await request('/state')).data.tasks.find(item => item.id === created.id);
    assert.equal(summary.repairReplan, undefined);
    await request(endpoint + '/accept', {}, { expected: 409 });
    const archive = await deliveryArchive(created.id);
    const json = name => JSON.parse(zipEntry(archive, name).toString('utf8'));
    assert.deepEqual(json('task.json').repairReplan, plan);
    const events = zipEntry(archive, 'events.jsonl').toString('utf8').trim().split('\n').map(line => JSON.parse(line));
    assert.equal(events.filter(event => event.type === 'REPAIR_REPLAN').length, 1);
    assert.equal(json('repository-integrations.json').candidates.length, 0);
    assert.equal(json('model-requests.json').length, waiting.budget.usedCalls);
    assert.equal(calls.length - start, waiting.budget.usedCalls);
    assert.equal(git('status', '--porcelain'), '');
    await writeFile(path.join(fixture, 'repair-replan.zip'), archive);
  });
  for (const strengthening of [false, true]) {
    const name = strengthening ? 'An explicit file review approves a strengthened check on the original version'
      : 'A passing command and a generic approval cannot hide a removed assertion';
    await check(name, async () => {
      const marker = strengthening ? 'SMOKE_CHECK_CHANGE_ADD' : 'SMOKE_CHECK_CHANGE_REMOVE';
      const draft = { ...definition, goal: marker + ' 更新问候语检查，保留已有格式约定。', title: marker,
        contract: { ...definition.contract, acceptance: ['问候语格式符合原约定，末尾保留换行'], scope: ['verify.mjs'], reviewFiles: ['verify.mjs'] } };
      const original = await readFile(path.join(projectPath, 'verify.mjs'), 'utf8');
      const start = calls.length;
      const created = (await request('/tasks', draft, { expected: [200, 201] })).data;
      const endpoint = '/tasks/' + created.id;
      await request(endpoint + '/approve', {});
      const result = await untilTask(created.id, ['AWAITING_ACCEPTANCE', 'WAITING_INPUT']);
      assert.equal(result.verification.status, 'PASSED');
      assert.equal(result.state, strengthening ? 'AWAITING_ACCEPTANCE' : 'WAITING_INPUT');
      assert.equal(result.review.status, strengthening ? 'APPROVED' : 'CHANGES_REQUESTED');
      assert.equal(result.repairRounds, 0);
      const reviews = result.evidence.filter(item => item.kind === 'REVIEW');
      assert.equal(reviews.length, 1);
      const report = reviews[0].verificationChanges;
      assert.equal(report.version, result.version);
      assert.equal(report.baselineVersion, result.baselineVersion);
      assert.equal(report.files.length, 1);
      const [file] = report.files;
      assert.equal(file.path, 'verify.mjs');
      assert.ok(file.reasons.includes('COMMAND'));
      assert.equal(file.beforeSha256, createHash('sha256').update(original).digest('hex'));
      const changed = await readFile(path.join(result.workspace, 'verify.mjs'), 'utf8');
      assert.equal(file.afterSha256, createHash('sha256').update(changed).digest('hex'));
      assert.equal(changed.includes('assert.match(value'), strengthening);
      assert.deepEqual(calls.slice(start).filter(c => c.kind === 'review' && c.completedTools).map(c => c.sawCheckChanges), [true]);
      await request(endpoint + '/accept', {}, { expected: strengthening ? 200 : 409 });
      const archive = await deliveryArchive(created.id);
      const archived = JSON.parse(zipEntry(archive, 'task.json').toString('utf8'));
      assert.equal(archived.state, strengthening ? 'COMPLETED' : 'WAITING_INPUT');
      assert.deepEqual(archived.evidence.find(item => item.id === reviews[0].id).verificationChanges, report);
      assert.equal(await readFile(path.join(projectPath, 'verify.mjs'), 'utf8'), original);
      assert.equal(git('status', '--porcelain'), '');
      await writeFile(path.join(fixture, marker + '.zip'), archive);
    });
  }
  await check('Separate a pre-existing failure from a possible regression and preserve the original command receipts', async () => {
    const commands = ['node check-baseline.mjs original', 'node check-baseline.mjs changed'];
    const draft = { ...definition, title: 'SMOKE_BASELINE_COMPARISON', goal: definition.goal + '\nSMOKE_BASELINE_COMPARISON',
      contract: { ...definition.contract, commands } };
    const start = calls.length;
    const created = (await request('/tasks', draft, { expected: [200, 201] })).data;
    const endpoint = '/tasks/' + created.id;
    await request(endpoint + '/approve', {});
    const waiting = await untilTask(created.id, ['WAITING_INPUT'], collaborationWaitMs);
    const baseline = waiting.evidence.filter(item => item.kind === 'BASELINE');
    const checks = waiting.evidence.filter(item => item.kind === 'VERIFICATION');
    const { comparisons } = waiting.verificationTimeline;
    assert.equal(waiting.baselineCheck, 'FAILED');
    assert.equal(waiting.verification.status, 'FAILED');
    assert.notEqual(waiting.baselineVersion, waiting.version);
    assert.deepEqual(baseline.map(item => item.command), commands);
    assert.deepEqual(baseline.map(item => item.status), ['FAILED', 'PASSED']);
    assert.equal(comparisons.length, 6);
    assert.equal(checks.length, comparisons.length);
    for (const [index, comparison] of comparisons.entries()) {
      const before = baseline[index % commands.length];
      const after = checks[index];
      assert.equal(comparison.evidenceId, after.id);
      assert.deepEqual(comparison.baselineEvidenceIds, [before.id]);
      assert.equal(comparison.baselineVersion, before.version);
      assert.equal(comparison.version, after.version);
      assert.equal(comparison.command, before.command);
      assert.equal(after.command, before.command);
      assert.equal(after.status, 'FAILED');
      assert.deepEqual(comparison.environmentChanges, []);
      assert.equal(comparison.result, before.status === 'FAILED' ? 'REPEATED_FAILURE' : 'POSSIBLE_REGRESSION');
    }
    assert.equal(waiting.evidence.some(item => item.kind === 'REVIEW'), false);
    await request(endpoint + '/accept', {}, { expected: 409 });
    const archive = await deliveryArchive(created.id);
    const json = name => JSON.parse(zipEntry(archive, name).toString('utf8'));
    assert.deepEqual(json('verification-timeline.json'), waiting.verificationTimeline);
    assert.deepEqual(json('task.json').evidence, waiting.evidence);
    assert.equal(json('repository-integrations.json').candidates.length, 0);
    assert.equal(calls.length - start, waiting.budget.usedCalls);
    assert.equal(git('status', '--porcelain'), '');
    await writeFile(path.join(fixture, 'baseline-comparison.zip'), archive);
  });
  await check('Limit same-version reproductions to two additional attempts and preserve root evidence', async () => {
    const draft = { ...definition, title: 'SMOKE_REPRODUCTION', goal: definition.goal + '\nSMOKE_REPRODUCTION',
      contract: { ...definition.contract, commands: ['node check-reproduction.mjs'] } };
    const start = calls.length;
    const created = (await request('/tasks', draft, { expected: [200, 201] })).data;
    const endpoint = '/tasks/' + created.id;
    await request(endpoint + '/approve', {});
    const waiting = await untilTask(created.id, ['WAITING_INPUT'], collaborationWaitMs);
    const baseline = waiting.evidence.filter(item => item.kind === 'BASELINE');
    const checks = waiting.evidence.filter(item => item.kind === 'VERIFICATION');
    const reproductions = waiting.evidence.filter(item => item.kind === 'REPRODUCTION');
    assert.equal(waiting.baselineVersion, waiting.version);
    assert.equal(waiting.verification.status, 'FAILED');
    assert.equal(waiting.repairRounds, 2);
    assert.equal(baseline.length, 1);
    assert.equal(baseline[0].status, 'FAILED');
    assert.equal(checks.length, 3);
    assert.ok(checks.every(item => item.status === 'PASSED'));
    assert.deepEqual(reproductions.map(item => item.reproduction.attempt), [1, 2]);
    for (const item of reproductions) {
      assert.equal(item.status, 'PASSED');
      assert.equal(item.version, waiting.version);
      assert.equal(item.resultVersion, waiting.version);
      assert.equal(item.reproduction.rootTaskId, created.id);
      assert.equal(item.reproduction.sourceEvidenceId, checks[0].id);
      assert.equal(item.reproduction.opposingEvidenceId, baseline[0].id);
      assert.equal(item.reproduction.limit, 2);
      assert.ok(Number.isSafeInteger(item.elapsedMs) && item.elapsedMs >= 0);
    }
    assert.equal(await readFile(path.join(waiting.workspace, '.verification-attempts'), 'utf8'), '6');
    assert.equal(waiting.verificationTimeline.comparisons.length, 5);
    assert.ok(waiting.verificationTimeline.comparisons.every(item => item.result === 'SUSPECTED_FLAKY'));
    assert.equal(waiting.evidence.some(item => item.kind === 'REVIEW'), false);
    assert.equal(calls.length - start, waiting.budget.usedCalls);
    await request(endpoint + '/accept', {}, { expected: 409 });
    await request(endpoint + '/revalidate', {});
    await request(endpoint + '/resume', {});
    const revalidated = await untilTask(created.id, ['WAITING_INPUT'], collaborationWaitMs);
    assert.notEqual(revalidated.taskExecutionId, waiting.taskExecutionId);
    assert.deepEqual(revalidated.evidence.filter(item => item.kind === 'REPRODUCTION'), reproductions);
    assert.equal(await readFile(path.join(waiting.workspace, '.verification-attempts'), 'utf8'), '7');
    assert.equal(revalidated.verification.status, 'FAILED');
    assert.equal(revalidated.verificationTimeline.comparisons.length, 6);
    assert.ok(revalidated.verificationTimeline.comparisons.every(item => item.result === 'SUSPECTED_FLAKY'));
    assert.deepEqual(revalidated.budget, waiting.budget);
    assert.equal(calls.length - start, waiting.budget.usedCalls);
    const archive = await deliveryArchive(created.id);
    assert.deepEqual(JSON.parse(zipEntry(archive, 'task.json').toString('utf8')).evidence, revalidated.evidence);
    assert.deepEqual(JSON.parse(zipEntry(archive, 'verification-timeline.json').toString('utf8')), revalidated.verificationTimeline);
    await assert.rejects(readFile(path.join(projectPath, '.verification-attempts')), { code: 'ENOENT' });
    assert.equal(git('status', '--porcelain'), '');
    await writeFile(path.join(fixture, 'verification-reproduction.zip'), archive);
  });
  await check('Revalidation compares original historical executions and shares the two-attempt reproduction limit', async () => {
    const draft = { ...definition, title: 'SMOKE_REPRODUCTION_HISTORY', goal: definition.goal + '\nSMOKE_REPRODUCTION_HISTORY',
      contract: { ...definition.contract, commands: ['node check-verification-history.mjs'] } };
    const start = calls.length;
    const created = (await request('/tasks', draft, { expected: [200, 201] })).data;
    const endpoint = '/tasks/' + created.id;
    await request(endpoint + '/approve', {});
    const original = await untilTask(created.id, ['WAITING_INPUT'], collaborationWaitMs);
    const baseline = original.evidence.filter(item => item.kind === 'BASELINE');
    assert.equal(baseline.length, 1);
    assert.equal(original.baselineVersion, original.version);
    assert.equal(original.verification.status, 'FAILED');
    assert.equal(original.evidence.filter(item => item.kind === 'VERIFICATION').length, 3);
    assert.equal(original.evidence.some(item => item.kind === 'REPRODUCTION'), false);
    assert.equal(original.verificationTimeline.comparisons.length, 3);
    assert.ok(original.verificationTimeline.comparisons.every(item => item.result === 'REPEATED_FAILURE'));
    await writeFile(path.join(original.workspace, '.verification-ready'), 'ready\n');
    await request(endpoint + '/revalidate', {});
    await request(endpoint + '/resume', {});
    const retried = await untilTask(created.id, ['WAITING_INPUT'], collaborationWaitMs);
    assert.notEqual(retried.taskExecutionId, original.taskExecutionId);
    assert.equal(retried.version, original.version);
    assert.equal(retried.verification.status, 'FAILED');
    const checks = retried.evidence.filter(item => item.kind === 'VERIFICATION');
    const reproductions = retried.evidence.filter(item => item.kind === 'REPRODUCTION');
    assert.equal(checks.length, 4);
    assert.equal(checks[3].status, 'PASSED');
    assert.deepEqual(reproductions.map(item => item.reproduction.attempt), [1, 2]);
    for (const item of reproductions) {
      assert.equal(item.status, 'PASSED');
      assert.equal(item.reproduction.rootTaskId, created.id);
      assert.equal(item.reproduction.sourceEvidenceId, checks[3].id);
      assert.equal(item.reproduction.opposingEvidenceId, baseline[0].id);
      assert.equal(item.taskExecutionId, retried.taskExecutionId);
      assert.notEqual(item.taskExecutionId, baseline[0].taskExecutionId);
    }
    assert.equal(retried.verificationTimeline.comparisons.length, 6);
    assert.ok(retried.verificationTimeline.comparisons.slice(3).every(item => item.result === 'SUSPECTED_FLAKY'));
    assert.deepEqual(retried.budget, original.budget);
    assert.equal(calls.length - start, original.budget.usedCalls);
    await request(endpoint + '/accept', {}, { expected: 409 });
    const archive = await deliveryArchive(created.id);
    assert.deepEqual(JSON.parse(zipEntry(archive, 'task.json').toString('utf8')).evidence, retried.evidence);
    assert.deepEqual(JSON.parse(zipEntry(archive, 'verification-timeline.json').toString('utf8')), retried.verificationTimeline);
    await assert.rejects(readFile(path.join(projectPath, '.verification-ready')), { code: 'ENOENT' });
    assert.equal(git('status', '--porcelain'), '');
    await writeFile(path.join(fixture, 'verification-history.zip'), archive);
  });
  await check('Cancel an in-flight task and keep source intact', async () => {
    const start = calls.length;
    const value = (await request('/tasks', { ...definition, title: `SMOKE cancel ${Date.now()}`, goal: `${definition.goal}\nSMOKE_DELAY` }, { expected: [200, 201] })).data;
    await request(`/tasks/${value.id}/approve`, {});
    // 准备 Git 现场和基线检查使用普通任务等待额度。取消计时从确认原请求在途后开始。
    const approvedAt = Date.now();
    const deadline = approvedAt + taskWaitMs;
    const delayedCall = () => calls.find((call, index) => index >= start && call.delayed && Date.parse(call.arrivedAt) <= deadline);
    let observed;
    while (!delayedCall() && Date.now() < deadline) {
      observed = (await request(`/tasks/${value.id}`)).data;
      const facts = { at: new Date().toISOString(), taskId: value.id, state: observed.state, error: observed.error, taskExecution: observed.taskExecution,
        activeOperation: observed.activeOperation, activeStageId: observed.activeStageId, modelCalls: calls.length - start };
      if (JSON.stringify({ ...facts, at: undefined }) !== JSON.stringify({ ...cancellationObservations.at(-1), at: undefined })) cancellationObservations.push(facts);
      if (['FAILED', 'UNKNOWN', 'WAITING_INPUT'].includes(observed.state)) break;
      await new Promise(resolve => setTimeout(resolve, 100));
    }
    if (!delayedCall()) {
      const endpoints = ['task-executions?limit=100', 'dispatch-actions?limit=100', 'operations', 'model-requests?limit=100', 'worker-leases?limit=100', 'events?after=0&limit=100'];
      const snapshots = await Promise.allSettled(endpoints.map(endpoint => request(`/tasks/${value.id}/${endpoint}`)));
      cancellationObservations.push({ at: new Date().toISOString(), taskId: value.id, boundary: 'MODEL_REQUEST_NOT_OBSERVED_BEFORE_CANCELLATION', task: observed,
        snapshots: snapshots.map((result, index) => ({ endpoint: endpoints[index], ...(result.status === 'fulfilled' ? { data: result.value.data } : { error: result.reason.message }) })) });
    }
    assert.ok(delayedCall(), `The delayed model request must actually start before cancellation; task=${value.id}, state=${observed?.state || 'UNOBSERVED'}, error=${observed?.error || ''}`);
    const pending = delayedRequests.find(request => request.callNumber === delayedCall().number);
    await request(`/tasks/${value.id}/pause`, { expectedTaskExecutionId: 'previous-attempt' }, { expected: 409 });
    const active = (await request(`/tasks/${value.id}`)).data;
    assert.ok(active.taskExecutionId);
    assert.equal(active.state, 'RUNNING');
    assert.equal(active.userStopRequestId, undefined);
    assert.ok(pending && !pending.releasedAt && !pending.closedAt, 'The exact delayed response must still be held when cancellation is requested');
    const cancellingAt = Date.now();
    cancellationObservations.push({ at: new Date(cancellingAt).toISOString(), taskId: value.id, boundary: 'EXACT_DELAYED_RESPONSE_HELD_BEFORE_CANCEL',
      callNumber: pending.callNumber, preparationMs: cancellingAt - approvedAt, preparationLimitMs: taskWaitMs });
    await request(`/tasks/${value.id}/cancel`, {});
    releaseDelayed();
    const cancelled = await untilTask(value.id, ['CANCELLED', 'UNKNOWN'], 30_000);
    cancellationObservations.push({ at: new Date().toISOString(), taskId: value.id, boundary: 'CANCELLATION_OBSERVED',
      callNumber: pending.callNumber, state: cancelled.state, elapsedMs: Date.now() - cancellingAt });
    assert.ok(['CANCELLED', 'UNKNOWN'].includes(cancelled.state));
    if (cancelled.state === 'UNKNOWN') assert.ok(cancelled.error || cancelled.issues?.length || cancelled.evidence?.length);
    const stoppedCalls = calls.length;
    await new Promise(resolve => setTimeout(resolve, 1_700));
    assert.equal(calls.length, stoppedCalls, 'Cancellation must prevent follow-up model requests');
    assert.equal(git('status', '--porcelain'), '');
  });
  console.log(`Passed ${checks.length} checks. This validates a local protocol fixture, not an external provider. Initial task count: ${state.tasks.length}.`);
} catch (error) {
  console.error(error.stack || error.message);
  process.exitCode = 1;
} finally {
  releaseDelayed();
  if (routeId) {
    try { await request('/routes', { ...routeConfig, id: routeId, enabled: false }, { expected: null }); } catch { /* Keep the report even if the core stopped. */ }
  }
  if (server) {
    server.closeAllConnections();
    await new Promise(resolve => server.close(resolve));
  }
  const report = { createdAt: new Date().toISOString(), platform: process.platform, status: process.exitCode ? 'failed' : 'passed', baseUrl, fixture, projectPath, checks, calls, teams: teamReports, cancellationObservations, delayedRequests, scope: 'Local deterministic model protocol fixture only; not external provider, CLI or cross-platform certification.' };
  const serialized = JSON.stringify(report, (_key, value) => typeof value === 'string'
    ? mcpTokens.reduce((safe, secret) => safe.replaceAll(secret, '[REDACTED_MCP_TOKEN]'), value.replaceAll(token, '[REDACTED]').replaceAll('test-only-not-a-secret', '[REDACTED_FIXTURE_KEY]'))
    : value, 2);
  const reportFile = path.join(fixture, 'smoke-report.json');
  await writeFile(reportFile, serialized);
  console.log(`Report: ${reportFile}`);
  if (process.env.WORKBENCH_REPORT_PATH) {
    const reportCopy = path.resolve(process.env.WORKBENCH_REPORT_PATH);
    await mkdir(path.dirname(reportCopy), { recursive: true });
    await writeFile(reportCopy, serialized);
    console.log(`Report copy: ${reportCopy}`);
  }
}
