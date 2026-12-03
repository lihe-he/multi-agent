import assert from 'node:assert/strict';
import { spawn, spawnSync } from 'node:child_process';
import { randomBytes } from 'node:crypto';
import { appendFileSync, mkdirSync, mkdtempSync, readFileSync, realpathSync, writeFileSync } from 'node:fs';
import net from 'node:net';
import { dirname, join, relative, resolve, sep } from 'node:path';
import { performance } from 'node:perf_hooks';
import { fileURLToPath } from 'node:url';
import { javaHome } from './java-runtime.mjs';
import { retrievalChildEnvironment } from './retrieval-quality-environment.mjs';
import { scoreQualityCase, sha256, summarizeQuality } from './retrieval-quality-metrics.mjs';

const flags = process.argv.slice(2);
assert.ok(flags.length === 0 || flags.length === 1 && /^--rounds=(1|3)$/.test(flags[0]), 'Only --rounds=1 (development) or --rounds=3 is supported');
const rounds = flags.length ? Number(flags[0].split('=')[1]) : 3;
const root = realpathSync.native(resolve(dirname(fileURLToPath(import.meta.url)), '..'));
const runtime = join(root, '.runtime'); mkdirSync(runtime, { recursive: true });
const output = realpathSync.native(mkdtempSync(join(runtime, 'retrieval-quality-')));
const driverFiles = ['tools/retrieval-quality.mjs', 'tools/retrieval-quality-metrics.mjs', 'tools/retrieval-quality-environment.mjs', 'tools/retrieval-quality.test.mjs', 'tools/java-runtime.mjs', 'tools/fixtures/retrieval-quality-v1.json'];
const version = JSON.parse(readFileSync(join(root, 'package.json'), 'utf8')).version;
const jar = join(root, 'core/target', `agent-workbench-core-${version}.jar`);
const fixtureBytes = readFileSync(join(root, 'tools/fixtures/retrieval-quality-v1.json'));
const fixture = JSON.parse(fixtureBytes);
const fingerprint = path => { const bytes = readFileSync(path); return { path: relative(root, path).split(sep).join('/'), bytes: bytes.length, sha256: sha256(bytes) }; };
const inputs = [fingerprint(jar), ...driverFiles.map(path => fingerprint(join(root, path)))];
const save = (directory, name, value) => writeFileSync(join(directory, name), JSON.stringify(value, null, 2) + '\n', { flag: 'wx' });
const now = () => new Date().toISOString();
const wait = milliseconds => new Promise(resolveWait => setTimeout(resolveWait, milliseconds));
const waitWithin = async (promise, milliseconds) => {
  let timer;
  try { await Promise.race([promise, new Promise(resolveWait => { timer = setTimeout(resolveWait, milliseconds); })]); }
  finally { clearTimeout(timer); }
};
const result = { schemaVersion: 1, evaluation: fixture.id, version, status: 'FAILED', startedAt: now(), output,
  developmentRun: rounds === 1, plannedRounds: rounds, plannedQualityQueries: fixture.qualityCases.length * rounds,
  inputs, corpusVersion: fixture.corpusVersion, goldVersion: fixture.goldVersion,
  corpusSha256: sha256(JSON.stringify({ requirements: fixture.requirements, files: fixture.files, memories: fixture.memories, sessions: fixture.sessions, controls: fixture.controls })),
  goldSha256: sha256(JSON.stringify(fixture.qualityCases)),
  cacheProtocol: 'REBUILT_DATASET; EACH_ROUND_HAS_A_FRESH_CORE_AND_DATABASE; OS_PAGE_CACHE_NOT_RESET; NOT_A_COLD_OR_HOT_CACHE_EXPERIMENT',
  unassessed: ['ROOT_STAGE_SOURCE', 'SEMANTIC_RETRIEVAL', 'MODEL_REASONING_OR_ADOPTION', '144_PAIRED_MODEL_RUNS', 'FULL_T31_OR_M1_ACCEPTANCE', 'COLD_VERSUS_HOT_CACHE'],
  modelCalls: { tasksCreated: 0, taskApprovals: 0, routesConfigured: 0, scope: 'NO_MODEL_API_IS_INVOKED_BY_THIS_DRIVER; ISOLATED_DATABASE_HAS_NO_TASKS' }, rounds: [] };
