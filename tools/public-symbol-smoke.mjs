import assert from 'node:assert/strict';
import { spawn, spawnSync } from 'node:child_process';
import { createHash, randomBytes } from 'node:crypto';
import { appendFileSync, cpSync, existsSync, mkdirSync, mkdtempSync, readFileSync, readdirSync, realpathSync, renameSync, writeFileSync } from 'node:fs';
import net from 'node:net';
import { delimiter, dirname, join, relative, resolve, sep } from 'node:path';
import { fileURLToPath } from 'node:url';
import { javaHome } from './java-runtime.mjs';
import { retrievalChildEnvironment } from './retrieval-quality-environment.mjs';

assert.equal(process.argv.length, 2, 'This driver has no mutation or provider options.');
const root = realpathSync.native(resolve(dirname(fileURLToPath(import.meta.url)), '..'));
const runtime = join(root, '.runtime'); mkdirSync(runtime, { recursive: true });
const output = realpathSync.native(mkdtempSync(join(runtime, 'public-symbol-http-')));
const version = JSON.parse(readFileSync(join(root, 'package.json'), 'utf8')).version;
const jar = join(root, 'core/target', `agent-workbench-core-${version}.jar`);
const javaDirectory = join(javaHome(root), 'bin');
const java = join(javaDirectory, process.platform === 'win32' ? 'java.exe' : 'java');
const jarTool = join(javaDirectory, process.platform === 'win32' ? 'jar.exe' : 'jar');
const sha = bytes => createHash('sha256').update(bytes).digest('hex');
const fingerprint = file => { const bytes = readFileSync(file); return { path: relative(root, file).split(sep).join('/'), bytes: bytes.length, sha256: sha(bytes) }; };
const inputPaths = [jar, join(root, 'package.json'), fileURLToPath(import.meta.url), join(root, 'tools/java-runtime.mjs'), join(root, 'tools/retrieval-quality-environment.mjs')];
const inputs = inputPaths.map(fingerprint);
const now = () => new Date().toISOString();
const save = (directory, name, value) => writeFileSync(join(directory, name), `${JSON.stringify(value, null, 2)}\n`, { flag: 'wx' });
const pause = milliseconds => new Promise(done => setTimeout(done, milliseconds));
const within = async (promise, milliseconds) => {
  let timer;
  try { await Promise.race([promise, new Promise(done => { timer = setTimeout(done, milliseconds); })]); }
  finally { clearTimeout(timer); }
};
const command = (executable, args, cwd, env, timeout = 20000) => {
  const result = spawnSync(executable, args, { cwd, env, shell: false, windowsHide: true, encoding: 'utf8', timeout, maxBuffer: 8 * 1024 * 1024 });
  assert.equal(result.error, undefined, 'Fixture command did not launch.');
  assert.equal(result.status, 0, `Fixture command failed: ${executable}`);
  return result.stdout.trim();
};
const availablePort = () => new Promise((resolvePort, reject) => {
  const server = net.createServer(); server.once('error', reject);
  server.listen(0, '127.0.0.1', () => { const port = server.address().port; server.close(error => error ? reject(error) : resolvePort(port)); });
});

const pins = {
  version: '5.7.2', libraryCount: 95,
  workerSha256: '43e5f4584bdfdbf1adfb293aaa0b4d32aec1fada7b6d4ed02b6e1a50e9b0b195',
  compilerSha256: '9e2becd9f76b5b1048ff907b824c61cc164efcfbe1e3b34681c20b9adc912d3a',
  libraryManifestSha256: 'b3db88f6ecaa17dd7766c30326204777f4e1bdc69255e289abd44b1a45d8d9ac',
};
const worker = realpathSync.native(join(root, 'core/src/main/resources/symbols/typescript-worker.cjs'));
const compiler = realpathSync.native(join(root, 'web/node_modules/typescript/lib/typescript.js'));
const libraryDirectory = dirname(compiler), node = realpathSync.native(process.execPath);
assert.equal(sha(readFileSync(worker)), pins.workerSha256); assert.equal(sha(readFileSync(compiler)), pins.compilerSha256);
const libraries = readdirSync(libraryDirectory).filter(name => /^lib\.[a-z0-9.]+\.d\.ts$/.test(name)).sort().map(name => {
  const file = realpathSync.native(join(libraryDirectory, name)); assert.equal(dirname(file), libraryDirectory);
  const bytes = readFileSync(file); return { byteLength: bytes.length, path: name, sha256: sha(bytes) };
});
assert.equal(libraries.length, pins.libraryCount); assert.equal(sha(JSON.stringify(libraries)), pins.libraryManifestSha256);
const configuredEnvironment = {
  WORKBENCH_ANALYSIS_TYPESCRIPT_NODE: node, WORKBENCH_ANALYSIS_TYPESCRIPT_NODE_SHA256: sha(readFileSync(node)),
  WORKBENCH_ANALYSIS_TYPESCRIPT_WORKER: worker, WORKBENCH_ANALYSIS_TYPESCRIPT_WORKER_SHA256: pins.workerSha256,
  WORKBENCH_ANALYSIS_TYPESCRIPT_COMPILER: compiler, WORKBENCH_ANALYSIS_TYPESCRIPT_COMPILER_SHA256: pins.compilerSha256,
  WORKBENCH_ANALYSIS_TYPESCRIPT_LIBRARY_DIRECTORY: libraryDirectory, WORKBENCH_ANALYSIS_TYPESCRIPT_LIBRARY_MANIFEST_SHA256: pins.libraryManifestSha256,
};
save(output, 'fixed-runtime.json', { node: { path: node, version: process.version, sha256: configuredEnvironment.WORKBENCH_ANALYSIS_TYPESCRIPT_NODE_SHA256 }, worker, compiler, libraryDirectory, pins, libraries });
writeFileSync(join(output, 'driver-source.mjs'), readFileSync(fileURLToPath(import.meta.url)), { flag: 'wx' });

