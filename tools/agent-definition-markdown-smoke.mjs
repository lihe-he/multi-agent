import assert from 'node:assert/strict';
import { spawn } from 'node:child_process';
import { createHash, randomUUID } from 'node:crypto';
import { appendFileSync, mkdirSync, mkdtempSync, readFileSync, writeFileSync } from 'node:fs';
import { join, relative, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import { createServer } from 'node:net';
import { javaHome } from './java-runtime.mjs';
import { retrievalChildEnvironment } from './retrieval-quality-environment.mjs';

const root = resolve(fileURLToPath(new URL('..', import.meta.url)));
mkdirSync(join(root, '.runtime'), { recursive: true });
const directory = mkdtempSync(join(root, '.runtime/agent-markdown-http-'));
const version = JSON.parse(readFileSync(join(root, 'package.json'), 'utf8')).version;
const jar = join(root, `core/target/agent-workbench-core-${version}.jar`);
const jarDigest = createHash('sha256').update(readFileSync(jar)).digest('hex');
const token = randomUUID(), checks = [], lifecycles = [];
const portServer = createServer();
await new Promise(done => portServer.listen(0, '127.0.0.1', done));
const port = portServer.address().port;
await new Promise(done => portServer.close(done));
const url = `http://127.0.0.1:${port}`;
const pause = milliseconds => new Promise(done => setTimeout(done, milliseconds));
let running;
async function start() {
  const child = spawn(join(javaHome(root), 'bin', process.platform === 'win32' ? 'java.exe' : 'java'), ['-Dfile.encoding=UTF-8',
    '-Djdk.virtualThreadScheduler.parallelism=2', '-Djdk.virtualThreadScheduler.maxPoolSize=2',
    `-Djdk.net.unixdomain.tmpdir=${relative(root, directory)}`, '-jar', jar,
    '--spring.config.location=classpath:/application.properties', `--server.port=${port}`, `--workbench.data-dir=${directory}`], {
    cwd: root, env: retrievalChildEnvironment(process.env, directory, port, token),
    windowsHide: true, stdio: ['ignore', 'pipe', 'pipe'] });
  const log = join(directory, `core-${lifecycles.length}.log`);
  writeFileSync(log, '', { flag: 'wx' });
  for (const stream of [child.stdout, child.stderr]) stream.on('data', bytes => appendFileSync(log, bytes));
  const lifecycle = { pid: child.pid, startedAt: new Date().toISOString(), log, forced: false };
  child.once('exit', (code, signal) => { lifecycle.exit = { code, signal }; });
  lifecycle.closed = new Promise(done => child.once('close', (code, signal) => { lifecycle.close = { code, signal }; done(); }));
  child.once('error', error => { lifecycle.error = error.message; });
  lifecycles.push(lifecycle); running = { child, lifecycle };
  for (let attempt = 0; attempt < 150; attempt++) {
    if (lifecycle.close || lifecycle.error) throw new Error('Core did not start');
    try { const health = await request('/health'); if (health.status === 200) { assert.equal(health.body.version, version); return; } } catch { }
    await pause(200);
  }
  throw new Error('Core startup deadline reached');
}
async function request(path, body, authenticated = true) {
  const response = await fetch(url + '/api' + path, { method: body === undefined ? 'GET' : 'POST',
    headers: { 'Content-Type': 'application/json', ...(authenticated ? { Authorization: `Bearer ${token}` } : {}) },
    ...(body === undefined ? {} : { body: JSON.stringify(body) }), signal: AbortSignal.timeout(10000) });
  return { status: response.status, body: await response.json(), cacheControl: response.headers.get('cache-control') };
}
async function stop() {
  if (!running) return;
  const { child, lifecycle } = running;
  if (!lifecycle.close) {
    await request('/shutdown', {}).catch(() => {});
    for (let attempt = 0; attempt < 200 && !lifecycle.close; attempt++) await pause(100);
    if (!lifecycle.close) {
      lifecycle.forced = true;
      child.kill();
      for (let attempt = 0; attempt < 50 && !lifecycle.close; attempt++) await pause(100);
    }
    if (!lifecycle.close) {
      lifecycle.stopUnconfirmed = true;
      child.stdout.destroy();
      child.stderr.destroy();
      child.unref();
    }
  }
  running = undefined;
}
const check = (name, callback) => Promise.resolve().then(callback).then(() => checks.push({ name, passed: true }));
const id = 'markdown-http-' + randomUUID();
const markdown = '---\nschemaVersion: 1\nname: "HTTP 职责 😀"\nrole: reviewer\ncapabilities: [read, search]\nscope: ["src/**"]\nmaxCalls: 8\nenabled: true\n---\n\n只读核查并保留未知项。\n';
let error, currentRouteId;
try {
  await start();
  const before = await request('/state'); assert.equal(before.status, 200);
  await check('new routes require local bearer', async () => {
    for (const [path, body] of [['/agent-definitions/agent-research/markdown', undefined], ['/agent-definitions/markdown/preview', { markdown }], ['/agent-definitions/markdown/import', { markdown }]]) {
      assert.equal((await request(path, body, false)).status, 401);
    }
  });
  await check('preview is read only and accepts stable id', async () => {
    const preview = await request('/agent-definitions/markdown/preview', { markdown, id });
    assert.equal(preview.status, 200); assert.equal(preview.body.parsed.id, id); assert.equal(preview.body.existing, null);
    assert.deepEqual((await request('/state')).body.agentDefinitions, before.body.agentDefinitions);
  });
  await check('create saves exact unicode and scope', async () => {
    const created = await request('/agent-definitions/markdown/import', { markdown, id });
    assert.equal(created.status, 200); assert.equal(created.body.version, 1); assert.equal(created.body.name, 'HTTP 职责 😀');
    assert.deepEqual(created.body.scope, ['src/**']); assert.equal(created.body.instructions, '只读核查并保留未知项。');
  });
  await check('same id cannot create twice after response loss', async () => {
    assert.equal((await request('/agent-definitions/markdown/import', { markdown, id })).status, 409);
    const preview = await request('/agent-definitions/markdown/preview', { markdown, id });
    assert.equal(preview.body.existing.version, 1);
    assert.equal((await request('/state')).body.agentDefinitions.filter(item => item.id === id).length, 1);
  });
  await check('confirmed current version updates and stale version rejects', async () => {
    const updated = await request('/agent-definitions/markdown/import', { markdown: markdown.replace('maxCalls: 8', 'maxCalls: 12'), id, expectedVersion: 1 });
    assert.equal(updated.status, 200); assert.equal(updated.body.version, 2); assert.equal(updated.body.maxCalls, 12);
    assert.equal((await request('/agent-definitions/markdown/import', { markdown, id, expectedVersion: 1 })).status, 409);
  });
  await check('export is no-store and portable', async () => {
    const exported = await request(`/agent-definitions/${id}/markdown`);
    assert.equal(exported.status, 200); assert.equal(exported.cacheControl, 'no-store');
    assert.deepEqual(exported.body.omittedHostBindings, ['projectId', 'routeId', 'credentials']);
    const preview = await request('/agent-definitions/markdown/preview', { markdown: exported.body.markdown });
    assert.equal(preview.status, 200); assert.equal(preview.body.parsed.maxCalls, 12); assert.equal(preview.body.existing.version, 2);
  });
  await check('malformed YAML, host fields and embedded secrets reject before save', async () => {
    for (const rejected of [markdown.replace('maxCalls: 8', 'maxCalls: !!int nope'), markdown.replace('role: reviewer', 'role: reviewer\nrouteId: foreign'), markdown + 'sk-1234567890abcdefghijklmnop']) {
      assert.equal((await request('/agent-definitions/markdown/import', { markdown: rejected, id })).status, 400);
    }
    assert.equal((await request('/state')).body.agentDefinitions.find(item => item.id === id).version, 2);
  });
  await check('version history is bounded and exposes the same current definition', async () => {
    const page = await request(`/agent-definitions/${id}/versions?before=0&limit=1`);
    assert.equal(page.status, 200); assert.equal(page.body.definition.version, 2);
    assert.deepEqual(page.body.versions.map(item => item.version), [2]);
    assert.equal(page.body.versions[0].current, true); assert.equal(page.body.hasMore, true); assert.equal(page.body.next, 2);
    const earlier = await request(`/agent-definitions/${id}/versions?before=2&limit=1`);
    assert.equal(earlier.status, 200); assert.deepEqual(earlier.body.versions.map(item => item.version), [1]);
    assert.equal(earlier.body.versions[0].current, false); assert.equal(earlier.body.hasMore, false); assert.equal(earlier.body.next, 0);
  });
  await check('historical details retain exact original role content', async () => {
    const first = await request(`/agent-definitions/${id}/versions/1`);
    assert.equal(first.status, 200); assert.equal(first.body.id, id); assert.equal(first.body.version, 1);
    assert.equal(first.body.maxCalls, 8); assert.equal(first.body.name, 'HTTP 职责 😀');
    assert.equal(first.body.instructions, '只读核查并保留未知项。'); assert.deepEqual(first.body.scope, ['src/**']);
    assert.deepEqual(first.body.capabilities, ['read', 'search']); assert.equal(first.body.routeId, '');
  });
  await check('current route and disabled state can change independently of old history', async () => {
    const route = await request('/routes', { name: 'Version lifecycle unused API', engine: 'API', provider: 'fixture', model: 'no-model-call', baseUrl: 'http://127.0.0.1:9/v1', enabled: true });
    assert.equal(route.status, 200); currentRouteId = route.body.id;
    const current = (await request('/state')).body.agentDefinitions.find(item => item.id === id);
    const edited = await request('/agent-definitions', { id, projectId: current.projectId, name: current.name, role: current.role, capabilities: current.capabilities, scope: current.scope, expectedVersion: 2, routeId: currentRouteId, enabled: false, maxCalls: 14, instructions: '当前已停用职责。' });
    assert.equal(edited.status, 200); assert.equal(edited.body.version, 3); assert.equal(edited.body.routeId, currentRouteId); assert.equal(edited.body.enabled, false);
  });
  await check('rollback publishes a new version and retains current bindings and disabled state', async () => {
    const rolled = await request(`/agent-definitions/${id}/rollback`, { expectedVersion: 3, version: 1 });
    assert.equal(rolled.status, 200); assert.equal(rolled.body.version, 4); assert.equal(rolled.body.source, 'ROLLBACK'); assert.equal(rolled.body.sourceVersion, 1);
    assert.equal(rolled.body.instructions, '只读核查并保留未知项。'); assert.equal(rolled.body.maxCalls, 8);
    assert.equal(rolled.body.routeId, currentRouteId); assert.equal(rolled.body.enabled, false);
    assert.equal((await request(`/agent-definitions/${id}/versions/3`)).body.maxCalls, 14);
    assert.equal((await request(`/agent-definitions/${id}/versions/1`)).body.routeId, '');
  });
  await check('retrying the original rollback cannot publish a second version', async () => {
    assert.equal((await request(`/agent-definitions/${id}/rollback`, { expectedVersion: 3, version: 1 })).status, 409);
    const page = await request(`/agent-definitions/${id}/versions?before=0&limit=15`);
    assert.equal(page.body.definition.version, 4); assert.deepEqual(page.body.versions.map(item => item.version), [4, 3, 2, 1]);
  });
  await check('version routes reject missing authentication invalid inputs and absent history', async () => {
    for (const [path, body] of [[`/agent-definitions/${id}/versions`, undefined], [`/agent-definitions/${id}/versions/1`, undefined], [`/agent-definitions/${id}/rollback`, { expectedVersion: 4, version: 1 }]]) {
      assert.equal((await request(path, body, false)).status, 401);
    }
    for (const body of [{ expectedVersion: 4, version: 1.5 }, { expectedVersion: '4', version: 1 }, { expectedVersion: 4, version: 1, enabled: true }]) {
      assert.equal((await request(`/agent-definitions/${id}/rollback`, body)).status, 400);
    }
    assert.equal((await request(`/agent-definitions/${id}/versions/999`)).status, 404);
    assert.equal((await request(`/agent-definitions/${id}/versions?before=0&limit=0`)).status, 400);
    assert.equal((await request(`/agent-definitions/${id}/versions?before=-1&limit=1`)).status, 400);
    assert.equal((await request('/state')).body.agentDefinitions.find(item => item.id === id).version, 4);
  });
  await check('concurrent rollbacks share the version CAS and publish only once', async () => {
    const replies = await Promise.all([1, 2].map(() => request(`/agent-definitions/${id}/rollback`, { expectedVersion: 4, version: 2 })));
    assert.deepEqual(replies.map(reply => reply.status).sort(), [200, 409]);
    const published = replies.find(reply => reply.status === 200).body;
    assert.equal(published.version, 5); assert.equal(published.sourceVersion, 2); assert.equal(published.maxCalls, 12);
    assert.equal(published.enabled, false); assert.equal(published.routeId, currentRouteId);
  });
  await check('paged history preserves all original versions and rollback provenance', async () => {
    const first = await request(`/agent-definitions/${id}/versions?before=0&limit=2`);
    assert.deepEqual(first.body.versions.map(item => item.version), [5, 4]); assert.equal(first.body.next, 4);
    const second = await request(`/agent-definitions/${id}/versions?before=${first.body.next}&limit=2`);
    assert.deepEqual(second.body.versions.map(item => item.version), [3, 2]); assert.equal(second.body.next, 2);
    const last = await request(`/agent-definitions/${id}/versions?before=${second.body.next}&limit=2`);
    assert.deepEqual(last.body.versions.map(item => item.version), [1]); assert.equal(last.body.hasMore, false); assert.equal(last.body.next, 0);
    assert.equal((await request(`/agent-definitions/${id}/versions/4`)).body.sourceVersion, 1);
    assert.equal((await request(`/agent-definitions/${id}/versions/2`)).body.maxCalls, 12);
  });
  await check('template operations create no tasks or model activity', async () => {
    const state = (await request('/state')).body;
    assert.deepEqual(state.tasks, before.body.tasks); assert.equal(state.system.activeModels, 0);
  });
  await stop(); await start();
  await check('core restart retains exact definition and portable export', async () => {
    const stored = (await request('/state')).body.agentDefinitions.find(item => item.id === id);
    assert.equal(stored.version, 5); assert.equal(stored.maxCalls, 12);
    assert.equal(stored.enabled, false); assert.equal(stored.routeId, currentRouteId); assert.equal(stored.sourceVersion, 2);
    assert.deepEqual(stored.capabilities, ['read', 'search']);
    assert.equal((await request(`/agent-definitions/${id}/versions/1`)).body.maxCalls, 8);
    assert.deepEqual((await request(`/agent-definitions/${id}/versions?limit=15`)).body.versions.map(item => item.version), [5, 4, 3, 2, 1]);
    assert.equal((await request(`/agent-definitions/${id}/markdown`)).status, 200);
  });
} catch (failure) { error = { name: failure.name, message: failure.message }; }
finally { await stop(); }
for (const lifecycle of lifecycles) delete lifecycle.closed;
const jarUnchanged = createHash('sha256').update(readFileSync(jar)).digest('hex') === jarDigest;
const passed = !error && jarUnchanged && checks.length === 17 && lifecycles.length === 2
  && lifecycles.every(item => !item.forced && !item.stopUnconfirmed && item.exit?.code === 0 && item.close?.code === 0);
const receipt = { version, directory, recordedAt: new Date().toISOString(), status: passed ? 'passed' : 'failed',
  jarSha256: jarDigest, jarUnchanged, checks, lifecycles, error };
writeFileSync(join(directory, 'receipt.json'), JSON.stringify(receipt, null, 2) + '\n', { flag: 'wx' });
console.log(JSON.stringify(receipt));
process.exitCode = passed && receipt.jarUnchanged ? 0 : 1;