for (const path of driverFiles) writeFileSync(join(output, path.split('/').at(-1)), readFileSync(join(root, path)), { flag: 'wx' });
save(output, 'inputs.json', result);

async function availablePort() {
  return await new Promise((resolvePort, reject) => {
    const server = net.createServer(); server.once('error', reject);
    server.listen(0, '127.0.0.1', () => { const port = server.address().port; server.close(error => error ? reject(error) : resolvePort(port)); });
  });
}

function command(command, args, env, directory) {
  const observed = spawnSync(command, args, { cwd: directory, env, shell: false, windowsHide: true, encoding: 'utf8', timeout: 20_000 });
  assert.equal(observed.error, undefined, 'Fixture command failed to launch');
  assert.equal(observed.status, 0, `Fixture command failed: ${command}`);
  return observed.stdout.trim();
}

function requireCapabilities(query) {
  const actual = Object.fromEntries((query.capabilities?.items ?? []).map(item => [item.name, item.state]));
  assert.deepEqual(actual, { KEYWORD: 'AVAILABLE', SEMANTIC: 'NOT_CONFIGURED', SYMBOL: 'ACTOR_UNSUPPORTED' });
  assert.equal(query.subject?.kind, 'PROJECT_USER'); assert.ok(query.taskId === null || query.taskId === '', 'Project query cannot carry task authority');
}