const corpus = new Map([
  ['src/账单 😀.ts', 'const 前缀 = "😀"; export function sharedSubscription() { return 前缀; }\n'],
  ['src/other.ts', 'export function sharedSubscription() { return "other"; }\n'],
  ['src/pagination.ts', Array.from({ length: 105 }, (_, index) => `export function pageMarker${String(index + 1).padStart(3, '0')}() { return ${index + 1}; }`).join('\n') + '\n'],
  ['src/relation.ts', 'export function publicRelation(value: string) { return value.trim(); }\nexport const appliedRelation = publicRelation("a");\nexport const otherRelation = publicRelation("b");\n'],
  ['src/relation-pages.ts', 'export function fanoutRelation(value: number) { return value; }\n' + Array.from({ length: 105 }, (_, index) => `export const relationUse${index} = fanoutRelation(${index});`).join('\n') + '\n'],
  ['src/unused-relation.ts', 'export function unusedRelation() { return true; }\n'],
  ['src/library-merge.ts', 'interface Array<T> { continuationMarker?: boolean; }\n'],
  ['README.md', 'Public TypeScript symbol protocol corpus; independent HTTP fixture, no task execution.\n'],
]);
const result = { schemaVersion: 1, version, status: 'FAILED', startedAt: now(), output, inputs, checks: [], cores: [],
  scope: 'ACTUAL_PROJECT_PUBLIC_SYMBOL_HTTP_WITH_FIXED_RUNTIME; NO_TASK_APPROVAL_OR_MODEL_PROVIDER',
  unassessed: ['TASK_READY_PRODUCTION_APPROVAL', 'TASK_QUERY_AUTHORITY_INTEGRATION', 'ROOT_STAGE_SOURCE', 'MODEL_ADOPTION', 'CROSS_PLATFORM_RELEASE_ACCEPTANCE'] };
const projectDirectory = join(output, 'project'), data = join(output, 'data'), missingData = join(output, 'missing-runtime-data');
const emptyGit = join(output, 'git-empty'), gitConfig = join(output, 'gitconfig');
mkdirSync(emptyGit); writeFileSync(gitConfig, '', { flag: 'wx' }); mkdirSync(projectDirectory);
const token = randomBytes(32).toString('hex');
const clean = value => String(value).replaceAll(token, '[REMOVED_LOCAL_TOKEN]');
const baseEnvironment = retrievalChildEnvironment(process.env, data, 0, token, { configPath: gitConfig, hooksPath: emptyGit });
const safeSave = (directory, name, value) => {
  const text = JSON.stringify(value, null, 2); assert.ok(!text.includes(token), 'Local token cannot be persisted.');
  writeFileSync(join(directory, name), `${text}\n`, { flag: 'wx' });
};
const git = args => command('git', ['-c', `core.attributesFile=${gitConfig}`, '-c', `core.excludesFile=${gitConfig}`, '-c', `core.hooksPath=${emptyGit}`, ...args], projectDirectory, {
  ...baseEnvironment, GIT_AUTHOR_DATE: '2026-12-03T00:00:00Z', GIT_COMMITTER_DATE: '2026-12-03T00:00:00Z',
});
for (const [name, text] of corpus) { mkdirSync(dirname(join(projectDirectory, name)), { recursive: true }); writeFileSync(join(projectDirectory, name), text, { flag: 'wx' }); }
git(['init', `--template=${emptyGit}`, '--object-format=sha1', '--initial-branch=main']); git(['config', 'user.name', 'Public symbol fixture']);
git(['config', 'user.email', 'public-symbol@example.invalid']); git(['config', 'core.autocrlf', 'false']); git(['config', 'core.fileMode', 'false']);
git(['add', '.']); git(['-c', 'commit.gpgsign=false', 'commit', '-m', 'Fixed public symbol HTTP corpus']);
result.codeHead = git(['rev-parse', 'HEAD']);
save(output, 'corpus.json', { codeHead: result.codeHead, files: [...corpus].map(([path, text]) => ({ path, bytes: Buffer.byteLength(text), sha256: sha(text) })) });

