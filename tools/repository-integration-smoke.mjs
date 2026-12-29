import assert from 'node:assert/strict';
import { spawn, execFileSync } from 'node:child_process';
import { createHash, randomBytes, randomUUID } from 'node:crypto';
import { createServer } from 'node:http';
import { copyFileSync, cpSync, existsSync, mkdirSync, mkdtempSync, readFileSync, readdirSync, realpathSync, statSync, writeFileSync } from 'node:fs';
import { createRequire } from 'node:module';
import { tmpdir } from 'node:os';
import { dirname, extname, join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import { javaHome } from './java-runtime.mjs';
import { inspectModel, zipEntry } from './team-smoke-fixture.mjs';

const root = resolve(fileURLToPath(new URL('..', import.meta.url))), windows = process.platform === 'win32';
const modules = createRequire(join(root, 'web/package.json')), { chromium, expect: browserExpect } = modules('@playwright/test');
const expect = browserExpect.configure({ timeout: windows ? 125000 : 30000 });
const version = JSON.parse(readFileSync(join(root, 'package.json'), 'utf8')).version, javaRoot = javaHome(root);
const java = join(javaRoot, 'bin', windows ? 'java.exe' : 'java'), originalJar = join(root, `core/target/agent-workbench-core-${version}.jar`);
mkdirSync(join(root, '.runtime'), { recursive: true });
const directory = mkdtempSync(join(root, '.runtime/repository-integration-')), evidence = join(directory, 'reports'), data = join(directory, 'data');
const classes = join(directory, 'fixture-classes'), frozen = join(directory, 'frozen'), jar = join(frozen, 'core.jar'), webDist = join(frozen, 'web');
for (const folder of [evidence, classes, frozen]) mkdirSync(folder);
const source = join(directory, '中文 integration source'), nioDirectory = windows ? directory : mkdtempSync(join(realpathSync(tmpdir()), 'integration-nio-'));
const token = randomBytes(32).toString('hex'), credential = 'integration-local-protocol-key', proof = randomUUID();
const checks = [], calls = [], apiCalls = [], browserMutations = [], modelErrors = [], pageErrors = [], cores = [], sources = [], webFiles = [];
const tasks = new Map(), identities = new Map(), served = new Map(), latestFacts = new Map();
const exitedWithoutBirth = new Map();
const digest = bytes => createHash('sha256').update(bytes).digest('hex'), scriptSource = readFileSync(fileURLToPath(import.meta.url)), scriptSha256 = digest(scriptSource);
const jsonFile = value => JSON.stringify(value, null, 2) + '\n';
const originalApp = jsonFile({ port: 80, enabled: true, legacy: 'committed' });
const stagedApp = jsonFile({ port: 8080, enabled: true, legacy: 'staged' });
const beforeApp = jsonFile({ port: 9090, enabled: true, legacy: 'unpublished flag' });
const updatedPort = strategy => 'accepted ' + strategy + ' app <script>literal</script>';
const partialApp = jsonFile({ port: updatedPort('CLONE'), enabled: true, legacy: 'unpublished flag' });
const resultApp = strategy => jsonFile({ port: updatedPort(strategy), enabled: true, footer: strategy });
const resultSecond = strategy => {
  const state = { $ref: '#/components/schemas/Status' };
  const response = { description: 'Current status', content: { 'application/json': { schema: state } } };
  const original = strategy === 'legacy';
  const pageSize = { type: 'integer', maximum: original ? 1000007 : 1000006 };
  const results = { type: 'array', items: { type: 'string' }, maxItems: original ? 8 : 9, uniqueItems: original };
  return jsonFile({
    openapi: '3.1.0', info: { title: 'Integration', version: '1' },
    paths: {
      '/status': { get: { parameters: [{ in: 'query', name: 'filter', schema: state }], responses: { 200: response } } },
      '/products': { get: {
        parameters: [{ in: 'query', name: 'limit', schema: pageSize }],
        responses: { 200: { description: 'Products', content: { 'application/json': { schema: results } } } }
      } }
    },
    components: { schemas: { Status: { type: 'string', enum: ['ready', strategy] } } }
  });
};
const beforeSecond = resultSecond('legacy');
const apiWarnings = ['OPENAPI_REQUEST_SCHEMA_CHANGED', 'OPENAPI_RESPONSE_SCHEMA_CHANGED',
  'OPENAPI_REQUEST_LIMIT_TIGHTENED', 'OPENAPI_RESPONSE_LIMIT_RELAXED', 'ENUM_VALUES_REMOVED'];
const migrationPath = 'db/migration/V2__orders.sql';
const beforeSql = 'CREATE TABLE orders (id int, buyer int);\nCREATE TABLE stores (id int);\nCREATE TABLE legacy (id int);\n';
const partialSql = beforeSql.replace('buyer int', 'buyer int REFERENCES users(id)');
const resultSql = strategy => partialSql.replace('CREATE TABLE legacy (id int);',
  "DROP TABLE legacy;\nALTER TABLE orders ADD note text CHECK (note <> 'private_" + strategy + "');");
const sqlWarnings = ['SQL_MIGRATION_REWRITTEN', 'SQL_TABLE_DROPPED', 'SQL_CONSTRAINT_ADDED', 'SQL_CONSTRAINT_ADDED'];
const schemaPaths = [migrationPath, 'openapi.json'];
const reviewFiles = ['config.json', ...schemaPaths];
const reviewReadFiles = [...reviewFiles, 'verify.mjs'];
const reviewCalls = reviewReadFiles.length + 1;
const initialFiles = { 'config.json': beforeApp, [migrationPath]: beforeSql, 'openapi.json': beforeSecond };
const resultFiles = strategy => ({ 'config.json': resultApp(strategy), [migrationPath]: resultSql(strategy), 'openapi.json': resultSecond(strategy) });
const userNote = 'user untracked note must survive\n';
let currentCore, baseUrl, browser, page, report, jarSha256, phase = 'freeze final build and sources', sourceBefore, rawIndex, stagedPatch;
const redact = value => String(value).replaceAll(token, '[REDACTED]').replaceAll(credential, '[REDACTED]');
function redactEvidence(value) {
  if (Array.isArray(value)) return value.map(redactEvidence);
  if (value && typeof value === 'object') {
    return Object.fromEntries(Object.entries(value).map(([key, item]) => [
      key,
      /^(authorization|token|apikey|secret|password)$/i.test(key) ? '[REDACTED]' : redactEvidence(item)
    ]));
  }
  return typeof value === 'string' ? redact(value) : value;
}
const save = (name, value) => writeFileSync(join(evidence, name), JSON.stringify(redactEvidence(value), null, 2) + '\n', { flag: 'wx' });
const pass = name => { checks.push({ name, status: 'passed', at: new Date().toISOString() }); console.log(`PASS ${name}`); };
const wait = milliseconds => new Promise(done => setTimeout(done, milliseconds));
const taskDeadline = windows ? 600000 : 240000;
const requestDeadline = path => path.endsWith('/adopt') ? 300000 : 120000;
async function until(name, action, timeout = 120000, interval = 100) {
  const deadline = Date.now() + timeout;
  while (Date.now() < deadline) { const value = await action(); if (value) return value; await wait(interval); }
  throw new Error(`${name} did not complete within its bounded deadline`);
}
async function api(path, body, expected = 200) {
  const startedAt = new Date().toISOString(), method = body === undefined ? 'GET' : 'POST';
  const response = await fetch(`${baseUrl}/api${path}`, { method, headers: { Authorization: `Bearer ${token}`, 'Content-Type': 'application/json' },
    ...(body === undefined ? {} : { body: JSON.stringify(body) }), signal: AbortSignal.timeout(requestDeadline(path)) });
  const text = await response.text(); let value; try { value = JSON.parse(text); } catch { value = redact(text); }
  apiCalls.push({ startedAt, path, method, ...(body === undefined ? {} : { body }), status: response.status, response: value });
  assert.equal(response.status, expected, `${path}: HTTP ${response.status}: ${redact(text.slice(0, 500))}`); return value;
}
function git(workspace, ...args) {
  return execFileSync('git', ['--no-optional-locks', '-c', 'core.hooksPath=/dev/null', '-c', 'core.autocrlf=false', '-C', workspace, ...args], { encoding: 'utf8', windowsHide: true, timeout: windows ? 60000 : 20000 });
}
function treeFacts(workspace) {
  const paths = [...new Set(git(workspace, 'ls-files', '-z', '--cached', '--others', '--exclude-standard').split('\0').filter(Boolean))].sort();
  const metadata = git(workspace, 'rev-parse', 'HEAD', '--git-path', 'index', '--git-path', 'config').trimEnd().split(/\r?\n/);
  assert.equal(metadata.length, 3);
  const [head, indexPath, configPath] = metadata;
  return { head, branch: git(workspace, 'branch', '--show-current').trim(),
    index: digest(readFileSync(resolve(workspace, indexPath))), config: digest(readFileSync(resolve(workspace, configPath))), refs: git(workspace, 'for-each-ref', '--format=%(refname) %(objectname)'),
    status: git(workspace, 'status', '--porcelain=v1', '-uall'),
    files: paths.map(path => ({ path, exists: existsSync(join(workspace, path)), ...(existsSync(join(workspace, path)) ? { bytes: statSync(join(workspace, path)).size, sha256: digest(readFileSync(join(workspace, path))) } : {}) })) };
}
function preservedSource(adoptedPaths = []) {
  const current = treeFacts(source);
  for (const field of ['head', 'branch', 'index', 'config', 'refs']) assert.equal(current[field], sourceBefore[field], `Original source ${field} must survive adoption`);
  assert.deepEqual(readFileSync(join(source, '.git/index')), rawIndex, 'The original raw Git index bytes must survive');
  assert.equal(git(source, 'diff', '--cached', '--binary'), stagedPatch);
  assert.deepEqual(current.files.filter(file => !adoptedPaths.includes(file.path)), sourceBefore.files.filter(file => !adoptedPaths.includes(file.path)));
  assert.equal(readFileSync(join(source, 'user-note.txt'), 'utf8'), userNote);
  if (!adoptedPaths.length) assert.deepEqual(current, sourceBefore);
  return current;
}
function remember(value) {
  if (value?.pid && value.processStartedAt) identities.set(`${value.pid}@${value.processStartedAt}`, { pid: value.pid, processStartedAt: value.processStartedAt });
}
function requireAbsent(pid) {
  // Signal zero only queries existence. A live or inaccessible PID cannot be attributed without its birth time.
  assert.throws(() => process.kill(pid, 0), { code: 'ESRCH' }, 'Child without a birth time must be absent: ' + pid);
}
function verifyObservations(observations, sessions) {
  assert.ok(observations.length);
  const sessionIds = new Set(sessions.map(session => session.id));
  const origins = new Set(observations.map(item => item.id));
  assert.equal(origins.size, observations.length);
  for (const value of observations) {
    assert.ok(sessionIds.has(value.sessionId));
    assert.ok(Number.isSafeInteger(value.pid) && value.pid > 0 && value.pid <= 0x7fffffff);
    assert.equal(typeof value.processStartedAt, 'string');
    assert.equal(value.id, digest([value.sessionId, value.pid, value.processStartedAt].join('|')));
    if (value.processStartedAt !== '') {
      assert.ok(Number.isFinite(Date.parse(value.processStartedAt)));
      remember(value);
      continue;
    }
    // A short-lived descendant can exit between enumeration and reading its start time.
    assert.equal(value.role, 'DESCENDANT');
    assert.ok(['WORKER_PIPE', 'CORE_SNAPSHOT'].includes(value.origin));
    assert.ok(Number.isFinite(Date.parse(value.observedFromStartedAt)));
    assert.ok(origins.has(digest([value.sessionId, value.observedFromPid, value.observedFromStartedAt].join('|'))));
    requireAbsent(value.pid);
    exitedWithoutBirth.set(value.id, value);
  }
}
function probe(mode, pid, birth) {
  return JSON.parse(execFileSync(java, ['-Dfile.encoding=UTF-8', '-cp', classes, 'ProcessRecoveryProbe', mode, String(pid), birth], { encoding: 'utf8', windowsHide: true, timeout: 15000 }));
}
function inspectIdentities(name, mode = 'inspect-all') {
  const values = [...identities.values()], file = join(evidence, `${name}-identities.tsv`); assert.ok(values.length);
  writeFileSync(file, values.map(value => `${value.pid}\t${value.processStartedAt}\n`).join(''), { flag: 'wx' });
  const args = ['-Dfile.encoding=UTF-8', '-cp', classes, 'ProcessRecoveryProbe', mode, file];
  save(`${name}-command.json`, { command: [java, ...args], inputSha256: digest(readFileSync(file)), originalIdentities: values });
  const results = JSON.parse(execFileSync(java, args, { encoding: 'utf8', windowsHide: true, timeout: 60000, maxBuffer: 8 * 1024 * 1024 }));
  assert.equal(results.length, values.length);
  results.forEach((value, index) => { assert.equal(value.pid, values[index].pid); assert.equal(Date.parse(value.originalStartedAt), Date.parse(values[index].processStartedAt)); });
  save(`${name}.json`, results); return results;
}
async function facts(taskId) {
  const [task, requests, executions, runs, leases, sessions] = await Promise.all([api(`/tasks/${taskId}`), api(`/tasks/${taskId}/model-requests?limit=100`),
    api(`/tasks/${taskId}/task-executions?limit=100`), api(`/tasks/${taskId}/agent-runs?limit=100`), api(`/tasks/${taskId}/worker-leases?limit=100`), api(`/tasks/${taskId}/process-sessions`)]);
  for (const response of [requests, executions, runs, leases]) assert.equal(response.hasMore, false);
  for (const session of sessions) { remember(session); (session.recordedProcesses || []).forEach(remember); (session.processes || []).forEach(remember); }
  const value = { task, requests: requests.requests, executions: executions.executions, runs: runs.runs, leases: leases.leases, sessions }; latestFacts.set(taskId, value); return value;
}
async function settled(taskId) {
  return until('Original completed root and acceptance state', async () => {
    const [task, executions] = await Promise.all([api(`/tasks/${taskId}`), api(`/tasks/${taskId}/task-executions?limit=100`)]);
    if (['FAILED', 'UNKNOWN', 'CANCELLED', 'WAITING_INPUT'].includes(task.state)) throw new Error(`Unexpected original task state ${task.state}: ${redact(task.error || '')}`);
    return task.state === 'AWAITING_ACCEPTANCE' && executions.executions[0]?.endedAt ? facts(taskId) : null;
  }, taskDeadline, 900);
}
async function startCore() {
  const number = cores.length + 1, args = ['-Dfile.encoding=UTF-8', `-Djdk.net.unixdomain.tmpdir=${nioDirectory}`,
    '-Djdk.virtualThreadScheduler.parallelism=2', '-Djdk.virtualThreadScheduler.maxPoolSize=2', '-jar', jar];
  const child = spawn(java, args, { cwd: directory, windowsHide: true, stdio: ['ignore', 'pipe', 'pipe'], env: { ...process.env,
    WORKBENCH_CORE_URL: '', WORKBENCH_CORE_TOKEN: '', WORKBENCH_TOKEN: token, WORKBENCH_PORT: '0', WORKBENCH_DATA_DIR: data, WORKBENCH_SHARED_CAPACITY_DIR: join(data, 'shared-model-capacity'), LOGGING_LEVEL_ROOT: 'INFO' } });
  const core = { number, child, logs: '', error: null }; cores.push(core); currentCore = core;
  for (const stream of [child.stdout, child.stderr]) stream.on('data', bytes => core.logs += bytes.toString()); child.once('error', error => core.error = error);
  core.identity = probe('identity', child.pid, '-'); remember(core.identity);
  await until('Original ordinary Jar startup', () => {
    if (core.error) throw core.error; if (child.exitCode !== null || child.signalCode !== null) throw new Error('Original core exited during startup');
    const port = core.logs.match(/Tomcat started on port (\d+)/)?.[1]; if (port) { baseUrl = `http://127.0.0.1:${port}`; core.baseUrl = baseUrl; return true; }
  });
  const health = await api('/health'); assert.equal(health.version, version); assert.equal(health.apiVersion, 1); assert.equal(health.schemaVersion, 20);
  assert.equal(health.integrationQueueProtocolVersion, 1); assert.equal(health.checkpointProtocolVersion, 1); assert.equal(health.fileToolProtocolVersion, 2); assert.equal(health.corePid, child.pid);
  const running = (await api('/workers')).filter(value => value.state === 'RUNNING'); assert.equal(running.length, 1); core.worker = running[0]; remember(core.worker);
  assert.equal(core.worker.deployment, 'LOCAL_PROCESS'); assert.equal(core.worker.corePid, child.pid); assert.equal(core.worker.parentPid, child.pid); assert.notEqual(core.worker.pid, child.pid);
  assert.equal(probe('inspect', core.worker.pid, core.worker.processStartedAt).matchesOriginal, true);
  save(`core-${number}-startup.json`, { command: [java, ...args], health, identity: core.identity, worker: core.worker }); return core;
}
async function stopCore(core) {
  assert.equal(baseUrl, core.baseUrl, 'Only the currently owned core may receive shutdown');
  const before = inspectIdentities(`core-${core.number}-before-shutdown`);
  for (const original of [core.identity, core.worker]) assert.ok(before.some(value => value.pid === original.pid && Date.parse(value.originalStartedAt) === Date.parse(original.processStartedAt) && value.alive && value.matchesOriginal));
  await api('/shutdown', {}); await until('Original core normal shutdown', () => core.child.exitCode !== null || core.child.signalCode !== null, 30000);
  await until('Original Worker normal shutdown', () => probe('inspect', core.worker.pid, core.worker.processStartedAt).originalStopped, 15000);
  const stopped = inspectIdentities(`core-${core.number}-after-shutdown`);
  // Enumeration can outlive a short-lived process. Recheck only an inconclusive observation with its original birth.
  for (const value of stopped) {
    if (value.originalStopped) continue;
    assert.ok(value.alive && !value.currentStartedAt && !value.matchesOriginal, 'Original process still running: ' + value.pid);
    const checked = probe('inspect', value.pid, value.originalStartedAt);
    save(`core-${core.number}-recheck-${value.pid}-${Date.parse(value.originalStartedAt)}.json`, checked);
    assert.equal(checked.pid, value.pid);
    assert.equal(checked.originalStartedAt, value.originalStartedAt);
    assert.ok(checked.originalStopped && !checked.stopRequested, 'Unconfirmed original process: ' + value.pid);
  }
  for (const value of exitedWithoutBirth.values()) requireAbsent(value.pid);
  save(`core-${core.number}-absent-descendants.json`, [...exitedWithoutBirth.values()]);
}
const queue = bindingId => api(`/repository-integration-queue?bindingId=${encodeURIComponent(bindingId)}`);
const preview = candidate => api(`/repository-integration-queue/${candidate.id}/preview`);
const adoptBody = (candidate, paths) => ({ expectedTargetVersion: candidate.targetSnapshot.source.version, paths, confirmReview: true });
const selectionBody = (candidate, paths) => ({ expectedTargetVersion: candidate.targetSnapshot.source.version, paths });
const validationBody = selection => ({ ...selectionBody(selection.candidate, selection.selectedPaths), selectionDigest: selection.selectionDigest,
  ...(selection.selectedBlocks.length ? { blocks: selection.selectedBlocks } : {}) });
const confirmedBody = (candidate, validation) => ({ ...adoptBody(candidate, validation.paths), selectionDigest: validation.selectionDigest, validationTaskId: validation.taskId,
  ...(validation.selectedBlocks.length ? { blocks: validation.selectedBlocks } : {}) });
const integrationPath = candidate => `/repository-integration-queue/${candidate.id}`;
async function waitForValidation(candidate, started, expected) {
  const receipt = await until('Original combination validation execution settlement', async () => {
    const value = await api(`${integrationPath(candidate)}/validation?selectionDigest=${started.selectionDigest}`);
    assert.equal(value.taskId, started.taskId);
    assert.equal(value.selectionDigest, started.selectionDigest);
    if (['RUNNING', 'QUEUED'].includes(value.status)) return null;
    return value;
  }, taskDeadline, 900);
  const current = await facts(receipt.taskId);
  assert.equal(receipt.status, expected, JSON.stringify(receipt));
  assert.equal(current.task.integrationValidation.parentTaskId, candidate.taskId);
  assert.equal(current.task.integrationValidation.candidateId, candidate.id);
  assert.equal(current.task.integrationValidation.selectionDigest, receipt.selectionDigest);
  assert.deepEqual(current.task.integrationValidation.paths, receipt.paths);
  const selection = current.task.integrationValidation;
  assert.equal(selection.semanticCoverage.status, 'CHECKED');
  assert.equal(selection.semanticCoverage.checkedPairs, receipt.paths.length);
  const expectedWarnings = receipt.paths.includes('openapi.json') ? [...sqlWarnings, ...apiWarnings]
    : [receipt.selectedBlocks.length ? 'CONFIG_TYPE_CHANGED' : 'CONFIG_KEY_REMOVED'];
  assert.deepEqual(selection.semanticWarnings.map(warning => warning.kind), expectedWarnings);
  assert.equal(JSON.stringify(selection.semanticWarnings).includes('private_CLONE'), false);
  assert.equal(JSON.stringify(selection.semanticWarnings).includes('unpublished flag'), false);
  assert.equal(current.task.workspaceOwnership.strategy, 'CLONE');
  assert.notEqual(current.task.workspace, source);
  assert.equal(current.task.preparedIntegrationVersion, receipt.version);
  assert.equal(current.task.verification.version, receipt.version);
  assert.ok(current.executions[0].endedAt);
  assert.equal(current.executions[0].state, expected === 'APPROVED' ? 'SUCCEEDED' : 'FAILED');
  const check = current.task.evidence.find(item => item.kind === 'VERIFICATION' && item.command === 'node verify.mjs');
  assert.ok(check);
  assert.equal(check.executorPid, currentCore.worker.pid);
  if (expected === 'APPROVED') {
    const review = current.task.evidence.find(item => item.kind === 'REVIEW');
    assert.equal(current.task.review.version, receipt.version);
    assert.equal(current.task.review.status, 'APPROVED');
    assert.equal(review.independent, true);
    assert.notEqual(review.reviewWorkspace, current.task.workspace);
    assert.equal(review.version, receipt.version);
    assert.equal(check.status, 'PASSED');
    const nodeReceipt = JSON.parse(check.output.match(/INTEGRATION_NODE_VERIFIED (\{[^\r\n]+\})/)[1]);
    assert.equal(nodeReceipt.appSha256, digest(receipt.selectedBlocks.length ? partialApp : resultApp('CLONE')));
    assert.equal(nodeReceipt.secondSha256, digest(receipt.paths.includes('openapi.json') ? resultSecond('CLONE') : beforeSecond));
    assert.equal(nodeReceipt.sqlSha256, digest(receipt.paths.includes(migrationPath) ? resultSql('CLONE') : beforeSql));
    assert.equal(current.requests.length, reviewCalls);
    assert.ok(current.requests.every(value => value.state === 'SUCCEEDED' && value.executorPid === currentCore.worker.pid));
  } else {
    assert.equal(check.status, 'FAILED');
    assert.equal(current.task.evidence.some(item => item.kind === 'REVIEW'), false);
    assert.deepEqual(current.requests, []);
  }
  assert.equal(receipt.usedCalls, current.requests.length);
  save(`validation-${receipt.taskId}.json`, { receipt, current });
  return receipt;
}
function checkAdoptedVersion(result, receipt) {
  assert.equal(result.revalidation, 'PASSED');
  assert.equal(result.target.version, receipt.version);
  assert.equal(result.target.snapshot.source.version, receipt.version);
  assert.equal(result.selectionDigest, receipt.selectionDigest);
  assert.equal(result.combinationEvidence.validationTaskId, receipt.taskId);
  assert.equal(result.combinationEvidence.version, receipt.version);
  assert.equal(result.combinationEvidence.selectionDigest, receipt.selectionDigest);
  assert.equal(result.combinationEvidence.preparationOperationId, latestFacts.get(receipt.taskId).task.integrationPreparationId);
}
async function filePreview(candidate, path, strategy) {
  const value = await api(`/repository-integration-queue/${candidate.id}/files?path=${encodeURIComponent(path)}`);
  const before = initialFiles[path], after = resultFiles(strategy)[path];
  assert.equal(value.candidateId, candidate.id); assert.equal(value.path, path);
  for (const [side, text] of [['before', before], ['after', after]]) {
    assert.equal(value[side].format, 'UTF8_TEXT'); assert.equal(value[side].exists, true); assert.equal(value[side].text, text);
    assert.equal(value[side].bytes, Buffer.byteLength(text)); assert.equal(value[side].sha256, digest(text));
  }
  return value;
}
async function archive(taskId, name, expectedCandidate) {
  const response = await fetch(`${baseUrl}/api/tasks/${taskId}/export`, { headers: { Authorization: `Bearer ${token}` }, signal: AbortSignal.timeout(30000) });
  assert.equal(response.status, 200, `Original task export failed: ${response.status}`); const bytes = Buffer.from(await response.arrayBuffer());
  writeFileSync(join(evidence, `${name}.zip`), bytes, { flag: 'wx' });
  const task = JSON.parse(zipEntry(bytes, 'task.json')), integrations = JSON.parse(zipEntry(bytes, 'repository-integrations.json')), checkpoints = JSON.parse(zipEntry(bytes, 'checkpoints.json'));
  const candidate = integrations.candidates.find(value => value.id === expectedCandidate.id); assert.deepEqual(candidate, expectedCandidate);
  assert.equal(task.state, 'COMPLETED'); assert.equal(task.repositoryIntegrationCandidateId, candidate.id); assert.deepEqual(task.acceptanceRecord, candidate.acceptanceRecord);
  const manifests = [];
  for (const [field, kind] of [['baselineCheckpoint', 'WORKSPACE_READY'], ['resultCheckpoint', 'EXECUTION_END']]) {
    const reference = candidate[field], record = checkpoints.find(value => value.id === reference.id); assert.ok(record); assert.equal(record.manifestSha256, reference.manifestSha256);
    const content = zipEntry(bytes, `checkpoints/tasks/${reference.id}/manifest.json`); assert.equal(digest(content), reference.manifestSha256);
    const manifest = JSON.parse(content); assert.equal(manifest.taskId, taskId); assert.equal(manifest.metadata.kind, kind); assert.equal(manifest.status, 'READY'); manifests.push(manifest);
    for (const file of manifest.files.filter(value => value.state === 'STORED')) {
      const blob = zipEntry(bytes, `checkpoints/objects/${file.blob}`); assert.equal(digest(blob), file.sha256); assert.equal(blob.length, file.bytes);
    }
    if (manifest.index.present) assert.equal(digest(zipEntry(bytes, `checkpoints/objects/${manifest.index.blob}`)), manifest.index.sha256);
    for (const staged of manifest.index.stagedObjects) {
      const blob = zipEntry(bytes, `checkpoints/objects/${staged.blob}`); assert.equal(digest(blob), staged.blob); assert.equal(blob.length, staged.bytes);
      assert.equal(createHash(manifest.objectFormat === 'sha1' ? 'sha1' : 'sha256').update(Buffer.from(`blob ${blob.length}\0`)).update(blob).digest('hex'), staged.objectId);
    }
  }
  assert.equal(manifests[1].version, candidate.acceptedVersion); assert.equal(manifests[1].metadata.taskExecutionId, task.taskExecutionId);
  for (const change of candidate.originalChangedPaths) for (const [side, manifest] of [['before', manifests[0]], ['after', manifests[1]]]) {
    const file = manifest.files.find(value => value.path === change.path); assert.ok(file); assert.equal(file.blob, change[`${side}Blob`]);
    assert.equal(file.sha256, change[`${side}Sha256`]); assert.equal(digest(zipEntry(bytes, `checkpoints/objects/${change[`${side}Blob`]}`)), change[`${side}Sha256`]);
  }
  const observations = JSON.parse(zipEntry(bytes, 'process-observations.json'));
  const sessions = JSON.parse(zipEntry(bytes, 'process-sessions.json')); sessions.forEach(value => { remember(value); (value.recordedProcesses || []).forEach(remember); });
  verifyObservations(observations, sessions);
  if (candidate.state === 'ADOPTED') {
    assert.equal(integrations.attempts.length, 3); assert.ok(integrations.attempts.every(value => value.state === 'APPLIED'));
    assert.deepEqual(integrations.attempts.flatMap(value => value.writtenPaths).sort(), ['config.json', ...reviewFiles]);
    const schemaAttempt = integrations.attempts.find(item => item.paths.includes(migrationPath));
    assert.deepEqual(schemaAttempt.semanticWarnings.map(item => item.kind), [...sqlWarnings, ...apiWarnings]);
    assert.equal(JSON.stringify(schemaAttempt.semanticWarnings).includes('private_CLONE'), false);
    assert.deepEqual(integrations.validations.map(item => item.summary.status), ['FAILED', 'APPROVED', 'APPROVED', 'APPROVED']);
    const blockAttempt = integrations.attempts.find(item => item.selectedBlocks.length);
    assert.equal(blockAttempt.partialFiles[0].afterBlob, digest(partialApp));
    assert.deepEqual(zipEntry(bytes, 'checkpoints/objects/' + digest(partialApp)), Buffer.from(partialApp));
    for (const attempt of integrations.attempts) {
      const proof = attempt.combinationEvidence;
      const validation = integrations.validations.find(item => item.summary.taskId === proof.validationTaskId);
      assert.equal(validation.summary.status, 'APPROVED');
      assert.equal(validation.taskExecutionId, proof.taskExecutionId);
      assert.equal(validation.selection.selectionDigest, attempt.selectionDigest);
      assert.deepEqual(validation.selection.blocks ?? [], attempt.selectedBlocks);
      assert.deepEqual(validation.selection.partialFiles ?? [], attempt.partialFiles);
      assert.deepEqual(validation.selection.paths, attempt.paths);
      assert.deepEqual(validation.selection.semanticWarnings, attempt.semanticWarnings);
      assert.deepEqual(validation.selection.semanticCoverage, attempt.semanticCoverage);
      assert.equal(validation.summary.version, attempt.result.version);
      assert.equal(proof.version, attempt.result.version);
      assert.deepEqual(validation.evidence.filter(item => item.kind === 'VERIFICATION').map(item => item.id), proof.verificationEvidenceIds);
      const review = validation.evidence.find(item => item.kind === 'REVIEW' && item.independent);
      assert.equal(review.id, proof.reviewEvidenceId);
      assert.equal(review.agentRunId, proof.reviewAgentRunId);
    }
  } else assert.deepEqual(integrations.attempts, []);
  save(`${name}-verification.json`, { bytes: bytes.length, sha256: digest(bytes), task, integrations, checkpointReferences: [candidate.baselineCheckpoint, candidate.resultCheckpoint], processObservations: observations.length });
  return { task, integrations, checkpoints };
}

// This model checks deterministic tool and identity protocol behavior; it does not certify any model provider's quality.
const model = createServer(async (request, response) => {
  try {
    const chunks = []; for await (const chunk of request) chunks.push(chunk); const bytes = Buffer.concat(chunks), body = JSON.parse(bytes), { prompt, results, names } = inspectModel(body);
    assert.equal(request.url, '/v1/chat/completions'); assert.equal(request.headers.authorization, `Bearer ${credential}`); assert.equal(body.model, 'integration-local-protocol');
    const marker = [...tasks.keys()].find(value => prompt.includes(value)); assert.ok(marker);
    const { id: parentId, strategy } = tasks.get(marker);
    let taskId = parentId;
    if (prompt.includes('这是仓库整合的独立复审')) {
      const running = (await api('/state')).tasks.filter(task => task.integrationValidation?.parentTaskId === parentId && ['RUNNING', 'WAITING_RESOURCE'].includes(task.state));
      assert.equal(running.length, 1);
      taskId = running[0].id;
      assert.ok(prompt.includes(running[0].integrationValidation.selectionDigest));
    }
    const current = await facts(taskId);
    const original = current.requests.find(value => value.state === 'DISPATCHING' && value.inputDigest === digest(bytes)); assert.ok(original, 'Original request must persist before HTTP dispatch');
    assert.equal(original.executorPid, currentCore.worker.pid); assert.equal(original.processStartedAt, currentCore.worker.processStartedAt);
    assert.equal(original.taskExecutionId, current.task.taskExecutionId); assert.equal(original.dispatchActionId, current.task.dispatchActionId);
    const lease = current.leases.find(value => value.id === original.workerLeaseId); assert.ok(lease); assert.equal(lease.executorPid, currentCore.worker.pid);
    const stage = prompt.match(/阶段 kind=([A-Z_]+)/)?.[1]; assert.notEqual(stage, 'REPAIR', 'Successful fixture must not require a repair replay');
    calls.push({ number: calls.length + 1, marker, taskId, stage, request: original, workerLease: lease, completedTools: results.length });
    for (const value of results) assert.equal(JSON.parse(value.content).error, undefined);
    const tool = (name, path, args = {}) => {
      assert.ok(names.includes(name)); return { role: 'assistant', content: null, tool_calls: [{ id: `integration-${calls.length}-${name}`, type: 'function', function: { name, arguments: JSON.stringify({ path, ...args }) } }] };
    };
    let message = { role: 'assistant', content: 'Original local integration protocol stage completed.' };
    if (stage === 'IMPLEMENT') {
      const output = resultFiles(strategy);
      if (results.length < reviewFiles.length) {
        message = tool('read_file', reviewFiles[results.length]);
      } else if (results.length < reviewFiles.length * 2) {
        const index = results.length - reviewFiles.length, path = reviewFiles[index];
        const read = JSON.parse(results[index].content);
        assert.equal(read.content, initialFiles[path]);
        assert.match(read.readVersion, /^file-read-/);
        message = tool('write_file', path, { content: output[path], expectedVersion: read.readVersion });
      } else {
        assert.equal(results.length, reviewFiles.length * 2, 'No tool replay');
        for (const path of reviewFiles) assert.equal(readFileSync(join(current.task.workspace, path), 'utf8'), output[path]);
      }
    } else if (stage === 'REVIEW') {
      assert.ok(!names.includes('write_file') && !names.includes('run_command'), 'Independent review cannot write or run commands');
      const review = current.runs.find(value => value.id === original.agentRunId); assert.ok(review); assert.notEqual(dirname(review.workspace), dirname(current.task.workspace));
      const paths = current.task.integrationValidation?.paths;
      const expected = resultFiles(strategy);
      if (paths && !paths.includes('openapi.json')) Object.assign(expected, { 'openapi.json': beforeSecond, [migrationPath]: beforeSql });
      if (current.task.integrationValidation?.blocks?.length) expected['config.json'] = partialApp;
      for (const path of reviewFiles) assert.equal(readFileSync(join(review.workspace, path), 'utf8'), expected[path]);
      if (results.length < reviewReadFiles.length) {
        message = tool('read_file', reviewReadFiles[results.length]);
      } else {
        assert.equal(results.length, reviewReadFiles.length);
        const verification = readFileSync(join(source, 'verify.mjs'), 'utf8');
        for (const [index, path] of reviewReadFiles.entries()) {
          assert.equal(JSON.parse(results[index].content).content, path === 'verify.mjs' ? verification : expected[path]);
        }
        const approval = { approved: true, issues: [], summary: 'Read configuration, migration, API and verification script in the independent review copy.' };
        if (!current.task.integrationValidation) {
          const changesText = prompt.split('验收检查变更（相对任务开始时的实际文件）：')[1]?.split('\n')[0];
          assert.ok(changesText);
          const changes = JSON.parse(changesText);
          assert.equal(changes.baselineVersion, current.task.baselineVersion); assert.equal(changes.version, current.task.version);
          assert.equal(changes.unscannedFiles, 0); assert.deepEqual(changes.files.map(file => file.path), [migrationPath]);
          const [file] = changes.files;
          assert.equal(file.beforeSha256, digest(beforeSql)); assert.equal(file.afterSha256, digest(expected[migrationPath]));
          assert.equal(file.beforeExists, true); assert.equal(file.afterExists, true);
          assert.equal(file.beforeExecutable, false); assert.equal(file.afterExecutable, false);
          assert.deepEqual(file.reasons, ['ASSERTION']); assert.equal(file.textCompared, true);
          assert.equal(file.removedAssertions, 0); assert.equal(file.addedAssertions, 1);
          approval.checkReviews = [{ path: migrationPath, preserved: true,
            reason: 'Added a note CHECK constraint and preserved the original verification script.',
            evidence: 'Read the migration and verify.mjs; the accepted-combination assertion remains unchanged.' }];
        }
        message = { role: 'assistant', content: JSON.stringify(approval) };
      }
    }
    response.writeHead(200, { 'Content-Type': 'application/json' }); response.end(JSON.stringify({ id: `integration-response-${calls.length}`, model: body.model,
      choices: [{ message, finish_reason: message.tool_calls ? 'tool_calls' : 'stop' }], usage: { prompt_tokens: 10, completion_tokens: 5 } }));
  } catch (error) { modelErrors.push(redact(error.message)); response.writeHead(500, { 'Content-Type': 'application/json' }); response.end('{"error":{"message":"Local integration protocol fixture failed"}}'); }
});
const web = createServer(async (request, response) => {
  try {
    const path = new URL(request.url, 'http://127.0.0.1').pathname;
    if (path.startsWith('/service/api/')) {
      const chunks = []; for await (const chunk of request) chunks.push(chunk); const body = Buffer.concat(chunks);
      const upstream = await fetch(`${baseUrl}${request.url.slice('/service'.length)}`, { method: request.method, headers: { Authorization: request.headers.authorization || '', 'Content-Type': 'application/json' },
        ...(!['GET', 'HEAD'].includes(request.method) ? { body } : {}), signal: AbortSignal.timeout(requestDeadline(path)) });
      const content = Buffer.from(await upstream.arrayBuffer());
      if (request.method === 'POST') browserMutations.push({ path: request.url, body: JSON.parse(body), status: upstream.status, response: JSON.parse(content) });
      response.writeHead(upstream.status, { 'Content-Type': upstream.headers.get('content-type') || 'application/json', 'Cache-Control': 'no-store' }); response.end(content); return;
    }
    if (path === '/workbench-config.json') { response.writeHead(200, { 'Content-Type': 'application/json', 'Cache-Control': 'no-store' }); response.end('{"apiBaseUrl":"/service"}'); return; }
    if (path === '/__integration_frozen_build__') { response.writeHead(200, { 'Content-Type': 'application/json' }); response.end(JSON.stringify({ proof, webFiles })); return; }
    const file = path === '/' ? '/index.html' : path, original = webFiles.find(value => `/${value.path}` === file);
    if (!original) { response.writeHead(404); response.end(); return; }
    const content = readFileSync(join(webDist, original.path)); assert.equal(digest(content), original.sha256); served.set(file, original.sha256);
    response.writeHead(200, { 'Content-Type': { '.html': 'text/html; charset=utf-8', '.js': 'text/javascript; charset=utf-8', '.css': 'text/css; charset=utf-8', '.svg': 'image/svg+xml' }[extname(file)] || 'application/octet-stream', 'Cache-Control': 'no-store' }); response.end(content);
  } catch (error) { response.writeHead(502); response.end(); }
});

try {
  assert.ok(existsSync(originalJar) && existsSync(join(root, 'web/dist/index.html')), 'Build the current ordinary final Jar and production Web before acceptance');
  const sourceNames = execFileSync('git', ['ls-files', '-z', '--cached', '--others', '--exclude-standard', '--', 'core/src/main', 'core/pom.xml', 'package.json', 'package-lock.json', 'web/src', 'web/public', 'web/index.html', 'web/package.json', 'web/package-lock.json', 'web/vite.config.ts', 'web/tsconfig.json'], { cwd: root, windowsHide: true }).toString('utf8').split('\0').filter(Boolean);
  sourceNames.push('tools/repository-integration-smoke.mjs', 'tools/java-runtime.mjs', 'tools/team-smoke-fixture.mjs', 'tools/ProcessRecoveryProbe.java');
  for (const file of [...new Set(sourceNames)].sort()) {
    const bytes = readFileSync(join(root, file)), target = join(frozen, 'sources', file); mkdirSync(dirname(target), { recursive: true }); writeFileSync(target, bytes, { flag: 'wx' });
    sources.push({ file, bytes: bytes.length, sha256: digest(bytes) });
  }
  jarSha256 = digest(readFileSync(originalJar)); copyFileSync(originalJar, jar); cpSync(join(root, 'web/dist'), webDist, { recursive: true, dereference: false });
  for (const file of readdirSync(webDist, { recursive: true }).filter(file => statSync(join(webDist, file)).isFile()).sort()) {
    const bytes = readFileSync(join(webDist, file)); webFiles.push({ path: file.replaceAll('\\', '/'), bytes: bytes.length, sha256: digest(bytes) });
  }
  phase = 'compile original identity probe once';
  execFileSync(join(javaRoot, 'bin', windows ? 'javac.exe' : 'javac'), ['-encoding', 'UTF-8', '-d', classes, join(frozen, 'sources/tools/ProcessRecoveryProbe.java')], { windowsHide: true, timeout: 30000 });
  save('fixture.json', { version, productionEntry: 'JarLauncher', jar: originalJar, frozenJar: jar, jarSha256, scriptSha256, sources, webFiles,
    modelScope: 'DETERMINISTIC_LOCAL_TOOL_AND_IDENTITY_PROTOCOL_ONLY; NOT_PROVIDER_QUALITY_CERTIFICATION', schedulerParallelism: 2, schedulerMaxPoolSize: 2,
    sourceBaseCommit: execFileSync('git', ['rev-parse', 'HEAD'], { cwd: root, windowsHide: true, encoding: 'utf8' }).trim(),
    fixtureClassesCompiledOnce: true, fixtureClasses: readdirSync(classes, { recursive: true }).filter(file => file.endsWith('.class')).map(file => ({ file: file.replaceAll('\\', '/'), sha256: digest(readFileSync(join(classes, file))) })),
    productionClasses: ['dev/agentworkbench/IntegrationContracts.class', 'dev/agentworkbench/OpenApiContract.class', 'dev/agentworkbench/OpenApiLimits.class', 'dev/agentworkbench/IntegrationMigrations.class', 'dev/agentworkbench/SqlMigrationContract.class', 'dev/agentworkbench/RepositoryIntegrationBlocks.class', 'dev/agentworkbench/RepositoryIntegrationQueue.class', 'dev/agentworkbench/RepositoryIntegrationValidation.class', 'dev/agentworkbench/RepositoryIntegrationFiles.class', 'dev/agentworkbench/WorkbenchController.class', 'dev/agentworkbench/WorkerProcessMain.class', 'dev/agentworkbench/runtime/WorkspaceRuntime.class']
      .map(file => ({ file, sha256: digest(zipEntry(readFileSync(jar), `BOOT-INF/classes/${file}`)) })), processCoverage: 'ORIGINAL_CORES_WORKERS_AND_COMPLETE_EXPORTED_TASK_OBSERVATIONS; CORE_PREVIEW_GIT_PROCESSES_NOT_PERSISTED_IN_WORKER_LEDGER' });
  phase = 'real dirty source'; mkdirSync(source); writeFileSync(join(source, '.gitattributes'), '* -text\n');
  writeFileSync(join(source, 'config.json'), originalApp); writeFileSync(join(source, 'openapi.json'), beforeSecond);
  mkdirSync(dirname(join(source, migrationPath)), { recursive: true });
  writeFileSync(join(source, migrationPath), beforeSql);
  const acceptedCombinations = [initialFiles, { ...initialFiles, 'config.json': partialApp },
    { ...initialFiles, 'config.json': resultApp('CLONE') }, resultFiles('CLONE'), resultFiles('WORKTREE')];
  writeFileSync(join(source, 'verify.mjs'), `import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { createHash } from 'node:crypto';
assert.equal(process.env.WORKBENCH_TOKEN, undefined);
const files = ${JSON.stringify(reviewFiles)};
const current = Object.fromEntries(files.map(path => [path, readFileSync(path, 'utf8')]));
const valid = ${JSON.stringify(acceptedCombinations)}.some(expected => files.every(path => expected[path] === current[path]));
assert.equal(valid, true, 'Migration and API must follow config.json and use the same implementation');
const hash = path => createHash('sha256').update(current[path]).digest('hex');
console.log('INTEGRATION_NODE_VERIFIED ' + JSON.stringify({pid: process.pid, parentPid: process.ppid,
  appSha256: hash('config.json'), secondSha256: hash('openapi.json'), sqlSha256: hash(${JSON.stringify(migrationPath)})}));
`);
  git(source, 'init', '--initial-branch=main'); git(source, 'config', 'user.name', 'Integration fixture'); git(source, 'config', 'user.email', 'integration@example.invalid'); git(source, 'add', '.'); git(source, 'commit', '-m', 'original integration fixture');
  writeFileSync(join(source, 'config.json'), stagedApp); git(source, 'add', 'config.json'); writeFileSync(join(source, 'config.json'), beforeApp); writeFileSync(join(source, 'user-note.txt'), userNote);
  sourceBefore = treeFacts(source); rawIndex = readFileSync(join(source, '.git/index')); stagedPatch = git(source, 'diff', '--cached', '--binary');
  assert.equal(git(source, 'show', ':config.json'), stagedApp); assert.match(sourceBefore.status, /MM config\.json/); assert.match(sourceBefore.status, /\?\? user-note\.txt/);
  writeFileSync(join(evidence, 'original-source-index.bin'), rawIndex, { flag: 'wx' }); writeFileSync(join(evidence, 'original-staged.patch'), stagedPatch, { flag: 'wx' }); save('original-source.json', sourceBefore);
  await new Promise(done => model.listen(0, '127.0.0.1', done)); const firstCore = await startCore(); pass('Ordinary frozen final Jar and independent original Worker exposed integration/checkpoint/file protocols');
  const project = await api('/projects', { path: source }), route = await api('/routes', { name: 'Actual integration local protocol', engine: 'API', model: 'integration-local-protocol', baseUrl: `http://127.0.0.1:${model.address().port}/v1`, apiKey: credential });
  const completed = [], candidates = [];
  for (const strategy of ['CLONE', 'WORKTREE']) {
    phase = `${strategy} actual Worker execution and independent review`;
    const available = await api(`/repository-bindings/${project.repositoryBindingId}/workspace-options`), marker = `REPOSITORY_INTEGRATION_${strategy}`;
    const task = await api('/tasks', { projectId: project.id, routeId: route.id, title: `真实整合 ${strategy}`, goal: marker, mode: 'LEAD', includeChanges: true,
      workspaceSelection: { strategy, ref: 'HEAD', expectedHead: available.source.head, sourceVersion: available.source.version, sourceIndex: available.source.index },
      contract: { scope: ['**'], acceptance: ['Read and change the configuration, migration and API. The migration and API require the matching config.json. Preserve staged, unstaged and untracked source until adoption.'],
        commands: ['node verify.mjs'], reviewFiles }, budget: { maxCalls: 30, reserveCalls: 7 } });
    tasks.set(marker, { id: task.id, strategy }); await api(`/tasks/${task.id}/approve`, {});
    const current = await settled(task.id); completed.push(current); save(`${strategy}-original-completed.json`, current);
    assert.equal(current.task.workspaceOwnership.strategy, strategy); assert.equal(current.task.workspaceSelection.includeChanges, true); assert.equal(current.executions[0].state, 'SUCCEEDED'); assert.ok(current.executions[0].endedAt);
    assert.equal(current.task.verification.status, 'PASSED'); assert.equal(current.task.review.status, 'APPROVED'); assert.equal(current.task.review.version, current.task.version);
    const verification = current.task.evidence.find(value => value.kind === 'VERIFICATION' && value.status === 'PASSED' && value.command === 'node verify.mjs'); assert.ok(verification);
    const nodeReceipt = JSON.parse(verification.output.match(/INTEGRATION_NODE_VERIFIED (\{[^\r\n]+\})/)[1]);
    assert.equal(nodeReceipt.appSha256, digest(resultApp(strategy))); assert.equal(nodeReceipt.secondSha256, digest(resultSecond(strategy)));
    assert.equal(nodeReceipt.sqlSha256, digest(resultSql(strategy)));
    assert.ok(Number.isSafeInteger(nodeReceipt.pid) && nodeReceipt.pid > 0 && Number.isSafeInteger(nodeReceipt.parentPid) && nodeReceipt.parentPid > 0);
    assert.equal(verification.executorPid, firstCore.worker.pid); assert.equal(verification.processStartedAt, firstCore.worker.processStartedAt);
    save(`${strategy}-original-node-verification.json`, { nodeReceipt, evidence: verification, executionWrapper: windows ? 'PowerShell' : 'sh', directNodeParentIsNotAssumed: true });
    assert.ok(current.task.evidence.some(value => value.kind === 'REVIEW' && value.independent && value.reviewWorkspace !== current.task.workspace));
    assert.ok(current.requests.every(value => value.state === 'SUCCEEDED' && value.executorPid === firstCore.worker.pid && value.processStartedAt === firstCore.worker.processStartedAt));
    assert.equal(calls.filter(value => value.marker === marker && value.stage === 'IMPLEMENT').length, reviewFiles.length * 2 + 1);
    assert.equal(calls.filter(value => value.marker === marker && value.stage === 'REVIEW').length, reviewCalls);
    preservedSource(); const accepted = await api(`/tasks/${task.id}/accept`, {}); assert.equal(accepted.state, 'COMPLETED'); preservedSource();
    const page = await queue(project.repositoryBindingId), candidate = page.candidates.find(value => value.id === accepted.repositoryIntegrationCandidateId); assert.ok(candidate); candidates.push(candidate);
    assert.equal(candidate.taskId, task.id); assert.equal(candidate.state, 'PENDING'); assert.equal(candidate.queuePosition, candidates.length); assert.deepEqual(candidate.changedPaths.map(value => value.path), reviewFiles);
    assert.equal(candidate.acceptanceRecord.id, accepted.acceptanceRecord.id); assert.equal(candidate.acceptedVersion, current.task.version);
    const files = []; for (const path of reviewFiles) files.push(await filePreview(candidate, path, strategy)); save(`${strategy}-archived-file-previews.json`, files); save(`${strategy}-actual-acceptance.json`, { accepted, candidate, sourceAfter: preservedSource() });
    pass(`${strategy} actual Worker read/write, node verification, independent review-copy reads and settled HTTP acceptance created an ordered candidate without source writes`);
  }
  const [firstCandidate, secondCandidate] = candidates; assert.equal(firstCandidate.queueKey, secondCandidate.queueKey);
  phase = 'queue blocking, pagination and malformed selection';
  const firstPage = await api(`/repository-integration-queue?bindingId=${project.repositoryBindingId}&limit=1`); assert.equal(firstPage.hasMore, true); assert.equal(firstPage.total, 2); assert.equal(firstPage.candidates[0].id, firstCandidate.id);
  const secondPage = await api(`/repository-integration-queue?bindingId=${project.repositoryBindingId}&limit=1&after=${firstPage.nextPosition}`); assert.equal(secondPage.hasMore, false); assert.equal(secondPage.candidates[0].id, secondCandidate.id);
  const blocked = await preview(secondCandidate); assert.equal(blocked.blockerCandidateId, firstCandidate.id); assert.equal(blocked.canAdopt, false);
  await api(`/repository-integration-queue/${secondCandidate.id}/adopt`, adoptBody(secondCandidate, ['config.json']), 409); preservedSource();
  const ready = await preview(firstCandidate); assert.equal(ready.state, 'READY'); assert.equal(ready.canAdopt, false); assert.equal(ready.codeBlockAdoption, 'TEXT_BLOCKS_V1');
  assert.equal(ready.canSelect, true); assert.equal(ready.combinationValidation, 'REQUIRED'); assert.equal(ready.validation.status, 'NOT_RUN');
  const firstPath = integrationPath(firstCandidate);
  assert.deepEqual(ready.semanticWarnings.map(item => item.kind), [...sqlWarnings, 'CONFIG_TYPE_CHANGED', 'CONFIG_KEY_REMOVED', ...apiWarnings]);
  assert.equal(ready.semanticCoverage.checkedPairs, reviewFiles.length);
  const migration = await filePreview(firstCandidate, migrationPath, 'CLONE');
  assert.equal(migration.blocks.length, 2);
  const migrationChoice = { ...selectionBody(firstCandidate, [migrationPath]),
    blocks: [{ path: migrationPath, ids: [migration.blocks[0].id] }] };
  const selectedSql = await api(firstPath + '/selection-preview', migrationChoice);
  assert.equal(selectedSql.semanticCoverage.status, 'CHECKED');
  assert.equal(selectedSql.semanticCoverage.checkedPairs, 1);
  assert.deepEqual(selectedSql.semanticWarnings.map(item => item.kind), ['SQL_MIGRATION_REWRITTEN', 'SQL_CONSTRAINT_ADDED']);
  assert.equal(selectedSql.semanticWarnings[1].resource, migrationPath + ' · orders.buyer · FOREIGN_KEY');
  assert.equal(selectedSql.partialFiles[0].afterSha256, digest(partialSql));
  assert.ok(selectedSql.semanticWarnings.every(item => item.afterSha256 === digest(partialSql)));
  assert.notEqual(selectedSql.selectionDigest, ready.selectionDigest);
  await api(firstPath + '/validate', { ...migrationChoice, selectionDigest: ready.selectionDigest }, 409);
  save('partial-migration-preview.json', selectedSql);
  pass('Migration block preview bound only the chosen foreign key and rejected the full-file approval digest');
  const contract = await filePreview(firstCandidate, 'openapi.json', 'CLONE');
  assert.equal(contract.blocks.length, 3);
  const selectedApi = { ...selectionBody(firstCandidate, ['openapi.json']),
    blocks: [{ path: 'openapi.json', ids: [contract.blocks[0].id] }] };
  const limited = await api(firstPath + '/selection-preview', selectedApi);
  const limitedSha = digest(beforeSecond.replace('"maximum": 1000007', '"maximum": 1000006'));
  assert.deepEqual(limited.semanticCoverage, { status: 'CHECKED', checkedPairs: 1, issues: [] });
  assert.deepEqual(limited.semanticWarnings.map(item => item.kind), ['OPENAPI_REQUEST_LIMIT_TIGHTENED']);
  assert.equal(limited.semanticWarnings[0].resource, 'openapi.json · operation:get /products · parameter/query:limit');
  assert.equal(limited.semanticWarnings[0].beforeSha256, digest(beforeSecond));
  assert.equal(limited.semanticWarnings[0].afterSha256, limitedSha);
  assert.equal(limited.partialFiles[0].afterSha256, limitedSha);
  assert.notEqual(limited.selectionDigest, ready.selectionDigest);
  const fullApi = await api(firstPath + '/selection-preview', selectionBody(firstCandidate, ['openapi.json']));
  assert.notEqual(limited.selectionDigest, fullApi.selectionDigest);
  await api(firstPath + '/validate', { ...selectedApi, selectionDigest: fullApi.selectionDigest }, 409);
  save('partial-api-preview.json', { limited, fullApi });
  pass('The selected request limit used projected bytes, excluded response and enum changes and rejected the full API digest');
  await api(`${firstPath}/adopt`, adoptBody(firstCandidate, ['config.json']), 409);
  const unauthorized = await fetch(`${baseUrl}/api/repository-integration-queue?bindingId=${project.repositoryBindingId}`, { signal: AbortSignal.timeout(15000) }); assert.equal(unauthorized.status, 401);
  const invalidSelections = [];
  for (const paths of [null, []]) { invalidSelections.push(await api(`/repository-integration-queue/${firstCandidate.id}/adopt`, adoptBody(firstCandidate, paths), 400)); preservedSource(); }
  assert.deepEqual((await queue(project.repositoryBindingId)).candidates, candidates); save('queue-pagination-and-rejected-selections.json', { firstPage, secondPage, blocked, ready, invalidSelections, sourceAfter: preservedSource() });
  pass('Real persisted positions, queue head, authenticated reads and explicit null/empty selections rejected later or unintended writes');
  phase = 'reject a partial update with a missing prerequisite';
  const reversed = await api(`${firstPath}/selection-preview`, selectionBody(firstCandidate, schemaPaths));
  assert.notEqual(reversed.selectionDigest, ready.selectionDigest);
  assert.deepEqual(reversed.semanticWarnings.map(item => item.kind), [...sqlWarnings, ...apiWarnings]);
  assert.equal(JSON.stringify(reversed.semanticWarnings).includes('private_CLONE'), false);
  const migrations = reversed.semanticWarnings.filter(item => item.path === migrationPath);
  assert.equal(migrations.length, sqlWarnings.length);
  assert.deepEqual(migrations.slice(1).map(item => item.resource), ['legacy', 'orders.note · CHECK', 'orders.buyer · FOREIGN_KEY']
    .map(resource => migrationPath + ' · ' + resource));
  for (const warning of migrations) {
    assert.equal(warning.beforeSha256, digest(beforeSql));
    assert.equal(warning.afterSha256, digest(resultSql('CLONE')));
  }
  const apiChanges = reversed.semanticWarnings.filter(item => item.path === 'openapi.json');
  assert.deepEqual(apiChanges, fullApi.semanticWarnings);
  assert.deepEqual(apiChanges.slice(0, 4).map(item => item.resource), [
    'openapi.json · operation:get /status · parameter/query:filter',
    'openapi.json · operation:get /status · response/200/content/application~1json',
    'openapi.json · operation:get /products · parameter/query:limit',
    'openapi.json · operation:get /products · response/200/content/application~1json'
  ]);
  assert.ok(apiChanges[2].reason.includes('数值上限'));
  assert.ok(apiChanges[3].reason.includes('数组元素数量上限、数组元素唯一性'));
  assert.doesNotMatch(JSON.stringify(apiChanges.map(item => item.reason)), /100000[67]/);
  for (const warning of apiChanges) {
    assert.equal(warning.beforeSha256, digest(beforeSecond));
    assert.equal(warning.afterSha256, digest(resultSecond('CLONE')));
  }
  await api(`${firstPath}/validate`, { ...validationBody(reversed), selectionDigest: ready.selectionDigest }, 409);
  const failedStart = await api(`${firstPath}/validate`, validationBody(reversed));
  const failed = await waitForValidation(firstCandidate, failedStart, 'FAILED');
  await api(`${firstPath}/adopt`, confirmedBody(firstCandidate, failed), 409);
  assert.equal(failed.remainingCalls, ready.validation.remainingCalls);
  preservedSource();
  pass('Missing prerequisite failed the original command in an isolated clone without running a reviewer or changing the source');
  phase = 'production browser archived preview'; await new Promise(done => web.listen(0, '127.0.0.1', done)); const webUrl = `http://127.0.0.1:${web.address().port}`;
  assert.equal((await (await fetch(`${webUrl}/__integration_frozen_build__`)).json()).proof, proof);
  browser = await chromium.launch({ headless: true, ...(process.env.PLAYWRIGHT_CHANNEL ? { channel: process.env.PLAYWRIGHT_CHANNEL } : windows ? { channel: 'msedge' } : {}) });
  page = await browser.newPage({ viewport: { width: 1440, height: 1000 } }); page.on('pageerror', error => pageErrors.push(redact(error.message)));
  page.setDefaultTimeout(125000);
  await page.goto(webUrl); await page.getByRole('button', { name: '连接设置', exact: true }).click(); await page.getByLabel('访问令牌', { exact: true }).fill(token);
  await page.getByRole('button', { name: '连接并验证', exact: true }).click(); await page.getByRole('dialog').waitFor({ state: 'hidden' });
  await page.getByRole('button', { name: '研发任务', exact: true }).click(); await page.getByRole('button', { name: /^真实整合 CLONE/ }).click(); await page.getByRole('button', { name: '仓库整合', exact: true }).click();
  const panel = page.getByRole('region', { name: '仓库整合队列', exact: true }), list = panel.getByRole('region', { name: '整合候选列表', exact: true });
  const firstChoice = list.getByRole('button').filter({ has: page.getByText(firstCandidate.id, { exact: true }) }), secondChoice = list.getByRole('button').filter({ has: page.getByText(secondCandidate.id, { exact: true }) });
  await expect(panel.locator('.checkpoint-choice')).toHaveCount(2);
  for (const width of [1440, 430]) {
    await page.setViewportSize({ width, height: 1100 }); await secondChoice.click(); await expect(panel).toContainText('请先处理前序候选'); await expect(panel.getByRole('button', { name: '采纳选中文件', exact: true })).toBeDisabled();
    await firstChoice.click(); await expect(panel.locator('.integration-paths code')).toHaveText(reviewFiles);
    await expect(panel.getByText('表移除', { exact: true })).toBeVisible();
    await expect(panel.getByText('新增或修改约束', { exact: true })).toHaveCount(2);
    await expect(panel).toContainText(migrationPath + ' · orders.buyer · FOREIGN_KEY');
    await expect(panel.getByText('枚举取值变化', { exact: true })).toBeVisible();
    await expect(panel.getByText('请求约束收紧', { exact: true })).toBeVisible();
    await expect(panel.getByText('响应取值范围变化', { exact: true })).toBeVisible();
    await expect(panel.getByText('请求边界收紧', { exact: true })).toBeVisible();
    await expect(panel.getByText('响应边界放宽', { exact: true })).toBeVisible();
    const warnings = panel.getByRole('alert').filter({ hasText: '跨文件语义预警' });
    await expect(warnings).toContainText('数组元素数量上限、数组元素唯一性');
    await expect(panel.getByRole('alert').filter({ hasText: '组合版本存在未通过的必要检查' })).toBeVisible();
    await panel.getByRole('button', { name: '查看内容 · config.json', exact: true }).click(); const content = panel.getByRole('region', { name: '候选文件内容', exact: true });
    await expect(content.getByRole('checkbox')).toHaveCount(2);
    await expect(content.locator('.integration-file-grid pre')).toHaveCount(2); assert.equal(await content.getByRole('region', { name: '任务开始时', exact: true }).locator('pre').textContent(), beforeApp);
    assert.equal(await content.getByRole('region', { name: '任务完成后', exact: true }).locator('pre').textContent(), resultApp('CLONE')); assert.equal(await content.locator('script,img').count(), 0);
    assert.equal(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth), true); await page.screenshot({ path: join(evidence, `integration-production-preview-${width}.png`), fullPage: true, animations: 'disabled' });
  }
  preservedSource(); pass('Frozen production Web displayed actual Jar queue blocking and literal archived before/after file bytes at 1440 and 430 pixels');
  phase = 'production browser partial validation and adoption';
  const files = panel.locator('.integration-paths input');
  await expect(files.nth(1)).toBeChecked(); await expect(files.nth(2)).toBeChecked(); await expect(files.first()).not.toBeChecked();
  const apiOnlyResponse = page.waitForResponse(response => response.url().endsWith(firstPath + '/selection-preview'));
  await files.nth(1).uncheck();
  const apiOnly = await (await apiOnlyResponse).json();
  assert.deepEqual(apiOnly.semanticWarnings, apiChanges);
  await expect(panel.getByText('表移除', { exact: true })).toHaveCount(0);
  await files.nth(2).uncheck();
  const previewResponse = page.waitForResponse(response => response.url().endsWith(`${firstPath}/selection-preview`));
  await files.first().check();
  const whole = await (await previewResponse).json();
  assert.deepEqual(whole.semanticWarnings.map(item => item.kind), ['CONFIG_TYPE_CHANGED', 'CONFIG_KEY_REMOVED']);
  const archived = await filePreview(firstCandidate, 'config.json', 'CLONE');
  assert.equal(archived.blockStatus, 'AVAILABLE');
  assert.equal(archived.blocks.length, 2);
  const blocks = [{ path: 'config.json', ids: [archived.blocks[0].id] }];
  const blockResponse = page.waitForResponse(response => response.url().endsWith(firstPath + '/selection-preview'));
  await panel.getByRole('checkbox', { name: '代码块 2 · 原第 4 行' }).uncheck();
  const selected = await (await blockResponse).json();
  assert.deepEqual(selected.selectedBlocks, blocks);
  assert.equal(selected.partialFiles[0].afterSha256, digest(partialApp));
  assert.deepEqual(selected.semanticWarnings.map(item => item.kind), ['CONFIG_TYPE_CHANGED']);
  assert.equal(selected.semanticWarnings[0].afterSha256, digest(partialApp));
  await expect(panel.getByText('配置类型变化', { exact: true })).toBeVisible();
  await expect(panel.getByText('配置项移除', { exact: true })).toHaveCount(0);
  assert.notEqual(selected.selectionDigest, whole.selectionDigest);
  assert.deepEqual(selected.selectedPaths, ['config.json']); assert.equal(selected.canAdopt, false);
  assert.notEqual(selected.selectionDigest, reversed.selectionDigest);
  const confirmation = panel.getByRole('checkbox', { name: /确认将所选 1 个代码块采纳到原项目/ });
  await expect(confirmation).not.toBeChecked(); await expect(confirmation).toBeDisabled();
  const validationResponse = page.waitForResponse(response => response.url().endsWith(`${firstPath}/validate`));
  await panel.getByRole('button', { name: '验证所选组合并独立复审' }).click();
  const validationStart = await (await validationResponse).json();
  assert.equal(validationStart.selectionDigest, selected.selectionDigest);
  assert.equal((await api(`${firstPath}/validate`, validationBody(selected))).taskId, validationStart.taskId);
  const approved = await waitForValidation(firstCandidate, validationStart, 'APPROVED');
  await expect(panel).toContainText('验证与独立复审通过', { timeout: 30000 });
  await expect(confirmation).toBeEnabled();
  assert.equal(approved.remainingCalls, ready.validation.remainingCalls - reviewCalls);
  assert.equal((await api(`${firstPath}/validate`, validationBody(selected))).taskId, approved.taskId);
  await api(`${firstPath}/adopt`, confirmedBody(firstCandidate, { ...approved, selectedBlocks: [] }), 409);
  await api(`${firstPath}/adopt`, { ...confirmedBody(firstCandidate, approved), validationTaskId: failed.taskId }, 409);
  preservedSource();
  await confirmation.check();
  const adoptionResponse = page.waitForResponse(response => response.url().endsWith(`${firstPath}/adopt`) && response.request().method() === 'POST', { timeout: 305000 });
  await panel.getByRole('button', { name: '采纳所选改动', exact: true }).click(); const actualResponse = await adoptionResponse; assert.equal(actualResponse.status(), 200);
  assert.deepEqual(actualResponse.request().postDataJSON(), confirmedBody(firstCandidate, approved)); const blockResult = await actualResponse.json();
  assert.equal(blockResult.state, 'PARTIALLY_ADOPTED');
  checkAdoptedVersion(blockResult, approved);
  assert.deepEqual(blockResult.selectedBlocks, blocks);
  assert.deepEqual(blockResult.candidate.adoptedPaths, []);
  assert.deepEqual(blockResult.candidate.remainingPaths, reviewFiles);
  await expect(firstChoice).toContainText('部分采纳');
  assert.equal(readFileSync(join(source, 'config.json'), 'utf8'), partialApp);
  const intermediate = preservedSource(['config.json']);
  const remainingApp = await api(firstPath + '/files?path=config.json');
  assert.equal(remainingApp.before.text, partialApp);
  assert.equal(remainingApp.after.text, resultApp('CLONE'));
  assert.equal(remainingApp.blockStatus, 'SINGLE_BLOCK');
  const next = blockResult.candidate;
  const appSelection = await api(firstPath + '/selection-preview', selectionBody(next, ['config.json']));
  assert.equal(appSelection.validation.status, 'NOT_RUN');
  assert.deepEqual(appSelection.semanticWarnings.map(item => item.kind), ['CONFIG_KEY_REMOVED']);
  assert.notEqual(appSelection.selectionDigest, whole.selectionDigest);
  await api(firstPath + '/adopt', confirmedBody(next, approved), 409);
  const appStart = await api(firstPath + '/validate', validationBody(appSelection));
  const appApproval = await waitForValidation(next, appStart, 'APPROVED');
  assert.equal(appApproval.remainingCalls, approved.remainingCalls - reviewCalls);
  assert.deepEqual(treeFacts(source), intermediate);
  const partial = await api(firstPath + '/adopt', confirmedBody(next, appApproval));
  assert.equal(partial.state, 'PARTIALLY_ADOPTED');
  checkAdoptedVersion(partial, appApproval);
  save('block-adoption.json', { blockResult, remainingApp, intermediate, appApproval });
  pass('Browser selected one block, independent review read its exact bytes and a new verification approved the remaining block');
  await expect(firstChoice).toContainText('部分采纳'); assert.equal(readFileSync(join(source, 'config.json'), 'utf8'), resultApp('CLONE')); assert.equal(readFileSync(join(source, 'openapi.json'), 'utf8'), beforeSecond);
  const sourcePartial = preservedSource(['config.json']); assert.deepEqual(partial.candidate.adoptedPaths, ['config.json']); assert.deepEqual(partial.candidate.remainingPaths, schemaPaths);
  assert.equal(readFileSync(join(source, migrationPath), 'utf8'), beforeSql);
  await firstChoice.click(); await expect(panel).toContainText('此前已采纳 1 个文件'); await expect(panel.locator('.integration-paths code')).toHaveText(schemaPaths);
  await panel.getByRole('button', { name: '查看内容 · openapi.json', exact: true }).click(); await expect(panel.getByRole('region', { name: '候选文件内容', exact: true }).locator('pre').last()).toHaveText(resultSecond('CLONE'));
  for (const width of [1440, 430]) { await page.setViewportSize({ width, height: 1100 }); assert.equal(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth), true); await page.screenshot({ path: join(evidence, `integration-production-partial-${width}.png`), fullPage: true, animations: 'disabled' }); }
  save('actual-browser-partial-adoption.json', { response: partial, sourceBefore, sourcePartial, rawIndexPreserved: true, stagedPatchPreserved: true });
  pass('Actual browser partial adoption wrote only config.json and preserved raw index, staged content, HEAD, branch, refs, config, openapi.json and user note');
  phase = 'remaining adoption and stale successor'; const remaining = await preview(partial.candidate); assert.equal(remaining.canAdopt, false); assert.equal(remaining.blockerCandidateId, '');
  assert.equal(remaining.validation.status, 'NOT_RUN'); assert.deepEqual(remaining.selectedPaths, schemaPaths);
  assert.deepEqual(remaining.semanticWarnings, reversed.semanticWarnings);
  assert.notEqual(remaining.selectionDigest, reversed.selectionDigest);
  assert.equal(remaining.currentTarget.source.version, appApproval.version);
  await api(`${firstPath}/adopt`, confirmedBody(remaining.candidate, failed), 409);
  const secondStart = await api(`${firstPath}/validate`, validationBody(remaining));
  const finalApproval = await waitForValidation(remaining.candidate, secondStart, 'APPROVED');
  assert.equal(finalApproval.remainingCalls, appApproval.remainingCalls - reviewCalls);
  assert.notEqual(finalApproval.version, appApproval.version);
  assert.deepEqual(treeFacts(source), sourcePartial);
  const adopted = await api(`${firstPath}/adopt`, confirmedBody(remaining.candidate, finalApproval)); assert.equal(adopted.state, 'ADOPTED');
  checkAdoptedVersion(adopted, finalApproval);
  const originalTask = await api(`/tasks/${firstCandidate.taskId}`);
  assert.equal(originalTask.budget.usedCalls, completed[0].task.budget.usedCalls + 3 * reviewCalls);
  for (const key of ['version', 'verification', 'review', 'evidence']) assert.deepEqual(originalTask[key], completed[0].task[key]);
  assert.equal(readFileSync(join(source, 'config.json'), 'utf8'), resultApp('CLONE')); assert.equal(readFileSync(join(source, 'openapi.json'), 'utf8'), resultSecond('CLONE'));
  assert.equal(readFileSync(join(source, migrationPath), 'utf8'), resultSql('CLONE'));
  const sourceAdopted = preservedSource(reviewFiles);
  const stale = await preview(secondCandidate); assert.equal(stale.state, 'STALE'); assert.equal(stale.canAdopt, false); assert.ok(stale.conflicts.length); assert.equal(stale.blockerCandidateId, '');
  await api(`/repository-integration-queue/${secondCandidate.id}/adopt`, adoptBody(secondCandidate, ['config.json']), 409); assert.deepEqual(treeFacts(source), sourceAdopted);
  await panel.getByRole('button', { name: '刷新队列', exact: true }).click(); await expect(firstChoice).toContainText('已采纳'); await expect(secondChoice).toContainText('已过期'); await secondChoice.click();
  await expect(panel.getByRole('button', { name: '采纳选中文件', exact: true })).toBeDisabled();
  for (const width of [1440, 430]) { await page.setViewportSize({ width, height: 1100 }); assert.equal(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth), true); await page.screenshot({ path: join(evidence, `integration-production-stale-${width}.png`), fullPage: true, animations: 'disabled' }); }
  const frozenFilesAfterSourceWrite = await filePreview(secondCandidate, 'config.json', 'WORKTREE'); save('actual-adoption-and-stale-successor.json', { adopted, stale, sourceAdopted, archivedPreviewAfterTargetWrite: frozenFilesAfterSourceWrite });
  const browserPath = `/service/api${firstPath}`;
  assert.deepEqual(browserMutations.filter(value => value.path.includes('/repository-integration-queue/')).map(value => ({ path: value.path, body: value.body, status: value.status })), [
    { path: browserPath + '/selection-preview', body: selectionBody(firstCandidate, ['openapi.json']), status: 200 },
    { path: `${browserPath}/selection-preview`, body: selectionBody(firstCandidate, ['config.json']), status: 200 },
    { path: browserPath + '/selection-preview', body: { ...selectionBody(firstCandidate, ['config.json']), blocks }, status: 200 },
    { path: `${browserPath}/validate`, body: validationBody(selected), status: 200 },
    { path: `${browserPath}/adopt`, body: confirmedBody(firstCandidate, approved), status: 200 }
  ]);
  pass('Migration and API adoption required a fresh review of the matching configuration and persistently rejected the stale successor');
  const queueBeforeRestart = await queue(project.repositoryBindingId); const callsBeforeRestart = calls.length;
  await archive(completed[0].task.id, 'CLONE-before-restart-delivery', adopted.candidate); await archive(completed[1].task.id, 'WORKTREE-before-restart-delivery', stale.candidate);
  assert.deepEqual(pageErrors, []); assert.deepEqual(modelErrors, []); assert.equal(served.get('/theme-init.js'), digest(readFileSync(join(webDist, 'theme-init.js')))); await browser.close(); browser = undefined;
  phase = 'normal shutdown and ordinary Jar persistence restart'; await stopCore(firstCore); const secondCore = await startCore();
  const queueAfterRestart = await queue(project.repositoryBindingId); assert.deepEqual(queueAfterRestart, queueBeforeRestart); assert.equal(calls.length, callsBeforeRestart); assert.deepEqual(treeFacts(source), sourceAdopted);
  const reopened = await preview(stale.candidate); assert.equal(reopened.state, 'STALE'); assert.equal(reopened.canAdopt, false); assert.equal(reopened.candidate.id, secondCandidate.id);
  await api(`/repository-integration-queue/${secondCandidate.id}/adopt`, adoptBody(secondCandidate, ['config.json']), 409); assert.deepEqual(treeFacts(source), sourceAdopted);
  await archive(completed[0].task.id, 'CLONE-after-restart-delivery', adopted.candidate); await archive(completed[1].task.id, 'WORKTREE-after-restart-delivery', stale.candidate);
  save('ordinary-restart-persistence.json', { before: queueBeforeRestart, after: queueAfterRestart, callsBeforeRestart, callsAfterRestart: calls.length, sourceAfter: treeFacts(source), stalePreview: reopened });
  pass('Ordinary Jar restart retained original positions, adopted/stale candidates and attempts without replay; full ZIPs preserved integrations and referenced checkpoint blobs');
  phase = 'final original identity shutdown and frozen hash verification'; await stopCore(secondCore);
  assert.equal(digest(readFileSync(originalJar)), jarSha256); assert.equal(digest(readFileSync(jar)), jarSha256); assert.equal(digest(readFileSync(fileURLToPath(import.meta.url))), scriptSha256);
  for (const entry of sources) { assert.equal(digest(readFileSync(join(root, entry.file))), entry.sha256, `Production source changed: ${entry.file}`); assert.equal(digest(readFileSync(join(frozen, 'sources', entry.file))), entry.sha256); }
  for (const entry of webFiles) { assert.equal(digest(readFileSync(join(root, 'web/dist', entry.path))), entry.sha256); assert.equal(digest(readFileSync(join(webDist, entry.path))), entry.sha256); }
  pass('Both original cores, Workers and all exported original PID/birth identities stopped normally; frozen production sources, Jar and Web hashes stayed unchanged');
  report = { recordedAt: new Date().toISOString(), platform: process.platform, version, status: 'passed', checks, directory, evidenceDirectory: evidence, jarSha256, scriptSha256,
    sources, sourcesUnchanged: true, webFiles, assetsUnchanged: true, frozenBuildServed: true, serverOwnedByRunner: true, reusedServer: false, browserVersion: modules('@playwright/test/package.json').version,
    modelCalls: calls.length, modelErrors, pageErrors, taskIds: completed.map(value => value.task.id), candidateIds: candidates.map(value => value.id), originalProcessIdentities: identities.size,
    productionEntry: 'JarLauncher', fixture: 'ACTUAL_FINAL_JAR_ORIGINAL_INDEPENDENT_WORKER_REAL_DIRTY_GIT_CLONE_WORKTREE_AND_PRODUCTION_WEB',
    modelScope: 'DETERMINISTIC_LOCAL_TOOL_AND_IDENTITY_PROTOCOL_ONLY; NOT_PROVIDER_QUALITY_CERTIFICATION', combinationVerification: 'FAILED_REVERSE_ORDER_AND_THREE_DISTINCT_APPROVED_COMBINATIONS_WITH_MATCHING_WRITE_RECEIPTS',
    absentDescendantsWithoutBirth: exitedWithoutBirth.size,
    processCoverage: 'ORIGINAL_CORES_WORKERS_AND_EXPORTED_TASK_OBSERVATIONS; MISSING_CHILD_BIRTH_REQUIRES_ABSENCE_AT_EXPORT_AND_SHUTDOWN; CORE_PREVIEW_GIT_PROCESSES_NOT_PERSISTED_IN_WORKER_LEDGER' };
} catch (error) {
  report = { recordedAt: new Date().toISOString(), platform: process.platform, version, status: 'failed', phase, error: redact(error.message), stack: redact(error.stack || ''),
    checks, directory, evidenceDirectory: evidence, jarSha256, scriptSha256, sources, webFiles, modelErrors, pageErrors, modelCalls: calls.length, originalProcessIdentities: [...identities.values()] };
  if (page && !page.isClosed()) try { await page.screenshot({ path: join(evidence, 'failure-before-cleanup.png'), fullPage: true, mask: [page.getByLabel('访问令牌', { exact: true })] }); } catch (screenshotError) { report.screenshotError = redact(screenshotError.message); }
  save('failure-before-cleanup.json', { ...report, latestTaskFacts: [...latestFacts.values()], apiCalls, browserMutations, calls });
  process.exitCode = 1; console.error(`FAIL ${phase}: ${redact(error.message)}; original evidence ${evidence}`);
} finally {
  try { await browser?.close(); } catch (error) { save('browser-cleanup-error.json', { error: redact(error.message) }); }
  if (report?.status === 'failed' && identities.size && existsSync(join(evidence, 'fixture.json'))) {
    try {
      if (currentCore?.baseUrl && currentCore.child.exitCode === null && currentCore.child.signalCode === null) {
        try { await api('/shutdown', {}); await until('Owned failed-fixture normal shutdown', () => currentCore.child.exitCode !== null || currentCore.child.signalCode !== null, 30000); }
        catch (error) { save('owned-failure-normal-shutdown-error.json', { error: redact(error.message) }); }
      }
      const stopped = inspectIdentities('owned-failure-cleanup', 'stop-all'); assert.ok(stopped.every(value => value.originalStopped));
    }
    catch (error) { report.cleanupError = redact(error.message); process.exitCode = 1; }
  }
  for (const core of cores) writeFileSync(join(evidence, `core-${core.number}.log`), redact(core.logs), { flag: 'wx' });
  save('model-calls.json', calls); save('api-calls.json', apiCalls); save('browser-mutations.json', browserMutations); save('production-served-files.json', [...served].map(([path, sha256]) => ({ path, sha256 }))); save('result.json', report);
  model.closeAllConnections(); web.closeAllConnections(); await Promise.all([new Promise(done => model.close(done)), new Promise(done => web.close(done))]);
  if (process.env.WORKBENCH_PRESERVE_QA !== '1') {
    mkdirSync(join(root, 'docs/qa'), { recursive: true }); const latest = join(root, `docs/qa/repository-integration-${process.platform}.json`);
    if (existsSync(latest)) copyFileSync(latest, join(evidence, 'previous-qa-report.json')); writeFileSync(latest, JSON.stringify(report, null, 2) + '\n');
  }
  console.log(JSON.stringify({ status: report.status, checks: checks.length, directory, evidenceDirectory: evidence }));
}