async function executeRound(number) {
  const directory = join(output, `round-${number}`); mkdirSync(directory); mkdirSync(join(directory, 'requests'));
  const data = join(directory, 'data'), projectDirectory = join(directory, 'project'); mkdirSync(projectDirectory);
  const emptyGit = join(directory, 'git-empty'), gitConfig = join(directory, 'gitconfig');
  const token = randomBytes(32).toString('hex'), port = await availablePort();
  const env = retrievalChildEnvironment(process.env, data, port, token, { configPath: gitConfig, hooksPath: emptyGit });
  const round = { number, directory, status: 'FAILED', startedAt: now(), quality: [], controls: [], failures: [], apiRequests: 0, qualityQueryAttempts: 0, controlQueryAttempts: 0 };
  round.plannedQualityCases = fixture.qualityCases.map(scenario => ({ id: scenario.id, criticalEvidenceCount: scenario.criticalEvidence.length, execution: 'NOT_EXECUTED' }));
  result.rounds.push(round);
  const cleanText = value => String(value).replaceAll(token, '[REMOVED_LOCAL_TOKEN]');
  const safeSave = (name, value) => {
    const serialized = JSON.stringify(value, null, 2);
    assert.ok(!serialized.includes(token), 'Local token must never be persisted');
    writeFileSync(join(directory, name), serialized + '\n', { flag: 'wx' });
  };
  const api = async (path, body, { method = body === undefined ? 'GET' : 'POST', expected = 200, authorization = true } = {}) => {
    const serial = String(++round.apiRequests).padStart(4, '0'), started = performance.now();
    const observation = { sequence: round.apiRequests, method, path, ...(body === undefined ? {} : { body }), expected, startedAt: now(), authorization: authorization ? 'LOCAL_OWNER' : 'ABSENT' };
    try {
      const response = await fetch(`http://127.0.0.1:${port}/api${path}`, { method,
        headers: { ...(authorization ? { Authorization: `Bearer ${token}` } : {}), ...(body === undefined ? {} : { 'Content-Type': 'application/json' }) },
        ...(body === undefined ? {} : { body: JSON.stringify(body) }), signal: AbortSignal.timeout(25_000) });
      const raw = await response.text();
      observation.status = response.status; observation.elapsedMillis = performance.now() - started;
      writeFileSync(join(directory, 'requests', `${serial}-response.json`), cleanText(raw), { flag: 'wx' });
      assert.ok(!raw.includes(token), 'Response unexpectedly contained local token');
      const value = JSON.parse(raw);
      assert.ok((Array.isArray(expected) ? expected : [expected]).includes(response.status), `${method} ${path}: unexpected HTTP ${response.status}`);
      return value;
    } catch (error) {
      observation.failure = { name: error.name, message: cleanText(error.message) }; throw error;
    } finally { safeSave(`requests/${serial}-request.json`, observation); }
  };
  const control = async (id, work) => {
    const started = performance.now();
    try { const facts = await work(); round.controls.push({ id, status: 'PASS', elapsedMillis: performance.now() - started, facts }); }
    catch (error) { round.controls.push({ id, status: 'FAIL', elapsedMillis: performance.now() - started, failure: { name: error.name, message: cleanText(error.message) } }); throw error; }
  };
  let child, closed, exitObservation, closeObservation, childError;
  const coreLog = join(directory, 'core.log'); writeFileSync(coreLog, '', { flag: 'wx' });
  try {
    mkdirSync(emptyGit); writeFileSync(gitConfig, '', { flag: 'wx' });
    const java = join(javaHome(root), 'bin', process.platform === 'win32' ? 'java.exe' : 'java');
    round.environment = { platform: process.platform, architecture: process.arch, node: process.version, git: command('git', ['--version'], env, root), sanitized: true,
      gitConfiguration: { globalAndSystem: gitConfig, attributesFile: gitConfig, excludesFile: gitConfig, hooksPath: emptyGit, parentGitEnvironmentInherited: false } };
    const versionProbe = spawnSync(java, ['-version'], { env, windowsHide: true, encoding: 'utf8', timeout: 10_000 });
    round.environment.java = `${versionProbe.stdout ?? ''}${versionProbe.stderr ?? ''}`.trim();
    for (const file of fixture.files) { const path = join(projectDirectory, file.path); mkdirSync(dirname(path), { recursive: true }); writeFileSync(path, file.content, { flag: 'wx' }); }
    const pagination = fixture.controls.pagination;
    const pageContent = Array.from({ length: pagination.lines }, (_, index) => `${pagination.marker} ${String(index + 1).padStart(3, '0')}`).join('\n') + '\n';
    writeFileSync(join(projectDirectory, pagination.path), pageContent, { flag: 'wx' });
    const gitEnv = { ...env, GIT_AUTHOR_DATE: fixture.codeTimestamp, GIT_COMMITTER_DATE: fixture.codeTimestamp };
    const git = args => command('git', ['-c', `core.attributesFile=${gitConfig}`, '-c', `core.excludesFile=${gitConfig}`, '-c', `core.hooksPath=${emptyGit}`, ...args], gitEnv, projectDirectory);
    git(['init', `--template=${emptyGit}`, '--object-format=sha1', '--initial-branch=main']);
    git(['config', 'user.name', 'Retrieval quality fixture']); git(['config', 'user.email', 'retrieval-quality@example.invalid']);
    git(['config', 'core.autocrlf', 'false']); git(['config', 'core.fileMode', 'false']);
    git(['add', '.']); git(['-c', 'commit.gpgsign=false', 'commit', '-m', 'Fixed retrieval quality corpus v1']);
    round.codeHead = git(['rev-parse', 'HEAD']); round.codeTimestamp = fixture.codeTimestamp;
    if (result.rounds.length > 1) assert.equal(round.codeHead, result.rounds[0].codeHead, 'Rebuilt rounds must use identical fixed code commits');
    const fileManifest = fixture.files.map(file => ({ id: file.id, path: file.path, bytes: Buffer.byteLength(file.content), sha256: sha256(file.content) }));
    fileManifest.push({ id: pagination.sourceId, path: pagination.path, bytes: Buffer.byteLength(pageContent), sha256: sha256(pageContent) });
    const trackedPaths = git(['ls-files', '-z']).split('\0').filter(Boolean).sort();
    assert.deepEqual(trackedPaths, fileManifest.map(file => file.path).sort(), 'Fixed code commit must track every corpus file and no other files');
    round.trackedCorpusPaths = trackedPaths;
    safeSave('corpus-files.json', { codeHead: round.codeHead, codeTimestamp: fixture.codeTimestamp, files: fileManifest, requirements: fixture.requirements, mutationsDefinedByFixture: fixture.controls });
    const args = ['-Dfile.encoding=UTF-8', '-Djdk.virtualThreadScheduler.parallelism=2', '-Djdk.virtualThreadScheduler.maxPoolSize=2', `-Djdk.net.unixdomain.tmpdir=${relative(root, directory)}`, '-jar', jar,
      '--spring.config.location=classpath:/application.properties', `--server.port=${port}`, `--workbench.data-dir=${data}`];
    child = spawn(java, args, { cwd: root, env, shell: false, windowsHide: true, stdio: ['ignore', 'pipe', 'pipe'] });
    closed = new Promise(resolveClosed => child.once('close', (code, signal) => { closeObservation = { code, signal, observedAt: now() }; resolveClosed(); }));
    child.once('exit', (code, signal) => { exitObservation = { code, signal, observedAt: now() }; });
    child.once('error', error => { childError = { name: error.name, code: error.code ?? null, message: cleanText(error.message) }; });
    for (const stream of [child.stdout, child.stderr]) {
      let pending = '';
      stream.setEncoding('utf8');
      stream.on('data', text => {
        const safe = cleanText(pending + text), boundary = Math.max(0, safe.length - token.length + 1);
        appendFileSync(coreLog, safe.slice(0, boundary)); pending = safe.slice(boundary);
      });
      stream.on('end', () => { appendFileSync(coreLog, cleanText(pending)); pending = ''; });
    }
    round.corePid = child.pid;
    let health;
    for (let attempt = 0; attempt < 150; attempt++) {
      if (childError || child.exitCode !== null) throw new Error('Isolated core exited before readiness');
      try { const response = await fetch(`http://127.0.0.1:${port}/api/health`, { headers: { Authorization: `Bearer ${token}` }, signal: AbortSignal.timeout(500) }); if (response.ok) { health = await response.json(); break; } } catch { }
      await wait(200);
    }
    assert.ok(health, 'Isolated core readiness timeout'); assert.equal(health.version, version); assert.equal(health.corePid, child.pid); assert.equal(health.status, 'UP');
    round.health = health;
    const initialState = await api('/state'); assert.equal(initialState.tasks.length, 0); assert.equal(initialState.system.activeModels, 0);
    const project = await api('/projects', { name: 'Fixed retrieval quality corpus', path: projectDirectory });
    const oracle = fixture.files.map(file => ({ ...file, sourceKind: 'PROJECT_FILES', projectId: project.id }));
    oracle.push({ id: pagination.sourceId, path: pagination.path, content: pageContent, sourceKind: 'PROJECT_FILES', projectId: project.id });
    const memoryById = new Map(), sessionById = new Map();
    for (const memory of fixture.memories) {
      let actual = await api('/memories', { projectId: project.id, kind: memory.kind, content: memory.content, source: memory.source });
      if (memory.status !== 'ACTIVE') actual = await api(`/memories/${actual.id}`, { status: memory.status }, { method: 'PATCH' });
      memoryById.set(memory.id, actual);
      oracle.push({ ...memory, sourceKind: 'PROJECT_MEMORY', projectId: project.id, memoryId: actual.id, memoryVersion: actual.version });
    }
    for (const session of fixture.sessions) {
      const actual = await api(`/projects/${project.id}/sessions`, { title: session.title }); sessionById.set(session.id, actual);
      for (const note of session.notes) {
        const message = await api(`/projects/${project.id}/sessions/${actual.id}/messages`, { requestId: note.id, content: note.content });
        oracle.push({ ...note, sourceKind: 'SESSION_MESSAGES', projectId: project.id, sessionId: actual.id, sessionVersion: actual.version, messageId: message.id });
      }
    }
    safeSave('oracle-mapping.json', { projectId: project.id, sources: oracle, note: 'Logical gold is fixed in fixture; API identities come from creation responses, never query candidates.' });
    const queryBase = `/projects/${project.id}/queries`;
    const runQuery = async (scenario, role = 'CONTROL') => {
      const started = performance.now();
      if (role === 'QUALITY') round.qualityQueryAttempts++; else round.controlQueryAttempts++;
      const body = { requestId: `round-${number}-${role.toLowerCase()}-${scenario.id}`, condition: { kind: 'KEYWORD_V1', query: scenario.query, sourceKinds: scenario.sourceKinds, limit: scenario.limit } };
      const first = await api(queryBase, body), candidates = [...first.page.candidates]; let page = first.page, pages = 1;
      requireCapabilities(first.query); assert.equal(first.query.projectId, project.id);
      assert.deepEqual([...first.query.condition.sourceKinds].sort(), [...scenario.sourceKinds].sort()); assert.equal(first.query.condition.query, scenario.query);
      assert.equal(first.query.condition.kind, 'KEYWORD_V1'); assert.equal(first.query.condition.limit, scenario.limit);
      assert.equal(page.queryId, first.query.id); assert.equal(page.cursor, candidates.at(-1)?.ordinal ?? 0);
      while (page.hasMore) {
        assert.ok(pages < 10 && page.candidates.length > 0, 'Invalid or unbounded candidate pagination');
        const next = await api(`${queryBase}/${first.query.id}/candidates?afterOrdinal=${page.cursor}&limit=100`);
        assert.equal(next.query.id, first.query.id); assert.deepEqual(next.query.condition, first.query.condition);
        assert.equal(next.page.queryId, first.query.id); assert.ok(next.page.cursor > page.cursor);
        assert.equal(next.page.cursor, next.page.candidates.at(-1)?.ordinal ?? page.cursor);
        candidates.push(...next.page.candidates); page = next.page; pages++;
      }
      assert.deepEqual(candidates.map(row => row.ordinal), Array.from({ length: candidates.length }, (_, index) => index + 1));
      assert.equal(candidates.length, first.query.coverage.query.returnedCount);
      return { query: first.query, candidates, pages, request: body, httpAndPaginationMillis: performance.now() - started };
    };
    for (const scenario of fixture.qualityCases) {
      const planned = round.plannedQualityCases.find(entry => entry.id === scenario.id); planned.execution = 'ATTEMPTED';
      try {
        const observation = await runQuery(scenario, 'QUALITY');
        const metrics = scoreQualityCase(scenario, observation.candidates, oracle, observation.query);
        const entry = { id: scenario.id, status: metrics.integrityErrors.length ? 'INTEGRITY_FAILURE' : metrics.qualityGaps.length ? 'QUALITY_GAPS_OBSERVED' : 'OBSERVED', ...observation, metrics };
        round.quality.push(entry); planned.execution = entry.status; safeSave(`quality-${scenario.id}.json`, entry);
        if (!['COMPLETED', 'PARTIAL'].includes(observation.query.status) || metrics.integrityErrors.length) round.failures.push({ phase: scenario.id, code: 'QUERY_OR_PROVENANCE_FAILED' });
      } catch (error) {
        const entry = { id: scenario.id, status: 'FAILED', failure: { name: error.name, message: cleanText(error.message) }, metrics: scoreQualityCase(scenario, [], oracle, { projectId: project.id, status: 'FAILED' }) };
        round.quality.push(entry); planned.execution = 'FAILED'; safeSave(`quality-${scenario.id}.json`, entry); round.failures.push({ phase: scenario.id, ...entry.failure });
      }
    }
    await control('complete-pagination-105', async () => {
      const scenario = { id: 'pagination', query: pagination.marker, sourceKinds: ['PROJECT_FILES'], limit: 120, criticalEvidence: Array.from({ length: pagination.lines }, (_, index) => ({ source: pagination.sourceId, line: index + 1 })) };
      const observation = await runQuery(scenario), metrics = scoreQualityCase(scenario, observation.candidates, oracle, observation.query);
      assert.equal(observation.pages, 2); assert.equal(observation.candidates.length, 105); assert.equal(metrics.criticalRecall.value, 1); assert.deepEqual(metrics.integrityErrors, []);
      return { queryId: observation.query.id, pages: observation.pages, candidates: 105, metrics };
    });
    await control('disabled-memory-negative', async () => {
      const observation = await runQuery({ id: 'disabled-negative', query: fixture.controls.disabledMemoryQuery, sourceKinds: ['PROJECT_MEMORY'], limit: 10 });
      assert.equal(observation.candidates.length, 0); return { queryId: observation.query.id, candidates: 0, status: observation.query.status, coverage: observation.query.coverage, denominator: 'NEGATIVE_CONTROL_NOT_QUALITY_RECALL' };
    });
    await control('public-kind-and-source-rejections', async () => {
      const condition = { kind: 'KEYWORD_V1', query: 'OutboxCommit', sourceKinds: ['PROJECT_FILES'], limit: 10 };
      for (const [index, value] of [{ ...condition, kind: 'SYMBOL' }, { ...condition, kind: 'SEMANTIC' }, { ...condition, sourceKinds: ['TASK_WORKSPACE'] }, { ...condition, sourceKinds: [] }].entries()) {
        await api(queryBase, { requestId: `rejected-${index}`, condition: value }, { expected: 400 });
      }
      await api(queryBase, { requestId: 'unauthenticated', condition }, { expected: 401, authorization: false });
      return { rejectedQueries: 5, statuses: [400, 400, 400, 400, 401], source: 'PRODUCTION_HTTP_VALIDATION' };
    });
    const historicalChecks = async (id, query, sourceKind, mutate, forbidden, freshExpected) => control(id, async () => {
      const scenario = { id, query, sourceKinds: [sourceKind], limit: 10 };
      const original = await runQuery(scenario); assert.equal(original.candidates.length, 1); assert.equal(original.candidates[0].freshness, 'CURRENT');
      await mutate(); const oldId = original.query.id;
      const reads = [await api(`${queryBase}/${oldId}`), await api(`${queryBase}/${oldId}/candidates?limit=1`), await api(queryBase, original.request), await api(`${queryBase}/async`, original.request)];
      for (const response of reads) {
        const row = response.page.candidates[0]; assert.equal(row.id, original.candidates[0].id); assert.equal(row.freshness, 'STALE'); assert.equal(row.excerpt, '');
        assert.equal(row.contentDigest, original.candidates[0].contentDigest); assert.equal(row.contentVersion, original.candidates[0].contentVersion);
        assert.ok(!Object.hasOwn(row.location, 'matchedText')); assert.ok(!JSON.stringify(response).includes(forbidden));
      }
      const fresh = await runQuery({ ...scenario, id: `${id}-fresh` }); assert.equal(fresh.candidates.length, freshExpected);
      if (freshExpected) { assert.equal(fresh.candidates[0].freshness, 'CURRENT'); assert.notEqual(fresh.candidates[0].contentVersion, original.candidates[0].contentVersion); }
      return { originalQueryId: oldId, historicalReadPaths: 4, staleBodyLeaks: 0, preservedHistoricalIdentity: true, freshQueryId: fresh.query.id, freshCandidates: fresh.candidates.length, scope: 'OLD_QUERY_METADATA_IS_NOT_CURRENT_RECALL' };
    });
    const memoryControl = fixture.controls.memoryStaleness, originalMemory = memoryById.get(memoryControl.source);
    await historicalChecks('disabled-memory-history', memoryControl.query, 'PROJECT_MEMORY', () => api(`/memories/${originalMemory.id}`, { status: 'DISABLED' }, { method: 'PATCH' }), originalMemory.content, 0);
    const sessionControl = fixture.controls.sessionStaleness, originalSession = sessionById.get(sessionControl.session);
    const originalNote = oracle.find(source => source.id === sessionControl.source);
    await historicalChecks('revised-session-history', sessionControl.query, 'SESSION_MESSAGES', () => api(`/projects/${project.id}/sessions/${originalSession.id}`, { expectedVersion: originalSession.version, title: sessionControl.newTitle }), originalNote.content, 1);
    await control('partial-capture-is-not-complete-empty', async () => {
      const partial = fixture.controls.partialCapture; writeFileSync(join(projectDirectory, partial.path), Buffer.from(partial.hex, 'hex'), { flag: 'wx' });
      try {
        const observation = await runQuery({ id: 'partial', query: partial.query, sourceKinds: ['PROJECT_FILES'], limit: 10 });
        assert.equal(observation.query.status, 'PARTIAL'); assert.equal(observation.query.coverage.query.sourceSetComplete, false);
        assert.ok(Object.keys(observation.query.coverage.capture.reasonCounts).length > 0); assert.equal(observation.candidates.length, 1);
        return { queryId: observation.query.id, status: observation.query.status, coverage: observation.query.coverage, capabilities: observation.query.capabilities, inference: 'MISSING_MATCHES_CANNOT_PROVE_ABSENCE_IN_OMITTED_SOURCES' };
      } finally { /* The exact changed fixture is retained as evidence in this isolated run. */ }
    });
    const finalState = await api('/state'); assert.equal(finalState.tasks.length, 0); assert.equal(finalState.system.activeModels, 0);
    for (const file of fileManifest) assert.equal(sha256(readFileSync(join(projectDirectory, file.path))), file.sha256, 'Fixed code corpus changed during evaluation');
    const partial = fixture.controls.partialCapture;
    round.controlCorpusMutation = { path: partial.path, sha256: sha256(readFileSync(join(projectDirectory, partial.path))), expectedSha256: sha256(Buffer.from(partial.hex, 'hex')), scope: 'INTENTIONAL_CONTROL_ONLY; QUALITY_QUERIES_RAN_BEFORE_THIS_FILE_EXISTED' };
    assert.equal(round.controlCorpusMutation.sha256, round.controlCorpusMutation.expectedSha256);
    round.modelActivity = { initialTaskCount: initialState.tasks.length, finalTaskCount: finalState.tasks.length, initialActiveModels: initialState.system.activeModels, finalActiveModels: finalState.system.activeModels, taskApprovals: 0, configuredRoutesByDriver: 0 };
    round.status = round.failures.length ? 'FAILED' : round.quality.some(entry => entry.metrics.qualityGaps.length) ? 'COMPLETED_WITH_QUALITY_GAPS' : 'COMPLETED';
  } catch (error) { round.failures.push({ phase: 'ROUND', name: error.name, message: cleanText(error.message) }); }
  finally {
    let requestedShutdown = false, forced = false;
    if (child && !closeObservation && !childError) {
      try { await api('/shutdown', {}, { method: 'POST' }); requestedShutdown = true; } catch (error) { round.failures.push({ phase: 'SHUTDOWN', message: cleanText(error.message) }); }
      await waitWithin(closed, 15_000);
      if (!closeObservation) { forced = true; child.kill(); await waitWithin(closed, 5_000); }
    }
    round.lifecycle = { corePid: child?.pid ?? null, requestedShutdown, forced, exit: exitObservation ?? null, close: closeObservation ?? null, launchError: childError ?? null };
    if (!exitObservation || !closeObservation || exitObservation.code !== 0 || closeObservation.code !== 0 || forced || childError) round.failures.push({ phase: 'LIFECYCLE', code: 'CLEAN_CORE_EXIT_AND_CLOSE_NOT_OBSERVED' });
    if (round.failures.length) round.status = 'FAILED';
    round.finishedAt = now(); round.summary = summarizeQuality(round.quality);
    round.executionCoverage = { plannedQueries: round.plannedQualityCases.length, attemptedQueries: round.qualityQueryAttempts,
      recordedQueryOutcomes: round.quality.length, notExecuted: round.plannedQualityCases.filter(entry => entry.execution === 'NOT_EXECUTED'),
      plannedCriticalEvidence: round.plannedQualityCases.reduce((count, entry) => count + entry.criticalEvidenceCount, 0),
      scoredCriticalEvidence: round.summary.criticalRecallMicro.denominator,
      scope: 'NOT_EXECUTED_CASES_REMAIN_EXPLICITLY_UNASSESSED; FAILED_ATTEMPTS_KEEP_THEIR_FIXED_GOLD_DENOMINATOR' };
    safeSave('result.json', round); console.log(`Retrieval quality round ${number}: ${round.status}; quality ${round.qualityQueryAttempts}/${fixture.qualityCases.length}; controls ${round.controls.length}`);
  }
}