const probeDirectory = join(output, 'read-only-probe'); mkdirSync(probeDirectory);
const jarEntries = command(jarTool, ['tf', jar], root, baseEnvironment).split(/\r?\n/);
const sqliteEntry = jarEntries.find(name => /^BOOT-INF\/lib\/sqlite-jdbc-[^/]+\.jar$/.test(name)); assert.ok(sqliteEntry);
const slf4jEntry = jarEntries.find(name => /^BOOT-INF\/lib\/slf4j-api-[^/]+\.jar$/.test(name)); assert.ok(slf4jEntry);
command(jarTool, ['xf', jar, sqliteEntry, slf4jEntry], probeDirectory, baseEnvironment);
const probeClasspath = [sqliteEntry, slf4jEntry].map(name => join(probeDirectory, name)).join(delimiter);
const probeSource = `import java.sql.*; import java.nio.file.*; public class PublicSymbolCounts { public static void main(String[] args) throws Exception {
  Class.forName("org.sqlite.JDBC"); String uri = Path.of(args[0]).toAbsolutePath().toUri().toString();
  try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + uri + "?mode=ro")) {
    c.createStatement().execute("PRAGMA query_only=ON");
    try (Statement s = c.createStatement(); ResultSet r = s.executeQuery("SELECT kind,COUNT(*) FROM entities WHERE kind IN ('task','agentRun','modelRequest','processSession','publicSymbolAnalysis') AND (kind<>'processSession' OR json_extract(body,'$.type')='LANGUAGE_ANALYSIS') GROUP BY kind ORDER BY kind")) {
      StringBuilder b = new StringBuilder("{"); boolean first = true; while (r.next()) { if (!first) b.append(','); first=false; b.append('\\"').append(r.getString(1)).append("\\":").append(r.getLong(2)); } System.out.println(b.append('}'));
    }
  }
} }
`;
const probeFile = join(probeDirectory, 'PublicSymbolCounts.java'); writeFileSync(probeFile, probeSource, { flag: 'wx' });
const countRecords = directory => JSON.parse(command(java, ['-Dfile.encoding=UTF-8', '--class-path', probeClasspath, probeFile, join(directory, 'workbench.sqlite')], root, baseEnvironment, 30000));
const noModel = counts => { assert.equal(counts.task ?? 0, 0); assert.equal(counts.agentRun ?? 0, 0); assert.equal(counts.modelRequest ?? 0, 0); };

let serial = 0;
const activeCores = [];
async function startCore(label, directory, configured) {
  const folder = join(output, label); mkdirSync(folder); mkdirSync(join(folder, 'requests'));
  const port = await availablePort(), env = retrievalChildEnvironment(baseEnvironment, directory, port, token, { configPath: gitConfig, hooksPath: emptyGit });
  if (configured) Object.assign(env, configuredEnvironment);
  const args = ['-Dfile.encoding=UTF-8', '-Djdk.virtualThreadScheduler.parallelism=2', '-Djdk.virtualThreadScheduler.maxPoolSize=2', `-Djdk.net.unixdomain.tmpdir=${relative(root, folder)}`, '-jar', jar,
    '--spring.config.location=classpath:/application.properties', `--server.port=${port}`, `--workbench.data-dir=${directory}`];
  const child = spawn(java, args, { cwd: root, env, shell: false, windowsHide: true, stdio: ['ignore', 'pipe', 'pipe'] });
  const facts = { label, configured, corePid: child.pid, directory, startedAt: now(), lifecycle: null }; result.cores.push(facts);
  const core = { child, facts, folder, port, closed: null, exit: null, close: null, launchError: null };
  core.closed = new Promise(done => child.once('close', (code, signal) => { core.close = { code, signal, observedAt: now() }; done(); }));
  child.once('exit', (code, signal) => { core.exit = { code, signal, observedAt: now() }; });
  child.once('error', error => { core.launchError = { name: error.name, code: error.code ?? null }; });
  const log = join(folder, 'core.log'); writeFileSync(log, '', { flag: 'wx' });
  for (const stream of [child.stdout, child.stderr]) {
    let pending = ''; stream.setEncoding('utf8');
    stream.on('data', text => { const safe = clean(pending + text), boundary = Math.max(0, safe.length - token.length + 1); appendFileSync(log, safe.slice(0, boundary)); pending = safe.slice(boundary); });
    stream.on('end', () => { appendFileSync(log, clean(pending)); pending = ''; });
  }
  core.api = async (path, body, expected = 200, options = {}) => {
    const sequence = String(++serial).padStart(4, '0'), method = options.method || (body === undefined ? 'GET' : 'POST');
    const record = { sequence, path, method, expected, body, authorization: options.authorization === false ? 'ABSENT' : 'LOCAL_OWNER', startedAt: now() };
    try {
      const response = await fetch(`http://127.0.0.1:${port}/api${path}`, { method,
        headers: { ...(options.authorization === false ? {} : { Authorization: `Bearer ${token}` }), ...(body === undefined ? {} : { 'Content-Type': 'application/json' }) },
        ...(body === undefined ? {} : { body: JSON.stringify(body) }), signal: AbortSignal.timeout(45000) });
      record.status = response.status; const text = await response.text(); assert.ok(!text.includes(token));
      writeFileSync(join(folder, 'requests', `${sequence}-response.json`), clean(text), { flag: 'wx' });
      assert.ok((Array.isArray(expected) ? expected : [expected]).includes(response.status), `${method} ${path}: unexpected HTTP ${response.status}`);
      return text ? JSON.parse(text) : undefined;
    } catch (error) { record.failure = { name: error.name, message: clean(error.message) }; throw error; }
    finally { safeSave(folder, `requests/${sequence}-request.json`, record); }
  };
  activeCores.push(core);
  let health;
  for (let attempt = 0; attempt < 150; attempt++) {
    if (core.launchError || child.exitCode !== null) throw new Error(`Core ${label} exited before readiness.`);
    try { const response = await fetch(`http://127.0.0.1:${port}/api/health`, { headers: { Authorization: `Bearer ${token}` }, signal: AbortSignal.timeout(500) }); if (response.ok) { health = await response.json(); break; } } catch { }
    await pause(200);
  }
  assert.ok(health, 'Core readiness deadline exceeded.'); assert.equal(health.version, version); assert.equal(health.corePid, child.pid); assert.equal(health.status, 'UP');
  facts.health = health; return core;
}

