import assert from 'node:assert/strict';
import { spawn, execFileSync } from 'node:child_process';
import { createHash, randomUUID } from 'node:crypto';
import { appendFileSync, mkdirSync, mkdtempSync, readFileSync, writeFileSync } from 'node:fs';
import { createServer } from 'node:http';
import { join, relative, resolve } from 'node:path';
import { javaHome } from './java-runtime.mjs';
import { retrievalChildEnvironment } from './retrieval-quality-environment.mjs';

const root = resolve('.');
mkdirSync(join(root, '.runtime'), { recursive: true });
const directory = mkdtempSync(join(root, '.runtime/agent-markdown-http-'));
const version = JSON.parse(readFileSync(join(root, 'package.json'), 'utf8')).version;
const jar = join(root, `core/target/agent-workbench-core-${version}.jar`);
const hash = bytes => createHash('sha256').update(bytes).digest('hex');
const jarDigest = hash(readFileSync(jar));
const driverSource = readFileSync(new URL(import.meta.url));
writeFileSync(join(directory, 'driver-source.mjs'), driverSource, { flag: 'wx' });
const token = randomUUID(), checks = [], lifecycles = [], calls = [], fixtureErrors = [], unapprovedCommandRejections = [];
const pause = milliseconds => new Promise(done => setTimeout(done, milliseconds));
const source = join(directory, '中文 candidate source');
mkdirSync(join(source, 'src'), { recursive: true });
writeFileSync(join(source, 'src/source.txt'), 'base\n');
writeFileSync(join(source, 'outside.txt'), 'outside candidate scope\n');
writeFileSync(join(source, 'verify.mjs'), "import {existsSync} from 'node:fs'; import {readFileSync} from 'node:fs'; if (existsSync('fail-verify')) process.exit(1); if (readFileSync('src/source.txt', 'utf8').includes('TRUNCATED')) process.stdout.write('x'.repeat(600000)); else console.log('original sample verified');\n");
const gitConfig = join(directory, 'empty-git-config'), hooks = join(directory, 'empty-hooks');
writeFileSync(gitConfig, ''); mkdirSync(hooks);
const gitIsolation = { configPath: gitConfig, hooksPath: hooks };
const fixtureEnv = retrievalChildEnvironment(process.env, directory, 0, token, gitIsolation);
function git(...args) {
  return execFileSync('git', ['-C', source, ...args], { env: fixtureEnv, encoding: 'utf8', windowsHide: true }).trim();
}
git('init', '--initial-branch=main'); git('config', 'user.name', 'Candidate protocol fixture');
git('config', 'user.email', 'candidate@example.invalid'); git('config', 'core.autocrlf', 'false');
git('add', '.'); git('commit', '-m', 'original candidate sample');