try {
  assert.equal(fixture.schemaVersion, 1); assert.equal(fixture.qualityCases.length, 6);
  for (let number = 1; number <= rounds; number++) await executeRound(number);
  result.summary = summarizeQuality(result.rounds.flatMap(round => round.quality));
  result.observedQualityQueryAttempts = result.rounds.reduce((count, round) => count + round.qualityQueryAttempts, 0);
  result.observedControlQueryAttempts = result.rounds.reduce((count, round) => count + round.controlQueryAttempts, 0);
  result.completedControlChecks = result.rounds.reduce((count, round) => count + round.controls.filter(control => control.status === 'PASS').length, 0);
  assert.equal(result.observedQualityQueryAttempts, result.plannedQualityQueries, 'Some planned quality queries did not execute');
  assert.ok(result.rounds.every(round => round.status !== 'FAILED'), 'One or more isolated rounds failed; inspect preserved evidence');
  result.status = result.summary.qualityGapCount ? 'COMPLETED_WITH_QUALITY_GAPS' : 'COMPLETED';
} catch (error) { result.failure = { name: error.name, message: error.message }; process.exitCode = 1; }
finally {
  try {
    result.inputsAfter = inputs.map(input => fingerprint(join(root, input.path)));
    assert.deepEqual(result.inputsAfter, inputs, 'Frozen JAR, driver, metrics, tests or fixture changed during evaluation');
  } catch (error) { result.status = 'FAILED'; result.inputIntegrityFailure = { name: error.name, message: error.message }; process.exitCode = 1; }
  result.finishedAt = now(); save(output, 'result.json', result);
  console.log(`Retrieval quality: ${result.status}; ${result.observedQualityQueryAttempts ?? 0}/${result.plannedQualityQueries} planned quality queries; evidence: ${output}`);
}