async function stopCore(core) {
  if (core.facts.lifecycle) return;
  let shutdownRequested = false, forced = false;
  if (!core.close && !core.launchError) {
    try { await core.api('/shutdown', {}); shutdownRequested = true; } catch { }
    await within(core.closed, 15000);
    if (!core.close) { forced = true; core.child.kill(); await within(core.closed, 5000); }
  }
  core.facts.lifecycle = { shutdownRequested, forced, exit: core.exit, close: core.close, launchError: core.launchError };
  assert.equal(forced, false, 'Core required forced termination.'); assert.equal(core.exit?.code, 0); assert.equal(core.close?.code, 0); assert.equal(core.launchError, null);
}
const check = async (name, operation) => {
  try { const facts = await operation(); result.checks.push({ name, status: 'PASS', recordedAt: now(), facts }); console.log(`PASS ${name}`); return facts; }
  catch (error) { result.checks.push({ name, status: 'FAIL', recordedAt: now(), failure: { name: error.name, message: clean(error.message) } }); throw error; }
};
const request = (requestId, query, limit = 100, sourceKinds = ['PROJECT_FILES']) => ({ requestId, condition: { kind: 'TYPESCRIPT_SYMBOL_V1', query, limit, sourceKinds } });
async function pages(core, base, body) {
  const first = await core.api(base, body), rows = [...first.page.candidates]; let page = first.page, count = 1;
  assert.equal(first.query.condition.kind, 'TYPESCRIPT_SYMBOL_V1'); assert.equal(first.query.id, page.queryId);
  while (page.hasMore) {
    assert.ok(count < 6 && page.candidates.length > 0);
    const next = await core.api(`${base}/${first.query.id}/candidates?afterOrdinal=${page.cursor}&limit=100`);
    assert.equal(next.query.id, first.query.id); assert.deepEqual(next.query.condition, first.query.condition); assert.ok(next.page.cursor > page.cursor);
    rows.push(...next.page.candidates); page = next.page; count++;
  }
  assert.deepEqual(rows.map(row => row.ordinal), Array.from({ length: rows.length }, (_, i) => i + 1));
  return { query: first.query, candidates: rows, pageCount: count, request: body };
}
function candidateFacts(row, query, projectId) {
  assert.equal(row.attribution.projectId, projectId); assert.equal(row.attribution.sourceKind, 'PROJECT_FILES');
  assert.equal(row.attribution.queryKind, 'TYPESCRIPT_SYMBOL_V1'); assert.equal(row.attribution.analysisViewId, query.result.analysisViewId);
  assert.equal(row.attribution.semanticLevel, 'CONFIRMED_BINDING'); assert.equal(row.freshness, 'CAPTURED_OBSERVATION');
  const text = corpus.get(row.location.relativePath); assert.ok(text !== undefined);
  assert.equal(row.contentDigest, sha(text)); assert.equal(row.location.start, row.location.startCharacter);
  assert.equal(row.location.endCharacter, row.location.start + row.location.length);
  assert.equal(Buffer.byteLength(text.slice(0, row.location.startCharacter)), row.location.startByte);
  assert.equal(Buffer.byteLength(text.slice(0, row.location.endCharacter)), row.location.endByte);
  assert.equal(text.slice(row.location.startCharacter, row.location.endCharacter), row.attribution.symbolName);
  assert.equal(row.location.line, row.location.range.start.line + 1); assert.ok(row.location.symbolId && row.location.groupId && row.location.sourceId);
}