// Local deterministic HTTP responses exercise the actual Jar, Workers, SQLite and Git copies.
const model = createServer(async (incoming, response) => {
  try {
    const chunks = [];
    for await (const chunk of incoming) chunks.push(chunk);
    const body = JSON.parse(Buffer.concat(chunks).toString('utf8'));
    assert.equal(incoming.url, '/v1/chat/completions'); assert.equal(body.model, 'candidate-fixture');
    const messages = body.messages || [], names = (body.tools || []).map(value => value.function?.name);
    const prompt = messages.filter(value => ['system', 'user'].includes(value.role)).map(value => String(value.content)).join('\n');
    const results = messages.filter(value => value.role === 'tool');
    const stage = prompt.match(/阶段 kind=([A-Z_]+)/)?.[1] || 'UNKNOWN';
    const number = calls.length + 1;
    calls.push({ number, stage, names, resultCount: results.length, at: new Date().toISOString() });
    let message = { role: 'assistant', content: stage === 'REVIEW' ? JSON.stringify({ approved: true, issues: [], summary: 'Original fixed sample review' }) : 'Original sample goal and completion agreement retained.' };
    if (stage === 'SUBAGENT') {
      assert.ok(!names.some(name => name.startsWith('mcp_') || ['delegate_agent', 'wait_agent', 'adopt_agent_changes', 'send_team_message', 'list_team_agents'].includes(name)));
      assert.ok(!names.includes('run_command'));
      for (const result of results) assert.equal(JSON.parse(result.content).error, undefined, result.content);
      const childTool = (name, args) => {
        assert.ok(names.includes(name), `${stage} did not receive ${name}`);
        return { role: 'assistant', content: null, tool_calls: [{ id: `candidate-child-tool-${number}`, type: 'function', function: { name, arguments: JSON.stringify(args) } }] };
      };
      if (results.length === 0) message = childTool('read_file', { path: 'src/source.txt' });
      else if (results.length === 1 && prompt.includes('TRIAL_DELEGATE_RESEARCH')) message = childTool('search_files', { query: 'base' });
      else if (results.length === 1 && prompt.includes('TRIAL_DELEGATE_WRITE')) {
        const read = JSON.parse(results[0].content); assert.match(read.readVersion, /^file-read-/);
        message = childTool('write_file', { path: 'src/source.txt', content: 'delegated trial output\n', expectedVersion: read.readVersion });
      } else message = { role: 'assistant', content: 'Subagent retained bounded evidence in its isolated workspace.' };
    }
    if (stage === 'AGENT_DEFINITION_TRIAL') {
      assert.match(prompt, /Candidate original instructions/); assert.match(prompt, /Original sample goal/);
      const delegatedTrial = prompt.includes('仅允许单层受控委派');
      assert.ok(!names.some(name => name.startsWith('mcp_')));
      if (delegatedTrial) {
        assert.ok(names.includes('delegate_agent') && names.includes('wait_agent'));
        if (prompt.includes('TRIAL_DELEGATE_WRITE')) assert.ok(names.includes('adopt_agent_changes'));
        else assert.ok(!names.includes('adopt_agent_changes'));
        assert.ok(!names.includes('send_team_message') && !names.includes('list_team_agents'));
      } else {
        assert.ok(!names.some(name => name.startsWith('mcp_') || ['delegate_agent', 'wait_agent', 'adopt_agent_changes', 'send_team_message', 'list_team_agents'].includes(name)));
      }
      if (!prompt.includes('TRIAL_VERIFY')) assert.ok(!names.includes('run_command'));
      for (const result of results) {
        const receipt = JSON.parse(result.content);
        if (prompt.includes('TRIAL_VERIFY_UNAPPROVED') && receipt.error !== undefined) {
          unapprovedCommandRejections.push(receipt);
          continue;
        }
        assert.equal(receipt.error, undefined, result.content);
        if (prompt.includes('TRIAL_VERIFY_TRUNCATED') && Object.hasOwn(receipt, 'exitCode')) {
          assert.equal(receipt.status, 'SUCCEEDED');
          assert.equal(receipt.exitCode, 0);
          assert.equal(receipt.outputComplete, true);
          assert.equal(receipt.truncated, true);
          assert.equal(receipt.stdoutTruncated, true);
          assert.equal(receipt.stderrTruncated, false);
          assert.equal(receipt.modelOutputTruncated, true);
          assert.match(receipt.output, /^x{1,8000}$/);
          assert.equal(Object.hasOwn(receipt, 'stdout'), false);
        }
      }
      const tool = (name, args) => {
        assert.ok(names.includes(name), `${stage} did not receive ${name}`);
        return { role: 'assistant', content: null, tool_calls: [{ id: `candidate-tool-${number}`, type: 'function', function: { name, arguments: JSON.stringify(args) } }] };
      };
      if (delegatedTrial) {
        const writeDelegation = prompt.includes('TRIAL_DELEGATE_WRITE');
        const childResult = index => {
          const parsed = JSON.parse(results[index].content);
          return parsed.agent?.subtaskId || parsed.subtaskId;
        };
        if (writeDelegation) {
          if (results.length === 0) message = tool('read_file', { path: 'src/source.txt' });
          else if (results.length === 1) message = tool('delegate_agent', { definitionId: 'agent-developer', title: 'Trial write child', goal: 'TRIAL_DELEGATE_WRITE', scope: ['src/**'] });
          else if (results.length === 2) message = tool('wait_agent', { subtaskId: childResult(1) });
          else if (results.length === 3) message = tool('adopt_agent_changes', { subtaskId: childResult(1) });
          else message = { role: 'assistant', content: 'Parent confirmed the adopted child result and retained the original completion agreement.' };
        } else if (results.length === 0) {
          message = tool('delegate_agent', { definitionId: 'agent-research', title: 'Trial research child', goal: prompt.includes('TRIAL_DELEGATE_NOWAIT') ? 'TRIAL_DELEGATE_NOWAIT' : 'TRIAL_DELEGATE_RESEARCH', scope: ['src/**'] });
        } else if (results.length === 1 && !prompt.includes('TRIAL_DELEGATE_NOWAIT')) {
          message = tool('wait_agent', { subtaskId: childResult(0) });
        } else if (results.length === 2 && !prompt.includes('TRIAL_DELEGATE_NOWAIT')) {
          message = tool('read_file', { path: 'src/source.txt' });
        } else if (results.length === 3 && !prompt.includes('TRIAL_DELEGATE_NOWAIT')) {
          message = tool('search_files', { query: 'base' });
        } else if (results.length === 4 && !prompt.includes('TRIAL_DELEGATE_NOWAIT')) {
          message = { role: 'assistant', content: 'Parent inspected the original files and the completed direct child receipt.' };
        } else if (results.length === 1 && prompt.includes('TRIAL_DELEGATE_NOWAIT')) {
          message = tool('read_file', { path: 'src/source.txt' });
        } else if (results.length === 2 && prompt.includes('TRIAL_DELEGATE_NOWAIT')) {
          message = tool('search_files', { query: 'base' });
        } else {
          message = { role: 'assistant', content: 'Parent intentionally omitted wait_agent; child completion is retained only as evidence and delegate remains uncovered.' };
        }
      } else if (!prompt.includes('TRIAL_NO_TOOLS')) {
        if (results.length === 0) message = tool('read_file', { path: 'src/source.txt' });
        else if (results.length === 1 && prompt.includes('TRIAL_WRITE')) {
          const read = JSON.parse(results[0].content); assert.match(read.readVersion, /^file-read-/);
          message = tool('write_file', { path: 'src/source.txt', content: 'isolated trial output\n', expectedVersion: read.readVersion });
        } else if (results.length === 1 && prompt.includes('TRIAL_VERIFY') && !prompt.includes('TRIAL_VERIFY_UNAPPROVED')) {
          const read = JSON.parse(results[0].content); assert.match(read.readVersion, /^file-read-/);
          const path = prompt.includes('TRIAL_VERIFY_FAIL') ? 'fail-verify' : 'src/source.txt';
          const content = prompt.includes('TRIAL_VERIFY_TRUNCATED') ? 'TRUNCATED\n' : 'verify fixture\n';
          message = tool('write_file', { path, content, expectedVersion: path === 'fail-verify' ? 'ABSENT' : read.readVersion });
        } else if (results.length === 1 && prompt.includes('TRIAL_VERIFY_UNAPPROVED')) {
          message = tool('run_command', { command: 'node unapproved.mjs' });
        } else if (results.length === 2 && prompt.includes('TRIAL_VERIFY_UNAPPROVED')) {
          message = { role: 'assistant', content: 'The unapproved command was rejected; preserve the original candidate and report verification as uncovered.' };
        } else if (results.length === 2 && prompt.includes('TRIAL_VERIFY')) {
          message = tool('run_command', { command: 'node verify.mjs' });
        } else if (results.length === 1 && names.includes('search_files')) message = tool('search_files', { query: 'base' });
        else message = { role: 'assistant', content: 'Actual candidate trial evidence: inspected the fixed source and exercised the granted file tools.' };
      }
    }
    response.writeHead(200, { 'Content-Type': 'application/json', 'x-request-id': `candidate-provider-${number}` });
    response.end(JSON.stringify({ id: `candidate-response-${number}`, model: body.model, choices: [{ index: 0, message, finish_reason: message.tool_calls ? 'tool_calls' : 'stop' }], usage: { prompt_tokens: 12, completion_tokens: 6, total_tokens: 18 } }));
  } catch (error) {
    fixtureErrors.push({ name: error.name, message: error.message });
    response.writeHead(500, { 'Content-Type': 'application/json' }); response.end(JSON.stringify({ error: { message: error.message } }));
  }
});
await new Promise(done => model.listen(0, '127.0.0.1', done));
const modelUrl = `http://127.0.0.1:${model.address().port}/v1`;
const portProbe = createServer();
await new Promise(done => portProbe.listen(0, '127.0.0.1', done));
const port = portProbe.address().port;
await new Promise(done => portProbe.close(done));
const url = `http://127.0.0.1:${port}`;
let running;
async function request(path, body, authenticated = true) {
  const response = await fetch(url + '/api' + path, { method: body === undefined ? 'GET' : 'POST',
    headers: { 'Content-Type': 'application/json', ...(authenticated ? { Authorization: `Bearer ${token}` } : {}) },
    ...(body === undefined ? {} : { body: JSON.stringify(body) }), signal: AbortSignal.timeout(15000) });
  const raw = await response.text();
  let parsed; try { parsed = JSON.parse(raw); } catch { parsed = raw; }
  return { status: response.status, body: parsed, cacheControl: response.headers.get('cache-control') };
}
async function api(path, body, expected = 200) {
  const result = await request(path, body);
  assert.equal(result.status, expected, `${path}: ${JSON.stringify(result.body).slice(0, 1800)}`);
  return result.body;
}
async function start() {
  const child = spawn(join(javaHome(root), 'bin', process.platform === 'win32' ? 'java.exe' : 'java'), ['-Dfile.encoding=UTF-8',
    '-Djdk.virtualThreadScheduler.parallelism=2', '-Djdk.virtualThreadScheduler.maxPoolSize=2',
    `-Djdk.net.unixdomain.tmpdir=${relative(root, directory)}`, '-jar', jar,
    '--spring.config.location=classpath:/application.properties', `--server.port=${port}`, `--workbench.data-dir=${directory}`], {
    cwd: root, env: retrievalChildEnvironment(process.env, directory, port, token, gitIsolation),
    windowsHide: true, stdio: ['ignore', 'pipe', 'pipe'] });
  const log = join(directory, `core-${lifecycles.length}.log`); writeFileSync(log, '', { flag: 'wx' });
  for (const stream of [child.stdout, child.stderr]) stream.on('data', bytes => appendFileSync(log, bytes));
  const lifecycle = { pid: child.pid, startedAt: new Date().toISOString(), log, forced: false };
  child.once('exit', (code, signal) => { lifecycle.exit = { code, signal }; });
  child.once('close', (code, signal) => { lifecycle.close = { code, signal }; });
  child.once('error', error => { lifecycle.error = error.message; });
  lifecycles.push(lifecycle); running = { child, lifecycle };
  for (let attempt = 0; attempt < 180; attempt++) {
    if (lifecycle.close || lifecycle.error) throw new Error('Core did not start');
    try { const health = await request('/health'); if (health.status === 200) { assert.equal(health.body.version, version); return; } } catch { }
    await pause(200);
  }
  throw new Error('Core startup deadline reached');
}
async function stop() {
  if (!running) return;
  const { child, lifecycle } = running;
  if (!lifecycle.close) {
    await request('/shutdown', {}).catch(() => {});
    for (let attempt = 0; attempt < 250 && !lifecycle.close; attempt++) await pause(100);
    if (!lifecycle.close) {
      lifecycle.forced = true; child.kill();
      for (let attempt = 0; attempt < 50 && !lifecycle.close; attempt++) await pause(100);
    }
    if (!lifecycle.close) { lifecycle.stopUnconfirmed = true; child.stdout.destroy(); child.stderr.destroy(); child.unref(); }
  }
  running = undefined;
}
async function check(name, callback) {
  const started = Date.now();
  try { const result = await callback(); checks.push({ name, passed: true, durationMs: Date.now() - started }); return result; }
  catch (failure) { checks.push({ name, passed: false, durationMs: Date.now() - started, message: failure.message }); throw failure; }
}
async function waitTask(taskId) {
  for (let attempt = 0; attempt < 600; attempt++) {
    const task = await api(`/tasks/${taskId}`);
    if (task.taskExecution?.state === 'SUCCEEDED' && task.state === 'AWAITING_ACCEPTANCE') {
      const actions = await api(`/tasks/${taskId}/dispatch-actions?limit=1`);
      if (actions.actions[0]?.state === 'SETTLED') return task;
    }
    if (['FAILED', 'UNKNOWN', 'CANCELLED', 'WAITING_INPUT'].includes(task.state)) throw new Error(`Sample unexpectedly ended: ${JSON.stringify(task).slice(0, 4500)}`);
    await pause(200);
  }
  throw new Error('Sample settlement deadline reached');
}
async function waitTrial(trialId) {
  for (let attempt = 0; attempt < 600; attempt++) {
    const trial = await api(`/agent-definition-trials/${trialId}`);
    if (['FAILED', 'UNKNOWN', 'CANCELLED', 'BUDGET_EXHAUSTED'].includes(trial.state)) throw new Error(`Trial unexpectedly ended: ${JSON.stringify(trial).slice(0, 6500)}`);
    if (trial.state === 'SUCCEEDED') {
      const actions = await api(`/tasks/${trial.taskId}/dispatch-actions?limit=1`);
      if (actions.actions[0]?.state === 'SETTLED') return api(`/agent-definition-trials/${trialId}`);
    }
    await pause(200);
  }
  throw new Error('Trial settlement deadline reached');
}
const definitionId = 'candidate-http-' + randomUUID();
const markdown = '---\nschemaVersion: 1\nname: "HTTP 职责 😀"\nrole: researcher\ncapabilities: [read, search]\nscope: ["src/**"]\nmaxCalls: 4\nenabled: true\n---\n\nCandidate original instructions and completion agreement.\n';
let project, route, sample, candidate, firstTrial, firstReceipt, firstPublication, latestDefinition, error, completed = false;
const trialFacts = [], delegatedPublications = [];
const selection = value => ({ candidateId: value.id, permissions: value.definition.capabilities.filter(cap => ['read', 'search', 'write', 'verify', 'delegate'].includes(cap)), scope: value.definition.scope,
  maxCalls: Math.min(value.definition.maxCalls, value.definition.capabilities.includes('delegate') ? 5 : 4),
  ...(value.protocolVersion === 4 ? { mcpActionKeys: [] } : {}) });
const publication = (value, trial) => ({ requestId: randomUUID(), trialId: trial.id, expectedCandidateDigest: value.digest, expectedBaseVersion: value.expectedBaseVersion, expectedSourceDigest: trial.sourceDigest });
async function runTrial(value, task = sample) {
  const selected = selection(value), preview = await api(`/tasks/${task.id}/agent-definition-trials/preview`, selected);
  const body = { ...selected, requestId: randomUUID(), expectedPreviewDigest: preview.previewDigest, confirmed: true };
  const queued = await api(`/tasks/${task.id}/agent-definition-trials`, body);
  const original = await api(`/tasks/${task.id}/agent-definition-trials`, body); assert.equal(original.id, queued.id);
  const found = await api(`/tasks/${task.id}/agent-definition-trials?requestId=${body.requestId}`); assert.equal(found.trials.length, 1); assert.equal(found.trials[0].id, queued.id);
  const trial = await waitTrial(queued.id); trialFacts.push({ candidate: value, preview, start: body, trial }); return trial;
}
try {
  await start();
  const initialState = await api('/state');
  await check('candidate trial publication and history routes require local bearer', async () => {
    for (const [path, body] of [['/agent-definition-candidates', undefined], ['/agent-definition-candidates', {}], ['/agent-definition-candidates/missing', undefined],
      ['/agent-definition-candidates/missing/samples', undefined], ['/agent-definition-candidates/missing/trials', undefined], ['/agent-definition-candidates/missing/publish', {}],
      ['/tasks/missing/agent-definition-trials/preview', {}], ['/tasks/missing/agent-definition-trials', {}], ['/tasks/missing/agent-definition-trials', undefined],
      ['/agent-definition-trials/missing', undefined], ['/agent-definition-trials/missing/cancel', {}], ['/agent-definitions/agent-research/versions', undefined],
      ['/agent-definitions/agent-research/markdown', undefined], ['/agent-definitions/markdown/preview', { markdown }]]) assert.equal((await request(path, body, false)).status, 401);
  });
  await check('Markdown preview is read only and rejects malformed YAML and host data', async () => {
    const preview = await api('/agent-definitions/markdown/preview', { markdown, id: definitionId }); assert.equal(preview.parsed.id, definitionId); assert.equal(preview.existing, null);
    for (const invalid of [markdown.replace('maxCalls: 4', 'maxCalls: !!int nope'), markdown.replace('role: researcher', 'role: researcher\nrouteId: foreign'), markdown + 'sk-1234567890abcdefghijklmnop']) await api('/agent-definitions/markdown/preview', { markdown: invalid }, 400);
    assert.deepEqual((await api('/state')).agentDefinitions, initialState.agentDefinitions); assert.equal(calls.length, 0);
  });
  await check('all old direct publication entry points require candidate trial', async () => {
    await api('/agent-definitions/markdown/import', { markdown, id: definitionId }, 409);
    await api(`/agent-definitions/agent-research/rollback`, { expectedVersion: 1, version: 1 }, 409);
    await api('/agent-definitions', { id: definitionId, name: 'Direct publication', role: 'researcher', instructions: 'Do not bypass trial', capabilities: ['read'], scope: ['src/**'], maxCalls: 4 }, 409);
    assert.deepEqual((await api('/state')).agentDefinitions, initialState.agentDefinitions);
  });
  await check('create a real fixed API sample without running before approval', async () => {
    project = await api('/projects', { name: 'Candidate HTTP sample', path: source });
    route = await api('/routes', { name: 'Candidate deterministic local protocol', engine: 'API', provider: 'LOCAL_TEST_ONLY', model: 'candidate-fixture', baseUrl: modelUrl, enabled: true });
    sample = await api('/tasks', { projectId: project.id, routeId: route.id, title: 'Candidate fixed sample', goal: 'Original sample goal: inspect the unchanged source and retain the completion agreement.', mode: 'LEAD',
      contract: { scope: ['src/**'], commands: ['node verify.mjs'], acceptance: ['Preserve the original sample evidence and source.'] }, budget: { maxCalls: 64, reserveCalls: 6 },
      locks: { engine: 'API', model: 'candidate-fixture', routeId: route.id } });
    assert.equal(sample.state, 'DRAFT'); assert.equal(calls.length, 0);
  });
  const createBody = { requestId: randomUUID(), definitionId, expectedBaseVersion: 0, source: 'EDIT', definition: { name: 'HTTP 职责 😀', role: 'researcher', instructions: 'Candidate original instructions and completion agreement.', capabilities: ['read', 'search'], scope: ['src/**'], maxCalls: 4, projectId: project.id, routeId: route.id, enabled: true } };
  await check('immutable candidate is recoverable by the same request ID and does not create a live version', async () => {
    candidate = await api('/agent-definition-candidates', createBody); assert.equal(candidate.id, createBody.requestId);
    assert.deepEqual(await api('/agent-definition-candidates', createBody), candidate);
    assert.deepEqual(await api(`/agent-definition-candidates/${candidate.id}`), candidate);
    await api('/agent-definition-candidates', { ...createBody, definition: { ...createBody.definition, name: 'changed same request' } }, 409);
    assert.ok(!(await api('/state')).agentDefinitions.some(value => value.id === definitionId));
  });
  await check('DRAFT sample cannot authorize a trial or appear in ready samples', async () => {
    assert.deepEqual((await api(`/agent-definition-candidates/${candidate.id}/samples`)).tasks, []);
    await api(`/tasks/${sample.id}/agent-definition-trials/preview`, selection(candidate), 409); assert.equal(calls.length, 0);
  });
  await check('approve and settle the real sample with verification and review', async () => {
    await api(`/tasks/${sample.id}/approve`, {}); sample = await waitTask(sample.id);
    assert.equal(sample.contract.confirmed, true); assert.ok(sample.workspace); assert.ok(calls.some(call => call.stage === 'REVIEW'));
    assert.ok(sample.evidence.some(value => value.kind === 'VERIFICATION' && value.status === 'PASSED'));
    assert.equal(readFileSync(join(sample.workspace, 'src/source.txt'), 'utf8'), 'base\n');
    assert.ok((await api(`/agent-definition-candidates/${candidate.id}/samples`)).tasks.some(value => value.id === sample.id));
  });
  await check('trial preview binds input route permission scope and budget without model calls', async () => {
    const before = calls.length, preview = await api(`/tasks/${sample.id}/agent-definition-trials/preview`, selection(candidate));
    assert.equal(preview.candidateDigest, candidate.digest); assert.equal(preview.inputVersion, sample.version); assert.equal(preview.route.id, route.id);
    assert.equal(preview.route.version, route.version); assert.equal(preview.maxCalls, 4); assert.deepEqual(preview.unsupportedCapabilities, []);
    for (const key of ['goal', 'contract', 'context', 'version', 'workspace']) assert.deepEqual(preview.inputs[key], sample[key], key);
    assert.ok(preview.previewDigest && preview.authorizationDigest && preview.inputDigest); assert.equal(calls.length, before);
    await api(`/tasks/${sample.id}/agent-definition-trials`, { ...selection(candidate), requestId: randomUUID(), expectedPreviewDigest: preview.previewDigest, confirmed: false }, 400);
    await api(`/tasks/${sample.id}/agent-definition-trials`, { ...selection(candidate), requestId: randomUUID(), expectedPreviewDigest: 'changed', confirmed: true }, 409);
    assert.equal(calls.length, before);
  });
  await check('real read search trial has one stable execution and confirmed Worker evidence', async () => {
    firstTrial = await runTrial(candidate); assert.equal(firstTrial.state, 'SUCCEEDED'); assert.equal(firstTrial.publishable, true, firstTrial.publishBlockedReason);
    assert.deepEqual(firstTrial.coveredCapabilities, ['read', 'search']); assert.equal(firstTrial.requests.length, 3);
    assert.ok(firstTrial.requests.every(value => value.state === 'SUCCEEDED' && value.httpStatus === 200 && value.agentDefinitionTrialId === firstTrial.id));
    const runs = (await api(`/tasks/${sample.id}/agent-runs?limit=100`)).runs, agent = runs.find(value => value.id === firstTrial.agentRunId); assert.ok(agent);
    assert.equal(agent.kind, 'AGENT_DEFINITION_TRIAL'); assert.notEqual(agent.workspace, sample.workspace); assert.ok(!Object.hasOwn(agent, 'definitionId'));
    const leases = (await api(`/tasks/${sample.id}/worker-leases?limit=100`)).leases.filter(value => value.agentDefinitionTrialId === firstTrial.id);
    assert.ok(leases.length >= 2); assert.ok(leases.every(value => value.state === 'RELEASED' && value.stopState === 'CONFIRMED' && value.candidateDigest === candidate.digest));
  });
  await check('trial preserves original plan agreement outcome snapshots and verification reserve', async () => {
    const after = await api(`/tasks/${sample.id}`);
    for (const key of ['plan', 'contract', 'collaboration', 'profileSnapshot', 'review', 'verification', 'state', 'outcome']) assert.deepEqual(after[key], sample[key], key);
    assert.equal(after.budget.usedDevelopmentCalls, sample.budget.usedDevelopmentCalls + firstTrial.requests.length);
    assert.equal(after.budget.usedReservedCalls, sample.budget.usedReservedCalls); assert.equal(readFileSync(join(sample.workspace, 'src/source.txt'), 'utf8'), 'base\n');
  });
  await check('same publication request commits exactly once and changed retry conflicts', async () => {
    firstPublication = publication(candidate, firstTrial);
    const replies = await Promise.all([api(`/agent-definition-candidates/${candidate.id}/publish`, firstPublication), api(`/agent-definition-candidates/${candidate.id}/publish`, firstPublication)]);
    assert.deepEqual(replies[0], replies[1]); firstReceipt = replies[0]; latestDefinition = firstReceipt.definition;
    assert.equal(latestDefinition.version, 1); assert.equal(latestDefinition.candidateId, candidate.id); assert.equal(latestDefinition.trialId, firstTrial.id);
    await api(`/agent-definition-candidates/${candidate.id}/publish`, { ...firstPublication, requestId: randomUUID() }, 409);
    assert.deepEqual((await api(`/agent-definitions/${definitionId}/versions?limit=15`)).versions.map(value => value.version), [1]);
  });
  const exported = await check('portable Unicode Markdown export omits host route project and credentials', async () => {
    const result = await request(`/agent-definitions/${definitionId}/markdown`); assert.equal(result.status, 200); assert.equal(result.cacheControl, 'no-store');
    assert.deepEqual(result.body.omittedHostBindings, ['projectId', 'routeId', 'credentials']);
    const preview = await api('/agent-definitions/markdown/preview', { markdown: result.body.markdown }); assert.equal(preview.parsed.name, 'HTTP 职责 😀'); assert.equal(preview.existing.version, 1);
    return result.body;
  });
  await check('pure disable revokes immediately but cannot reenable or carry content edits', async () => {
    const disabled = await api('/agent-definitions', { ...latestDefinition, enabled: false, expectedVersion: 1 }); assert.equal(disabled.version, 2); assert.equal(disabled.enabled, false);
    await api('/agent-definitions', { ...disabled, enabled: true, expectedVersion: 2 }, 409);
    await api('/agent-definitions', { ...disabled, instructions: 'content change on disabled definition', expectedVersion: 2 }, 409); latestDefinition = disabled;
    assert.deepEqual(await api(`/agent-definition-candidates/${candidate.id}/publish`, firstPublication), firstReceipt);
  });
  await check('Markdown creates a candidate and reenable publishes only after a fresh trial', async () => {
    const imported = await api('/agent-definition-candidates', { requestId: randomUUID(), definitionId, expectedBaseVersion: 2, source: 'MARKDOWN', markdown: exported.markdown.replace('Candidate original instructions', 'Candidate original instructions updated via Markdown'), projectId: project.id, routeId: route.id });
    assert.equal((await api('/state')).agentDefinitions.find(value => value.id === definitionId).version, 2);
    const trial = await runTrial(imported); assert.equal(trial.publishable, true, trial.publishBlockedReason);
    latestDefinition = (await api(`/agent-definition-candidates/${imported.id}/publish`, publication(imported, trial))).definition;
    assert.equal(latestDefinition.version, 3); assert.equal(latestDefinition.enabled, true); assert.match(latestDefinition.instructions, /updated via Markdown/);
  });
  await check('historical rollback also requires its own candidate trial and preserves current bindings', async () => {
    await api(`/agent-definitions/${definitionId}/rollback`, { expectedVersion: 3, version: 1 }, 409);
    const rollback = await api('/agent-definition-candidates', { requestId: randomUUID(), definitionId, expectedBaseVersion: 3, source: 'ROLLBACK', sourceVersion: 1 });
    const trial = await runTrial(rollback); assert.equal(trial.publishable, true, trial.publishBlockedReason);
    latestDefinition = (await api(`/agent-definition-candidates/${rollback.id}/publish`, publication(rollback, trial))).definition;
    assert.equal(latestDefinition.version, 4); assert.equal(latestDefinition.source, 'ROLLBACK'); assert.equal(latestDefinition.sourceVersion, 1);
    assert.equal(latestDefinition.routeId, route.id); assert.equal(latestDefinition.projectId, project.id); assert.equal(latestDefinition.enabled, true);
    assert.equal(latestDefinition.instructions, firstReceipt.definition.instructions);
  });
  await check('bounded history preserves every real version and rollback provenance', async () => {
    const first = await api(`/agent-definitions/${definitionId}/versions?limit=2`); assert.deepEqual(first.versions.map(value => value.version), [4, 3]); assert.equal(first.next, 3);
    const last = await api(`/agent-definitions/${definitionId}/versions?before=3&limit=2`); assert.deepEqual(last.versions.map(value => value.version), [2, 1]); assert.equal(last.next, 0); assert.equal(last.hasMore, false);
    assert.equal((await api(`/agent-definitions/${definitionId}/versions/2`)).enabled, false); assert.equal((await api(`/agent-definitions/${definitionId}/versions/1`)).trialId, firstTrial.id);
    await api(`/agent-definitions/${definitionId}/versions/999`, undefined, 404); await api(`/agent-definitions/${definitionId}/versions?limit=0`, undefined, 400);
  });
  await check('unselected and unexercised capabilities cannot publish after a successful model result', async () => {
    for (const [suffix, capabilities, marker] of [['unselected', ['read', 'search', 'mcp'], ''], ['unexercised', ['read', 'search'], ' TRIAL_NO_TOOLS']]) {
      const value = await api('/agent-definition-candidates', { ...createBody, requestId: randomUUID(), definitionId: `${definitionId}-${suffix}`, definition: { ...createBody.definition, capabilities, instructions: createBody.definition.instructions + marker } });
      const trial = await runTrial(value); assert.equal(trial.state, 'SUCCEEDED'); assert.equal(trial.publishable, false);
      if (suffix === 'unselected') { assert.deepEqual(trial.unsupportedCapabilities, []); assert.ok(!trial.coveredCapabilities.includes('mcp')); }
      else assert.deepEqual(trial.coveredCapabilities, []);
      await api(`/agent-definition-candidates/${value.id}/publish`, publication(value, trial), 409);
    }
  });
  await check('real write trial changes its independent copy and keeps root and original source unchanged', async () => {
    const writer = await api('/agent-definition-candidates', { ...createBody, requestId: randomUUID(), definitionId: `${definitionId}-writer`, definition: { ...createBody.definition, capabilities: ['read', 'write'], instructions: createBody.definition.instructions + ' TRIAL_WRITE' } });
    const trial = await runTrial(writer); assert.equal(trial.publishable, true, trial.publishBlockedReason); assert.deepEqual(trial.coveredCapabilities, ['read', 'write']);
    assert.deepEqual(trial.evidence.changedPaths, ['src/source.txt']);
    const agent = (await api(`/tasks/${sample.id}/agent-runs?limit=100`)).runs.find(value => value.id === trial.agentRunId);
    assert.equal(readFileSync(join(agent.workspace, 'src/source.txt'), 'utf8'), 'isolated trial output\n');
    assert.equal(readFileSync(join(sample.workspace, 'src/source.txt'), 'utf8'), 'base\n'); assert.equal(readFileSync(join(source, 'src/source.txt'), 'utf8'), 'base\n');
    assert.equal((await api(`/agent-definition-candidates/${writer.id}/publish`, publication(writer, trial))).definition.version, 1);
  });
  await check('candidate pagination is bounded and sample cumulative budget matches all actual requests', async () => {
    const page = await api('/agent-definition-candidates?limit=2'); assert.equal(page.candidates.length, 2); assert.equal(page.hasMore, true); assert.ok(page.next > 0);
    const next = await api(`/agent-definition-candidates?limit=2&before=${page.next}`); assert.ok(next.candidates.every(value => !page.candidates.some(previous => previous.id === value.id)));
    await api('/agent-definition-candidates?limit=31', undefined, 400);
    const after = await api(`/tasks/${sample.id}`), requests = (await api(`/tasks/${sample.id}/model-requests?limit=100`)).requests;
    assert.equal(after.budget.usedCalls, calls.length); assert.equal(requests.length, calls.length); assert.equal(after.budget.usedReservedCalls, sample.budget.usedReservedCalls);
    assert.deepEqual(after.plan, sample.plan); assert.deepEqual(after.contract, sample.contract); assert.equal(git('status', '--porcelain'), '');
  });
  await check('v4 verify trial enforces the original command allowlist and complete file scopes', async () => {
    const verifyTask = await api('/tasks', { projectId: project.id, routeId: route.id, title: 'Candidate verify sample', goal: 'Original sample goal: run the explicitly approved verification command in an isolated candidate copy.', mode: 'LEAD',
      contract: { scope: ['**'], commands: ['node verify.mjs'], permissions: ['read', 'write', 'verify'], acceptance: ['Preserve the original sample evidence and source.'] }, budget: { maxCalls: 80, reserveCalls: 8 },
      locks: { engine: 'API', model: 'candidate-fixture', routeId: route.id } });
    await api(`/tasks/${verifyTask.id}/approve`, {});
    const readyVerifyTask = await waitTask(verifyTask.id);
    const verifyId = `${definitionId}-verify`;
    const verified = await api('/agent-definition-candidates', { ...createBody, requestId: randomUUID(), definitionId: verifyId,
      definition: { ...createBody.definition, capabilities: ['read', 'write', 'verify'], scope: ['**'], instructions: createBody.definition.instructions + ' TRIAL_VERIFY' } });
    assert.equal(verified.protocolVersion, 4);
    const selected = selection(verified);
    await api(`/tasks/${readyVerifyTask.id}/agent-definition-trials/preview`, { ...selected, permissions: ['read', 'verify'], scope: ['**'] }, 403);
    await api(`/tasks/${readyVerifyTask.id}/agent-definition-trials/preview`, { ...selected, scope: ['src/**'] }, 403);
    const trial = await runTrial(verified, readyVerifyTask);
    assert.equal(trial.state, 'SUCCEEDED'); assert.equal(trial.publishable, true, trial.publishBlockedReason);
    assert.deepEqual(trial.coveredCapabilities, ['read', 'verify', 'write']);
    assert.equal(trial.protocolVersion, 4);
    assert.equal(readFileSync(join(readyVerifyTask.workspace, 'src/source.txt'), 'utf8'), 'base\n');
    assert.equal(readFileSync(join(source, 'src/source.txt'), 'utf8'), 'base\n');
    const receipt = await api(`/agent-definition-candidates/${verified.id}/publish`, publication(verified, trial));
    assert.equal(receipt.definition.version, 1); assert.equal(receipt.definition.trialId, trial.id);

    const unapproved = await api('/agent-definition-candidates', { ...createBody, requestId: randomUUID(), definitionId: `${verifyId}-unapproved`,
      definition: { ...createBody.definition, capabilities: ['read', 'write', 'verify'], scope: ['**'], instructions: createBody.definition.instructions + ' TRIAL_VERIFY_UNAPPROVED' } });
    const rejectionCountBefore = unapprovedCommandRejections.length;
    const rejected = await runTrial(unapproved, readyVerifyTask);
    assert.equal(unapprovedCommandRejections.length, rejectionCountBefore + 1, 'the unapproved command must be rejected exactly once');
    assert.ok(unapprovedCommandRejections.at(-1).error);
    assert.equal(rejected.state, 'SUCCEEDED'); assert.equal(rejected.publishable, false); assert.ok(!rejected.coveredCapabilities.includes('verify'));
    await api(`/agent-definition-candidates/${unapproved.id}/publish`, publication(unapproved, rejected), 409);

    const failedCandidate = await api('/agent-definition-candidates', { ...createBody, requestId: randomUUID(), definitionId: `${verifyId}-failed`,
      definition: { ...createBody.definition, capabilities: ['read', 'write', 'verify'], scope: ['**'], instructions: createBody.definition.instructions + ' TRIAL_VERIFY_FAIL' } });
    const failed = await runTrial(failedCandidate, readyVerifyTask);
    assert.equal(failed.state, 'SUCCEEDED'); assert.equal(failed.publishable, false); assert.ok(!failed.coveredCapabilities.includes('verify'));
    await api(`/agent-definition-candidates/${failedCandidate.id}/publish`, publication(failedCandidate, failed), 409);

    const truncatedCandidate = await api('/agent-definition-candidates', { ...createBody, requestId: randomUUID(), definitionId: `${verifyId}-truncated`,
      definition: { ...createBody.definition, capabilities: ['read', 'write', 'verify'], scope: ['**'], instructions: createBody.definition.instructions + ' TRIAL_VERIFY_TRUNCATED' } });
    const truncated = await runTrial(truncatedCandidate, readyVerifyTask);
    assert.equal(truncated.state, 'SUCCEEDED'); assert.equal(truncated.publishable, false); assert.ok(!truncated.coveredCapabilities.includes('verify'));
    await api(`/agent-definition-candidates/${truncatedCandidate.id}/publish`, publication(truncatedCandidate, truncated), 409);
  });
  await check('v4 read delegation proves a single direct child, wait receipt and parent read/search coverage', async () => {
    const definitions = (await api('/state')).agentDefinitions;
    const versions = Object.fromEntries(['agent-research', 'agent-developer'].map(id => [id, definitions.find(value => value.id === id)?.version]));
    assert.equal(versions['agent-research'], 1); assert.equal(versions['agent-developer'], 1);
    const delegatedTask = await api('/tasks', { projectId: project.id, routeId: route.id, title: 'Candidate delegation read sample', goal: 'Original sample goal TRIAL_DELEGATE_SAMPLE_READ: inspect the unchanged source with a bounded direct child.', mode: 'LEAD',
      contract: { scope: ['src/**'], commands: ['node verify.mjs'], acceptance: ['Preserve the original sample evidence and source.'] }, budget: { maxCalls: 120, reserveCalls: 10 },
      locks: { engine: 'API', model: 'candidate-fixture', routeId: route.id }, collaboration: { enabled: true, definitionIds: ['agent-research', 'agent-developer'], definitionVersions: versions, maxActive: 3, maxDepth: 1, maxTotal: 3 } });
    await api(`/tasks/${delegatedTask.id}/approve`, {}); const settled = await waitTask(delegatedTask.id);
    assert.equal(settled.contract.confirmed, true); assert.ok(settled.workspace); assert.equal(readFileSync(join(settled.workspace, 'src/source.txt'), 'utf8'), 'base\n');
    const value = await api('/agent-definition-candidates', { requestId: randomUUID(), definitionId: 'agent-research', expectedBaseVersion: versions['agent-research'], source: 'EDIT', definition: { ...createBody.definition,
      name: 'Delegated research revision', maxCalls: 5, capabilities: ['read', 'search', 'delegate'], instructions: `${createBody.definition.instructions} TRIAL_DELEGATE_RESEARCH` } });
    assert.equal(value.protocolVersion, 4); const trial = await runTrial(value, settled);
    assert.equal(trial.state, 'SUCCEEDED'); assert.equal(trial.publishable, true, trial.publishBlockedReason);
    assert.deepEqual(trial.coveredCapabilities, ['delegate', 'read', 'search']); assert.equal(trial.protocolVersion, 4);
    assert.ok(trial.rootAuthorizedCapabilities.includes('delegate')); assert.ok(!settled.contract.permissions.includes('delegate'));
    assert.equal(trial.subtasks.length, 1); const child = trial.subtasks[0];
    assert.equal(child.definitionId, 'agent-research'); assert.equal(child.depth, 1); assert.equal(child.state, 'SUCCEEDED'); assert.equal(child.integrationState, 'NOT_ADOPTED');
    assert.equal(child.waitReceipts.length, 1); assert.equal(child.waitReceipts[0].agentState, 'SUCCEEDED'); assert.equal(child.requests.every(request => request.state === 'SUCCEEDED'), true);
    assert.ok(!child.permissions.capabilities.includes('delegate')); assert.ok(!child.permissions.capabilities.includes('mcp'));
    assert.equal(trial.collaborationSpawnedBefore, settled.collaboration.spawned); assert.equal(trial.collaborationSpawnedAfter, trial.collaborationSpawnedBefore + 1);
    const after = await api(`/tasks/${settled.id}`);
    for (const key of ['plan', 'contract', 'profileSnapshot', 'review', 'verification', 'state', 'outcome']) assert.deepEqual(after[key], settled[key], key);
    assert.equal(after.budget.usedDevelopmentCalls, settled.budget.usedDevelopmentCalls + trial.requests.length + child.requests.length);
    assert.equal(after.budget.usedReservedCalls, settled.budget.usedReservedCalls);
    assert.equal(readFileSync(join(settled.workspace, 'src/source.txt'), 'utf8'), 'base\n'); assert.equal(readFileSync(join(source, 'src/source.txt'), 'utf8'), 'base\n');
    const body = publication(value, trial), receipt = await api(`/agent-definition-candidates/${value.id}/publish`, body); assert.equal(receipt.definition.version, 2);
    delegatedPublications.push({ candidateId: value.id, body, receipt });
    assert.equal((await api(`/tasks/${settled.id}`)).collaboration.definitions.find(definition => definition.id === 'agent-research').version, 1);
  });
  await check('v4 write delegation adopts an isolated child result and publishes only after parent acknowledgement', async () => {
    const definitions = (await api('/state')).agentDefinitions;
    const versions = Object.fromEntries(['agent-research', 'agent-developer'].map(id => [id, definitions.find(value => value.id === id)?.version]));
    const delegatedTask = await api('/tasks', { projectId: project.id, routeId: route.id, title: 'Candidate delegation write sample', goal: 'Original sample goal TRIAL_DELEGATE_SAMPLE_WRITE: inspect and adopt a bounded child change.', mode: 'LEAD',
      contract: { scope: ['src/**'], commands: ['node verify.mjs'], acceptance: ['Preserve the original sample evidence and source.'] }, budget: { maxCalls: 120, reserveCalls: 10 },
      locks: { engine: 'API', model: 'candidate-fixture', routeId: route.id }, collaboration: { enabled: true, definitionIds: ['agent-research', 'agent-developer'], definitionVersions: versions, maxActive: 3, maxDepth: 1, maxTotal: 2 } });
    await api(`/tasks/${delegatedTask.id}/approve`, {}); const settled = await waitTask(delegatedTask.id);
    const value = await api('/agent-definition-candidates', { requestId: randomUUID(), definitionId: `${definitionId}-delegate-write`, expectedBaseVersion: 0, source: 'EDIT', definition: { ...createBody.definition,
      name: 'Delegated write candidate', maxCalls: 5, capabilities: ['read', 'write', 'delegate'], instructions: `${createBody.definition.instructions} TRIAL_DELEGATE_WRITE` } });
    const trial = await runTrial(value, settled); assert.equal(trial.state, 'SUCCEEDED'); assert.equal(trial.publishable, true, trial.publishBlockedReason);
    assert.deepEqual(trial.coveredCapabilities, ['delegate', 'read', 'write']); assert.equal(trial.evidence.changedPaths.includes('src/source.txt'), true);
    assert.equal(trial.subtasks.length, 1); const child = trial.subtasks[0]; assert.equal(child.definitionId, 'agent-developer'); assert.equal(child.state, 'SUCCEEDED');
    assert.equal(child.integrationState, 'ADOPTED'); assert.equal(child.waitReceipts.length, 1); assert.equal(child.integrations.length, 1);
    const leases = (await api(`/tasks/${settled.id}/worker-leases?limit=100`)).leases.filter(lease => lease.agentDefinitionTrialId === trial.id);
    const integrationLease = leases.find(lease => lease.operationKind === 'teamOperation' && lease.operationId === child.integrations[0].operationId);
    assert.ok(integrationLease); assert.equal(integrationLease.state, 'RELEASED'); assert.equal(integrationLease.stopState, 'CONFIRMED');
    assert.deepEqual(trial.evidence.changedPaths, ['src/source.txt']);
    const parent = (await api(`/tasks/${settled.id}/agent-runs?limit=100`)).runs.find(run => run.id === trial.agentRunId); assert.ok(parent);
    assert.equal(readFileSync(join(parent.workspace, 'src/source.txt'), 'utf8'), 'delegated trial output\n');
    assert.equal((await api(`/tasks/${settled.id}/model-requests?limit=100`)).requests.filter(request => request.agentDefinitionTrialId === trial.id && request.agentRunId === trial.agentRunId)
      .flatMap(request => request.toolCallSources || []).some(tool => tool.toolName === 'write_file'), false);
    assert.equal(readFileSync(join(settled.workspace, 'src/source.txt'), 'utf8'), 'base\n'); assert.equal(readFileSync(join(source, 'src/source.txt'), 'utf8'), 'base\n');
    const body = publication(value, trial), receipt = await api(`/agent-definition-candidates/${value.id}/publish`, body); assert.equal(receipt.definition.version, 1);
    delegatedPublications.push({ candidateId: value.id, body, receipt });
  });
  await check('v4 delegation rejects disabled collaboration and exhausted quota, and missing wait leaves delegate uncovered', async () => {
    const disabled = await api('/agent-definition-candidates', { requestId: randomUUID(), definitionId: `${definitionId}-delegate-disabled`, expectedBaseVersion: 0, source: 'EDIT', definition: { ...createBody.definition,
      name: 'Disabled delegation candidate', capabilities: ['read', 'delegate'], instructions: `${createBody.definition.instructions} TRIAL_DELEGATE_RESEARCH` } });
    await api(`/tasks/${sample.id}/agent-definition-trials/preview`, selection(disabled), 403);
    const definitions = (await api('/state')).agentDefinitions;
    const versions = Object.fromEntries(['agent-research', 'agent-developer'].map(id => [id, definitions.find(value => value.id === id)?.version]));
    const delegatedTask = await api('/tasks', { projectId: project.id, routeId: route.id, title: 'Candidate delegation quota sample', goal: 'Original sample goal TRIAL_DELEGATE_SAMPLE_QUOTA: preserve a bounded child run.', mode: 'LEAD',
      contract: { scope: ['src/**'], commands: ['node verify.mjs'], acceptance: ['Preserve the original sample evidence and source.'] }, budget: { maxCalls: 120, reserveCalls: 10 },
      locks: { engine: 'API', model: 'candidate-fixture', routeId: route.id }, collaboration: { enabled: true, definitionIds: ['agent-research', 'agent-developer'], definitionVersions: versions, maxActive: 3, maxDepth: 1, maxTotal: 1 } });
    await api(`/tasks/${delegatedTask.id}/approve`, {}); const settled = await waitTask(delegatedTask.id);
    const nowait = await api('/agent-definition-candidates', { requestId: randomUUID(), definitionId: `${definitionId}-delegate-nowait`, expectedBaseVersion: 0, source: 'EDIT', definition: { ...createBody.definition,
      name: 'No wait delegation candidate', maxCalls: 5, capabilities: ['read', 'search', 'delegate'], instructions: `${createBody.definition.instructions} TRIAL_DELEGATE_NOWAIT` } });
    const trial = await runTrial(nowait, settled); assert.equal(trial.state, 'SUCCEEDED'); assert.equal(trial.publishable, false); assert.ok(!trial.coveredCapabilities.includes('delegate'));
    assert.deepEqual(trial.coveredCapabilities, ['read', 'search']); assert.equal(trial.subtasks.length, 1); assert.equal(trial.subtasks[0].state, 'SUCCEEDED');
    assert.deepEqual(trial.subtasks[0].waitReceipts || [], []); assert.equal(trial.collaborationSpawnedAfter, 1);
    await api(`/agent-definition-candidates/${nowait.id}/publish`, publication(nowait, trial), 409);
    const exhausted = await api('/agent-definition-candidates', { requestId: randomUUID(), definitionId: `${definitionId}-delegate-exhausted`, expectedBaseVersion: 0, source: 'EDIT', definition: { ...createBody.definition,
      name: 'Exhausted delegation candidate', capabilities: ['read', 'delegate'], instructions: `${createBody.definition.instructions} TRIAL_DELEGATE_RESEARCH` } });
    await api(`/tasks/${settled.id}/agent-definition-trials/preview`, selection(exhausted), 409);
  });
  const requestsBeforeRestart = calls.length;
  await stop(); await start();
  await check('restart preserves original publication receipt historical versions and never replays trials', async () => {
    assert.deepEqual(await api(`/agent-definition-candidates/${candidate.id}/publish`, firstPublication), firstReceipt);
    const current = (await api('/state')).agentDefinitions.find(value => value.id === definitionId); assert.equal(current.version, 4); assert.equal(current.sourceVersion, 1);
    assert.deepEqual((await api(`/agent-definitions/${definitionId}/versions?limit=15`)).versions.map(value => value.version), [4, 3, 2, 1]);
    const recovered = await api(`/tasks/${sample.id}/agent-definition-trials?requestId=${trialFacts[0].start.requestId}`); assert.equal(recovered.trials.length, 1); assert.equal(recovered.trials[0].id, firstTrial.id);
    for (const published of delegatedPublications) {
      assert.deepEqual(await api(`/agent-definition-candidates/${published.candidateId}/publish`, published.body), published.receipt);
    }
    for (const fact of trialFacts.filter(value => value.trial.subtasks?.length)) {
      const restored = await api(`/agent-definition-trials/${fact.trial.id}`);
      assert.deepEqual(restored.subtasks, fact.trial.subtasks); assert.equal(restored.sourceDigest, fact.trial.sourceDigest);
    }
    assert.equal(calls.length, requestsBeforeRestart); assert.deepEqual(fixtureErrors, []);
  });
  completed = true;
} catch (failure) { error = { name: failure.name, message: failure.message, stack: failure.stack }; }
finally { await stop(); await new Promise(done => model.close(done)); }
const jarUnchanged = hash(readFileSync(jar)) === jarDigest;
const passed = completed && !error && jarUnchanged && fixtureErrors.length === 0 && lifecycles.length === 2
  && lifecycles.every(item => !item.forced && !item.stopUnconfirmed && item.exit?.code === 0 && item.close?.code === 0);
const receipt = { version, directory, recordedAt: new Date().toISOString(), status: passed ? 'passed' : 'failed', scope: 'LOCAL_DETERMINISTIC_HTTP_WITH_REAL_JAR_WORKERS_SQLITE_GIT; NOT_EXTERNAL_PROVIDER_OR_BUSINESS_QUALITY_ACCEPTANCE',
  driverSha256: hash(driverSource), jarSha256: jarDigest, jarUnchanged, checks, lifecycles, calls, trialFacts, fixtureErrors, error };
writeFileSync(join(directory, 'receipt.json'), JSON.stringify(receipt, null, 2) + '\n', { flag: 'wx' });
console.log(JSON.stringify({ version, directory, status: receipt.status, checks: checks.length, passed: checks.filter(value => value.passed).length, lifecycles, error }));
process.exitCode = passed ? 0 : 1;