try {
  let core = await startCore('configured-1', data, true);
  const project = await core.api('/projects', { name: 'Public symbols HTTP corpus', path: projectDirectory });
  const otherDirectory = join(output, 'other-project'); mkdirSync(otherDirectory); writeFileSync(join(otherDirectory, 'other.ts'), 'export const unrelated = 1;\n');
  const otherEnv = { ...baseEnvironment, GIT_AUTHOR_DATE: '2026-12-03T00:00:00Z', GIT_COMMITTER_DATE: '2026-12-03T00:00:00Z' };
  for (const args of [['init', `--template=${emptyGit}`, '--initial-branch=main'], ['config', 'user.name', 'Other fixture'], ['config', 'user.email', 'other@example.invalid'], ['add', '.'], ['-c', 'commit.gpgsign=false', 'commit', '-m', 'Other isolated project']]) command('git', args, otherDirectory, otherEnv);
  const other = await core.api('/projects', { name: 'Other project for IDOR rejection', path: otherDirectory });
  const base = `/projects/${project.id}/queries`, exactRequest = request('same-name-query', 'sharedSubscription');
  const same = await check('same-name-symbols-and-nonascii-wire-positions', async () => {
    const value = await pages(core, base, exactRequest); assert.ok(['COMPLETED', 'PARTIAL'].includes(value.query.status));
    assert.equal(value.query.subject.kind, 'PROJECT_USER'); assert.ok(value.query.taskId === null || value.query.taskId === '');
    assert.equal(value.query.result.kind, 'SYMBOL'); assert.equal(value.query.result.engine.version, pins.version);
    assert.equal(value.query.result.supervisor.outcome, 'RESPONSE_RECEIVED'); assert.equal(value.query.result.supervisor.cleanup, 'STOP_CONFIRMED_OBSERVED');
    assert.equal(value.candidates.length, 2); value.candidates.forEach(row => candidateFacts(row, value.query, project.id));
    assert.deepEqual(value.candidates.map(row => row.location.relativePath).sort(), ['src/other.ts', 'src/账单 😀.ts'].sort());
    assert.equal(new Set(value.candidates.map(row => row.location.symbolId)).size, 2);
    noModel(countRecords(data)); return value;
  });
  await check('limit500-two-page-original-candidate-order', async () => {
    const value = await pages(core, base, request('all-page-symbols', 'pageMarker', 500));
    assert.ok(['COMPLETED', 'PARTIAL'].includes(value.query.status)); assert.equal(value.pageCount, 2); assert.equal(value.candidates.length, 105);
    value.candidates.forEach(row => candidateFacts(row, value.query, project.id)); return value;
  });
  await check('worker-limit-refusal-is-not-empty-success', async () => {
    const value = await pages(core, base, request('limited-page-symbols', 'pageMarker', 100));
    assert.equal(value.query.status, 'FAILED'); assert.equal(value.query.result.emptyMeaning, 'NOT_EVALUATED'); assert.equal(value.candidates.length, 0);
    assert.match(value.query.result.errorCode, /SYMBOL_ANALYSIS_/); return value;
  });
  await check('same-view-reference-definition-chain-preserves-original-captured-bytes', async () => {
    const named = await pages(core, base, request('relation-name-query', 'publicRelation'));
    assert.equal(named.candidates.length, 1);
    assert.equal(named.query.result.navigation.available, true);
    const referenceBody = { requestId: 'relation-reference-query', operation: 'references', candidateId: named.candidates[0].id, includeDeclaration: false, limit: 100 };
    const references = await core.api(`${base}/${named.query.id}/followups`, referenceBody);
    assert.ok(['COMPLETED', 'PARTIAL'].includes(references.query.status));
    assert.equal(references.query.condition.kind, 'TYPESCRIPT_REFERENCES_V1');
    assert.equal(references.query.condition.parentQueryId, named.query.id); assert.equal(references.query.condition.rootQueryId, named.query.id);
    assert.equal(references.query.result.analysisViewId, named.query.result.analysisViewId);
    assert.equal(references.query.result.captureSnapshotId, named.query.result.captureSnapshotId);
    assert.notEqual(references.query.result.publicationSnapshotId, named.query.result.publicationSnapshotId);
    assert.equal(references.page.candidates.length, 2);
    for (const row of references.page.candidates) {
      assert.equal(row.location.entryRole, 'REFERENCE'); assert.ok(row.location.hitId);
      assert.equal(row.attribution.queryKind, 'TYPESCRIPT_REFERENCES_V1');
    }
    assert.equal(new Set(references.page.candidates.map(row => row.location.hitId)).size, 2);
    assert.equal(references.query.result.engineResultCount, references.query.result.projectHitCount + references.query.result.libraryLocationCount);
    const definitionBody = { requestId: 'relation-definition-query', operation: 'definition', candidateId: references.page.candidates[0].id, limit: 100 };
    writeFileSync(join(projectDirectory, 'src/relation.ts'), 'export const replacedLiveSource = true;\n');
    const definition = await core.api(`${base}/${references.query.id}/followups`, definitionBody);
    assert.ok(['COMPLETED', 'PARTIAL'].includes(definition.query.status));
    assert.equal(definition.page.candidates.length, 1);
    assert.equal(definition.query.result.analysisViewId, named.query.result.analysisViewId);
    assert.equal(definition.query.result.captureSnapshotId, named.query.result.captureSnapshotId);
    assert.equal(definition.page.candidates[0].contentDigest, named.candidates[0].contentDigest);
    assert.equal(definition.page.candidates[0].location.start, named.candidates[0].location.start);
    assert.equal(definition.page.candidates[0].location.entryRole, 'DEFINITION');
    const beforeReplay = countRecords(data);
    const replay = await core.api(`${base}/${references.query.id}/followups`, definitionBody);
    assert.equal(replay.query.id, definition.query.id); assert.deepEqual(countRecords(data), beforeReplay);
    await core.api(`${base}/${references.query.id}/followups`, { ...definitionBody, includeDeclaration: true }, 400);
    await core.api(`${base}/${named.query.id}/followups`, { ...referenceBody, includeDeclaration: true }, 409);
    await core.api(`/projects/${other.id}/queries/${named.query.id}/followups`, referenceBody, 404);
    await core.api(`${base}/${named.query.id}/followups`, { ...referenceBody, path: 'src/relation.ts' }, 400);
    writeFileSync(join(projectDirectory, 'src/relation.ts'), corpus.get('src/relation.ts'));
    return { rootQueryId: named.query.id, referenceQueryId: references.query.id, definitionQueryId: definition.query.id,
      captureSnapshotId: named.query.result.captureSnapshotId, analysisViewId: named.query.result.analysisViewId,
      referenceHits: references.page.candidates.length, definitionHits: definition.page.candidates.length, historicalEditIgnored: true,
      replayDidNotLaunch: true, scope: 'ACTUAL_FIXED_TYPESCRIPT_PROJECT_FOLLOWUPS; NO_TASK_SELECTION_OR_MODEL' };
  });
  await check('same-view-reference-pagination-and-empty-groups-preserve-counts', async () => {
    const named = await pages(core, base, request('fanout-relation-name', 'fanoutRelation'));
    const response = await core.api(`${base}/${named.query.id}/followups`, { requestId: 'fanout-relation-refs', operation: 'references',
      candidateId: named.candidates[0].id, limit: 500, includeDeclaration: false });
    assert.ok(['COMPLETED', 'PARTIAL'].includes(response.query.status));
    assert.equal(response.page.candidates.length, 100); assert.equal(response.page.hasMore, true);
    const beforePage = countRecords(data);
    const second = await core.api(`${base}/${response.query.id}/candidates?afterOrdinal=${response.page.cursor}&limit=100`);
    assert.equal(second.page.candidates.length, 5); assert.equal(second.page.hasMore, false);
    const rows = [...response.page.candidates, ...second.page.candidates];
    assert.deepEqual(rows.map(row => row.ordinal), Array.from({ length: 105 }, (_, index) => index + 1));
    assert.equal(new Set(rows.map(row => row.location.hitId)).size, 105);
    assert.ok(rows.every(row => row.location.entryRole === 'REFERENCE'));
    assert.deepEqual(countRecords(data), beforePage);
    const unused = await pages(core, base, request('unused-relation-name', 'unusedRelation'));
    const empty = await core.api(`${base}/${unused.query.id}/followups`, { requestId: 'unused-relation-refs', operation: 'references',
      candidateId: unused.candidates[0].id, limit: 100, includeDeclaration: false });
    assert.ok(['COMPLETED', 'PARTIAL'].includes(empty.query.status)); assert.equal(empty.page.candidates.length, 0);
    assert.equal(empty.query.result.engineResultCount, 0); assert.ok(empty.query.result.groups.length > 0);
    assert.equal(empty.query.result.emptyMeaning, 'UNKNOWN_COVERAGE');
    return { rootQueryId: named.query.id, queryId: response.query.id, references: rows.length, pages: 2,
      emptyQueryId: empty.query.id, emptyProjectHits: 0, emptyGroupCount: empty.query.result.groups.length, pageDidNotLaunch: true };
  });
  await check('library-definition-locations-stay-in-read-only-group-metadata', async () => {
    const named = await pages(core, base, request('merged-array-name', 'Array'));
    const localArray = named.candidates.find(row => row.location.relativePath === 'src/library-merge.ts'); assert.ok(localArray);
    const definition = await core.api(`${base}/${named.query.id}/followups`, { requestId: 'merged-array-definition', operation: 'definition', candidateId: localArray.id, limit: 100 });
    assert.ok(['COMPLETED', 'PARTIAL'].includes(definition.query.status));
    assert.ok(definition.query.result.libraryLocations.length > 0);
    assert.ok(definition.query.result.libraryLocations.every(row => row.location.namespace === 'LIB' && row.libraryManifestSha256 === pins.libraryManifestSha256));
    assert.ok(definition.page.candidates.every(row => row.location.namespace === 'PROJECT' && row.attribution.sourceKind === 'PROJECT_FILES'));
    assert.equal(definition.query.result.engineResultCount, definition.query.result.projectHitCount + definition.query.result.libraryLocationCount);
    return { rootQueryId: named.query.id, queryId: definition.query.id, engineEntries: definition.query.result.engineResultCount,
      projectHits: definition.query.result.projectHitCount, libraryLocations: definition.query.result.libraryLocationCount,
      libraryDefinitions: definition.query.result.libraryDefinitionCount, scope: 'ACTUAL_PINNED_LIBRARY_MERGED_INTERFACE_DEFINITIONS; LIB_NEVER_A_PROJECT_CANDIDATE' };
  });
  await check('project-ownership-source-and-unauthenticated-rejections', async () => {
    await core.api(`/projects/${other.id}/queries/${same.query.id}`, undefined, 404);
    await core.api(`/projects/${other.id}/queries/${same.query.id}/candidates?limit=100`, undefined, 404);
    await core.api(base, exactRequest, 401, { authorization: false });
    await core.api(base, request('invalid-memory', 'sharedSubscription', 100, ['PROJECT_MEMORY']), 400);
    await core.api(base, request('invalid-task', 'sharedSubscription', 100, ['TASK_WORKSPACE']), 400);
    return { crossProjectGet: 404, crossProjectPage: 404, noToken: 401, invalidMemorySource: 400, invalidTaskSource: 400 };
  });
  const countsBefore = countRecords(data); noModel(countsBefore);
  await stopCore(core); core = await startCore('configured-2-restart', data, true);
  await check('restart-get-page-and-idempotent-replay-do-not-launch-analysis', async () => {
    const header = await core.api(`${base}/${same.query.id}`), page = await core.api(`${base}/${same.query.id}/candidates?limit=100`), replay = await pages(core, base, exactRequest);
    assert.equal(header.query.id, same.query.id); assert.deepEqual(page.page.candidates, same.candidates); assert.deepEqual(replay.candidates, same.candidates);
    assert.deepEqual(countRecords(data), countsBefore); return { queryId: same.query.id, persistedCandidates: same.candidates.length, countsBefore, countsAfter: countRecords(data) };
  });
  await check('current-binding-version-invalidates-historical-read-and-replay', async () => {
    const binding = (await core.api(`/repository-bindings?projectId=${project.id}`)).find(row => row.id === project.repositoryBindingId);
    await core.api('/repository-bindings', { id: binding.id, expectedVersion: binding.version, projectId: binding.projectId, executionNodeId: binding.executionNodeId,
      name: binding.name, path: binding.path, enabled: false });
    await core.api(`${base}/${same.query.id}`, undefined, [403, 409]); await core.api(`${base}/${same.query.id}/candidates?limit=100`, undefined, [403, 409]);
    await core.api(base, exactRequest, [403, 409]);
    const disabled = (await core.api('/repository-bindings')).find(row => row.id === binding.id);
    await core.api('/repository-bindings', { id: disabled.id, expectedVersion: disabled.version, projectId: disabled.projectId, executionNodeId: disabled.executionNodeId,
      name: disabled.name, path: disabled.path, enabled: true });
    return { originalVersion: binding.version, afterDisableVersion: disabled.version, oldQueryRemainsHistorical: true };
  });
  await check('async-publication-supports-concurrent-readers-and-idempotent-replays', async () => {
    const body = request('parallel-async-readers', 'sharedSubscription');
    const before = countRecords(data), queued = await core.api(`${base}/async`, body);
    const queryId = queued.query.id, terminal = new Set(['COMPLETED', 'PARTIAL', 'FAILED', 'INTERRUPTED', 'CANCELLED', 'UNKNOWN']);
    let current, rounds = 0;
    for (; rounds < 400; rounds++) {
      const observed = await Promise.all([
        core.api(`${base}/${queryId}`), core.api(`${base}/${queryId}/candidates?limit=100`),
        core.api(base, body), core.api(`${base}/async`, body),
      ]);
      for (const response of observed) {
        assert.equal(response.query.id, queryId); assert.equal(response.page.queryId, queryId);
        assert.deepEqual(response.query.condition, body.condition);
      }
      current = observed.find(response => terminal.has(response.query.status));
      if (current) break;
      await pause(30);
    }
    assert.ok(current, 'Concurrent public readers did not observe a terminal query.');
    assert.ok(['COMPLETED', 'PARTIAL'].includes(current.query.status));
    const persisted = await core.api(`${base}/${queryId}/candidates?limit=100`);
    assert.equal(persisted.page.candidates.length, 2);
    persisted.page.candidates.forEach(row => candidateFacts(row, persisted.query, project.id));
    const after = countRecords(data); noModel(after);
    assert.equal(after.publicSymbolAnalysis, (before.publicSymbolAnalysis ?? 0) + 1);
    assert.equal(after.processSession, (before.processSession ?? 0) + 1);
    return { queryId, rounds: rounds + 1, readsPerRound: 4, before, after, finalStatus: current.query.status,
      candidates: persisted.page.candidates.length, scope: 'ACTUAL_HTTP_CONCURRENCY; CONTROLLED_FACTS_RACE_IS_COVERED_SEPARATELY_BY_CORE_TESTS' };
  });
  const identityRequest = request('directory-identity-query', 'sharedSubscription'), identityResult = await pages(core, base, identityRequest);
  const asyncIdentity = await core.api(`${base}/async`, request('async-directory-identity-query', 'sharedSubscription'));
  let asyncIdentityFinal;
  for (let attempt = 0; attempt < 400; attempt++) {
    asyncIdentityFinal = await core.api(`${base}/${asyncIdentity.query.id}`);
    if (['COMPLETED', 'PARTIAL', 'FAILED', 'INTERRUPTED', 'CANCELLED', 'UNKNOWN'].includes(asyncIdentityFinal.query.status)) break;
    await pause(100);
  }
  assert.ok(['PARTIAL', 'COMPLETED'].includes(asyncIdentityFinal.query.status), 'Directory replacement requires an actual completed asynchronous symbol query');
  await check('physical-directory-replacement-rejects-historical-pages', async () => {
    const preserved = join(output, 'project-original-identity');
    assert.ok(relative(output, projectDirectory) === 'project' && relative(output, preserved) === 'project-original-identity');
    await stopCore(core); renameSync(projectDirectory, preserved); cpSync(preserved, projectDirectory, { recursive: true, dereference: false });
    core = await startCore('configured-3-replaced-directory', data, true);
    await core.api(`${base}/${identityResult.query.id}`, undefined, [403, 409]);
    await core.api(`${base}/${identityResult.query.id}/candidates?limit=100`, undefined, [403, 409]);
    await core.api(base, identityRequest, [403, 409]);
    await core.api(`${base}/${asyncIdentity.query.id}/cancel?expectedRevision=${asyncIdentityFinal.query.revision}`, {}, [403, 409]);
    return { oldDirectoryPreserved: preserved, sameBytesNewDirectory: projectDirectory, getPageReplayRefused: true,
      completedAsyncQueryId: asyncIdentity.query.id, completedAsyncCancelProjectionRefused: true };
  });
  await check('async-cancel-or-original-terminal-is-preserved', async () => {
    const asynchronous = await core.api(`${base}/async`, request('async-cancellable-query', 'pageMarker', 500));
    const queryId = asynchronous.query.id;
    const cancellation = await core.api(`${base}/${queryId}/cancel?expectedRevision=${asynchronous.query.revision}`, {}, [200, 409]);
    let current;
    for (let attempt = 0; attempt < 200; attempt++) {
      current = await core.api(`${base}/${queryId}`);
      if (['CANCELLED', 'COMPLETED', 'PARTIAL', 'FAILED', 'INTERRUPTED', 'UNKNOWN'].includes(current.query.status)) break;
      await pause(100);
    }
    assert.ok(['CANCELLED', 'COMPLETED', 'PARTIAL', 'FAILED', 'INTERRUPTED', 'UNKNOWN'].includes(current.query.status));
    if (current.query.status === 'CANCELLED') assert.equal(current.page.candidates.length, 0);
    return { queryId, firstStatus: asynchronous.query.status, cancellation, finalStatus: current.query.status, scope: 'OBSERVED_RACE_OUTCOME; COMPLETION_IS_NOT_MISLABELLED_CANCELLED' };
  });
  noModel(countRecords(data)); await stopCore(core);
  const missing = await startCore('not-configured', missingData, false);
  await check('actual-unconfigured-core-reports-not-evaluated-without-process', async () => {
    const project = await missing.api('/projects', { path: projectDirectory, name: 'No runtime configured' });
    const response = await pages(missing, `/projects/${project.id}/queries`, request('missing-config', 'sharedSubscription'));
    assert.equal(response.query.status, 'FAILED'); assert.equal(response.query.result.emptyMeaning, 'NOT_EVALUATED');
    assert.equal(response.query.result.errorCode, 'SYMBOL_RUNTIME_NOT_CONFIGURED'); assert.equal(response.candidates.length, 0);
    assert.equal(response.query.capabilities.items.find(item => item.name === 'SYMBOL').state, 'NOT_CONFIGURED');
    const counts = countRecords(missingData); noModel(counts); assert.equal(counts.processSession ?? 0, 0); return { response, counts };
  });
  await stopCore(missing);
  result.status = 'PASSED';
} catch (error) { result.failure = { name: error.name, message: clean(error.message), stack: clean(error.stack || '') }; process.exitCode = 1; }
finally {
  for (const core of activeCores) try { await stopCore(core); } catch (error) { result.status = 'FAILED'; result.cleanupFailures ??= []; result.cleanupFailures.push({ core: core.facts.label, message: clean(error.message) }); process.exitCode = 1; }
  try { result.inputsAfter = inputPaths.map(fingerprint); assert.deepEqual(result.inputsAfter, inputs); }
  catch (error) { result.status = 'FAILED'; result.inputIntegrityFailure = { name: error.name, message: clean(error.message) }; process.exitCode = 1; }
  result.finishedAt = now(); safeSave(output, 'result.json', result);
  console.log(JSON.stringify({ status: result.status, checks: result.checks.length, passed: result.checks.filter(check => check.status === 'PASS').length, output, failure: result.failure?.message || null }));
}
